namespace SoF.Core;

public sealed class MailboxKeys
{
    public byte[] SendKey { get; init; }
    public byte[] RecvKey { get; init; }
}

/// <summary>Медиа-ключи звонка, сигнализация которого шла через бесплатный сервер (MQTT).</summary>
public sealed class MailboxMediaKeys
{
    public byte[] SendKey { get; init; }
    public byte[] RecvKey { get; init; }
    public byte[] IvPrefix { get; init; }
}

/// <summary>
/// Mailbox-крипто: статический ECDH между ключами идентичности. Позволяет доставить сообщение
/// через посторонний релей или Google Push, не имея прямой сессии. Читать может только адресат.
/// </summary>
public static class Mailbox
{
    private static readonly byte[] Info = "SoF/v1/mailbox"u8.ToArray();
    private static readonly byte[] MediaInfo = "SoF/v1/mqtt-media"u8.ToArray();
    private static readonly byte[] Aad = { 0x4D };

    public static MailboxKeys Keys(Identity own, byte[] peerPublic, string ownNumber, string peerNumber)
    {
        var ikm = own.SharedIkm(peerPublic);
        var ownFirst = Identity.CompareBytes(own.PublicBytes, peerPublic) <= 0;
        var lo = ownFirst ? own.PublicBytes : peerPublic;
        var hi = ownFirst ? peerPublic : own.PublicBytes;
        var salt = Crypto.Sha256(lo, hi);
        var material = Crypto.Hkdf(ikm, salt, Info, 64);
        var lowSide = material[..32];
        var highSide = material[32..64];
        return string.CompareOrdinal(ownNumber, peerNumber) < 0
            ? new MailboxKeys { SendKey = lowSide, RecvKey = highSide }
            : new MailboxKeys { SendKey = highSide, RecvKey = lowSide };
    }

    /// <summary>Пара медиа-ключей (по направлению) из статического ECDH — для звонков через free-сервер.</summary>
    public static MailboxMediaKeys MediaKeys(Identity own, byte[] peerPublic, string ownNumber, string peerNumber)
    {
        var ikm = own.SharedIkm(peerPublic);
        var ownFirst = Identity.CompareBytes(own.PublicBytes, peerPublic) <= 0;
        var lo = ownFirst ? own.PublicBytes : peerPublic;
        var hi = ownFirst ? peerPublic : own.PublicBytes;
        var salt = Crypto.Sha256(lo, hi);
        var material = Crypto.Hkdf(ikm, salt, MediaInfo, 72);
        var lowSide = material[..32];
        var highSide = material[32..64];
        var iv = material[64..72];
        return string.CompareOrdinal(ownNumber, peerNumber) < 0
            ? new MailboxMediaKeys { SendKey = lowSide, RecvKey = highSide, IvPrefix = iv }
            : new MailboxMediaKeys { SendKey = highSide, RecvKey = lowSide, IvPrefix = iv };
    }

    public static System.Text.Json.Nodes.JsonObject Seal(MailboxKeys keys, Identity own, byte[] plaintext)
    {
        var nonce = Crypto.RandomBytes(12);
        var cipherText = Crypto.AesEncrypt(keys.SendKey, nonce, plaintext, Aad);
        return Js.Obj(
            ("v", 1),
            ("from", own.Number),
            ("pub", Crypto.Hex(own.PublicBytes)),
            ("nonce", Crypto.Hex(nonce)),
            ("ct", Crypto.B64(cipherText)));
    }

    /// <summary>Возвращает (номер отправителя, открытый текст) или null, если конверт не наш/подделан.</summary>
    public static (string From, byte[] Plaintext)? Open(Identity own, System.Text.Json.Nodes.JsonObject envelope)
    {
        try
        {
            var from = envelope.Str("from");
            var pub = Crypto.Unhex(envelope.Str("pub"));
            if (pub.Length != 65) return null;
            if (Identity.NumberFor(pub) != from) return null;
            var keys = Keys(own, pub, own.Number, from);
            var nonce = Crypto.Unhex(envelope.Str("nonce"));
            var cipherText = Crypto.UnB64(envelope.Str("ct"));
            var plaintext = Crypto.AesDecrypt(keys.RecvKey, nonce, cipherText, Aad);
            return (from, plaintext);
        }
        catch (Exception)
        {
            return null;
        }
    }
}
