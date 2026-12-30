using System.Security.Cryptography;

namespace SoF.Core;

/// <summary>Типы кадров SoF/1.</summary>
public static class FrameType
{
    public const int Hello = 0x01;
    public const int HelloAck = 0x02;
    public const int Ping = 0x10;
    public const int Pong = 0x11;
    public const int Text = 0x20;
    public const int Delivered = 0x21;
    public const int Typing = 0x22;
    public const int FileOffer = 0x30;
    public const int FileChunk = 0x31;
    public const int FileResult = 0x32;
    public const int FileDone = 0x33;
    public const int CallInvite = 0x40;
    public const int CallAccept = 0x41;
    public const int CallReject = 0x42;
    public const int CallHangup = 0x43;
    public const int RelayMsg = 0x50;
    public const int RelayResult = 0x51;
    public const int RelayPresence = 0x52;
    public const int Bye = 0x60;

    public static string Name(int type) => type switch
    {
        Hello => "HELLO",
        HelloAck => "HELLO_ACK",
        Ping => "PING",
        Pong => "PONG",
        Text => "TEXT",
        Delivered => "DELIVERED",
        Typing => "TYPING",
        FileOffer => "FILE_OFFER",
        FileChunk => "FILE_CHUNK",
        FileResult => "FILE_RESULT",
        FileDone => "FILE_DONE",
        CallInvite => "CALL_INVITE",
        CallAccept => "CALL_ACCEPT",
        CallReject => "CALL_REJECT",
        CallHangup => "CALL_HANGUP",
        RelayMsg => "RELAY_MSG",
        RelayResult => "RELAY_RESULT",
        RelayPresence => "RELAY_PRESENCE",
        Bye => "BYE",
        _ => $"0x{type:x2}"
    };
}

public sealed class Frame
{
    public int Type { get; init; }
    public int Flags { get; init; }
    public byte[] Payload { get; init; }

    public bool Encrypted => (Flags & FrameCodec.FlagEncrypted) != 0;
}

/// <summary>`SOF1`-фрейминг, docs/PROTOCOL.md §2.</summary>
public static class FrameCodec
{
    public const int HeaderSize = 12;
    public const int MaxPayload = 4 * 1024 * 1024;
    public const int FlagEncrypted = 1;

    private static readonly byte[] Magic = { (byte)'S', (byte)'O', (byte)'F', (byte)'1' };

    public static byte[] Encode(int type, byte[] payload, int flags = 0)
    {
        if (payload.Length > MaxPayload) throw new ArgumentException($"frame payload too large: {payload.Length}");
        var result = new byte[HeaderSize + payload.Length];
        Buffer.BlockCopy(Magic, 0, result, 0, 4);
        result[4] = (byte)type;
        result[5] = (byte)flags;
        result[6] = 0;
        result[7] = 0;
        result[8] = (byte)(payload.Length >> 24);
        result[9] = (byte)(payload.Length >> 16);
        result[10] = (byte)(payload.Length >> 8);
        result[11] = (byte)payload.Length;
        Buffer.BlockCopy(payload, 0, result, HeaderSize, payload.Length);
        return result;
    }

    public static Frame Read(Stream stream)
    {
        var header = new byte[HeaderSize];
        ReadFully(stream, header);
        if (header[0] != Magic[0] || header[1] != Magic[1] || header[2] != Magic[2] || header[3] != Magic[3])
        {
            throw new IOException("SoF: bad frame magic");
        }
        var type = header[4];
        var flags = header[5];
        var length = (header[8] << 24) | (header[9] << 16) | (header[10] << 8) | header[11];
        if (length < 0 || length > MaxPayload) throw new IOException($"SoF: bad frame length {length}");
        var payload = new byte[length];
        ReadFully(stream, payload);
        return new Frame { Type = type, Flags = flags, Payload = payload };
    }

    private static void ReadFully(Stream stream, byte[] buffer)
    {
        var read = 0;
        while (read < buffer.Length)
        {
            var n = stream.Read(buffer, read, buffer.Length - read);
            if (n <= 0) throw new EndOfStreamException($"SoF: stream closed after {read}/{buffer.Length} bytes");
            read += n;
        }
    }
}

public sealed class SessionKeys
{
    public byte[] SendKey { get; init; }
    public byte[] RecvKey { get; init; }
    public byte[] IvPrefix { get; init; }

    // Медиа-ключи РАЗНЫЕ по направлениям: общий ключ + счётчик с нуля = переиспользование GCM-nonce.
    public byte[] MediaSendKey { get; init; }
    public byte[] MediaRecvKey { get; init; }
    public byte[] MediaIvPrefix { get; init; }
}

/// <summary>
/// Шифрованный канал: nonce = ivPrefix(8) || counter(4 BE), AES-256-GCM, AAD = тип кадра.
/// TCP гарантирует порядок, поэтому рассинхрон счётчиков считается атакой.
/// </summary>
public sealed class SecureSession
{
    private readonly byte[] _sendKey;
    private readonly byte[] _recvKey;
    private readonly object _gate = new();
    private long _sendCounter;
    private long _recvCounter;

    public byte[] IvPrefix { get; }
    public byte[] MediaSendKey { get; }
    public byte[] MediaRecvKey { get; }
    public byte[] MediaIvPrefix { get; }

    public SecureSession(
        byte[] sendKey, byte[] recvKey, byte[] ivPrefix,
        byte[] mediaSendKey, byte[] mediaRecvKey, byte[] mediaIvPrefix)
    {
        _sendKey = sendKey;
        _recvKey = recvKey;
        IvPrefix = ivPrefix;
        MediaSendKey = mediaSendKey;
        MediaRecvKey = mediaRecvKey;
        MediaIvPrefix = mediaIvPrefix;
    }

    public byte[] Seal(int type, byte[] plaintext)
    {
        long counter;
        lock (_gate) counter = _sendCounter++;
        var nonce = Nonce(counter);
        var cipherText = Crypto.AesEncrypt(_sendKey, nonce, plaintext, new[] { (byte)type });
        return FrameCodec.Encode(type, cipherText, FrameCodec.FlagEncrypted);
    }

    public byte[] Open(Frame frame)
    {
        if (!frame.Encrypted) throw new IOException("SoF: expected encrypted frame");
        long counter;
        lock (_gate) counter = _recvCounter;
        byte[] plaintext;
        try
        {
            plaintext = Crypto.AesDecrypt(_recvKey, Nonce(counter), frame.Payload, new[] { (byte)frame.Type });
        }
        catch (CryptographicException e)
        {
            throw new IOException($"SoF: frame auth failed ({FrameType.Name(frame.Type)})", e);
        }
        lock (_gate) _recvCounter++;
        return plaintext;
    }

    public byte[] SealMedia(long sequence, byte[] payload) =>
        Crypto.AesEncrypt(MediaSendKey, MediaNonce(sequence), payload, new byte[] { 0x4D });

    public byte[] OpenMedia(long sequence, byte[] payload)
    {
        try
        {
            return Crypto.AesDecrypt(MediaRecvKey, MediaNonce(sequence), payload, new byte[] { 0x4D });
        }
        catch (CryptographicException)
        {
            return null;
        }
    }

    private byte[] MediaNonce(long counter)
    {
        var nonce = new byte[12];
        Buffer.BlockCopy(MediaIvPrefix, 0, nonce, 0, 8);
        nonce[8] = (byte)(counter >> 24);
        nonce[9] = (byte)(counter >> 16);
        nonce[10] = (byte)(counter >> 8);
        nonce[11] = (byte)counter;
        return nonce;
    }

    private byte[] Nonce(long counter)
    {
        var nonce = new byte[12];
        Buffer.BlockCopy(IvPrefix, 0, nonce, 0, 8);
        nonce[8] = (byte)(counter >> 24);
        nonce[9] = (byte)(counter >> 16);
        nonce[10] = (byte)(counter >> 8);
        nonce[11] = (byte)counter;
        return nonce;
    }
}

/// <summary>Вывод ключей сессии (docs/PROTOCOL.md §3).</summary>
public static class SessionKdf
{
    private static readonly byte[] SessionInfo = "SoF/v1/session"u8.ToArray();
    private static readonly byte[] MediaInfo = "SoF/v1/media"u8.ToArray();

    public static SessionKeys Derive(
        ECParameters ownEphemeralPrivate,
        byte[] peerEphemeralRaw,
        byte[] nonceClient,
        byte[] nonceServer,
        bool isClient)
    {
        byte[] ikm;
        using (var mine = ECDiffieHellman.Create(ownEphemeralPrivate))
        using (var theirs = ECDiffieHellman.Create(Crypto.PublicParams(peerEphemeralRaw)))
        {
            ikm = mine.DeriveKeyFromHash(theirs.PublicKey, HashAlgorithmName.SHA256);
        }
        var salt = Crypto.Sha256(nonceClient, nonceServer);
        var material = Crypto.Hkdf(ikm, salt, SessionInfo, 72);
        var media = Crypto.Hkdf(ikm, salt, MediaInfo, 72);
        var keyClient = material[..32];
        var keyServer = material[32..64];
        var ivPrefix = material[64..72];
        var mediaClient = media[..32];
        var mediaServer = media[32..64];
        var mediaIv = media[64..72];
        return isClient
            ? new SessionKeys
            {
                SendKey = keyClient, RecvKey = keyServer, IvPrefix = ivPrefix,
                MediaSendKey = mediaClient, MediaRecvKey = mediaServer, MediaIvPrefix = mediaIv
            }
            : new SessionKeys
            {
                SendKey = keyServer, RecvKey = keyClient, IvPrefix = ivPrefix,
                MediaSendKey = mediaServer, MediaRecvKey = mediaClient, MediaIvPrefix = mediaIv
            };
    }
}
