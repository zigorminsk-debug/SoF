using System.Text;
using System.Text.Json.Nodes;
using SoF.Core;
using Xunit;

namespace SoF.Core.Tests;

/// <summary>
/// Те же golden-векторы, что прогоняет Android-набор (shared/vectors.json).
/// Совпадение этих тестов = совместимость Android и Windows на уровне провода.
/// </summary>
public class VectorTests
{
    private static JsonObject Vectors()
    {
        var path = Path.Combine(AppContext.BaseDirectory, "vectors.json");
        Assert.True(File.Exists(path), $"vectors.json не найден: {path}");
        return Js.Parse(File.ReadAllText(path));
    }

    [Fact]
    public void NumberIsDerivedFromPublicKey()
    {
        var v = Vectors()["number"]!.AsObject();
        Assert.Equal(v.Str("expected"), Identity.NumberFor(Crypto.Unhex(v.Str("pubkeyHex"))));
        Assert.Equal(v.Str("secondExpected"), Identity.NumberFor(Crypto.Unhex(v.Str("secondPubkeyHex"))));
    }

    [Fact]
    public void CrockfordBase32Vectors()
    {
        var v = Vectors()["crockford"]!.AsObject();
        Assert.Equal(v.Str("expected"), Crypto.Crockford(Crypto.Unhex(v.Str("inputHex")), 16));
        Assert.Equal(v.Str("allZero10Expected"), Crypto.Crockford(new byte[10], 16));
        Assert.Equal(v.Str("allFF10Expected"), Crypto.Crockford(Enumerable.Repeat((byte)0xFF, 10).ToArray(), 16));
    }

    [Fact]
    public void HkdfRfc5869()
    {
        var v = Vectors()["hkdf"]!.AsObject();
        var okm = Crypto.Hkdf(
            Crypto.Unhex(v.Str("ikmHex")),
            Crypto.Unhex(v.Str("saltHex")),
            Crypto.Unhex(v.Str("infoHex")),
            v.Int("length"));
        Assert.Equal(v.Str("okmHex"), Crypto.Hex(okm));
    }

    [Fact]
    public void SafetyCodeVector()
    {
        var v = Vectors()["safetyCode"]!.AsObject();
        var code = Identity.SafetyCode(Crypto.Unhex(v.Str("aPubkeyHex")), Crypto.Unhex(v.Str("bPubkeyHex")));
        Assert.Equal(v.Str("expected"), code);
    }

    [Fact]
    public void SessionKdfMaterial()
    {
        var v = Vectors()["sessionKdf"]!.AsObject();
        var ikm = Crypto.Sha256(Crypto.Unhex(v.Str("sharedSecretHex")));
        var salt = Crypto.Sha256(Crypto.Unhex(v.Str("nonceClientHex")), Crypto.Unhex(v.Str("nonceServerHex")));
        var material = Crypto.Hkdf(ikm, salt, Encoding.UTF8.GetBytes("SoF/v1/session"), 72);
        Assert.Equal(v.Str("materialHex"), Crypto.Hex(material));

        var media = Crypto.Hkdf(ikm, salt, Encoding.UTF8.GetBytes("SoF/v1/media"), 72);
        Assert.Equal(v.Str("mediaMaterialHex"), Crypto.Hex(media));
        Assert.NotEqual(Crypto.Hex(material[..32]), Crypto.Hex(media[..32]));
    }

    [Fact]
    public void SessionMediaKeysAreDirectional()
    {
        using var alice = System.Security.Cryptography.ECDiffieHellman.Create(System.Security.Cryptography.ECCurve.NamedCurves.nistP256);
        using var bob = System.Security.Cryptography.ECDiffieHellman.Create(System.Security.Cryptography.ECCurve.NamedCurves.nistP256);
        var aliceParams = alice.ExportParameters(true);
        var bobParams = bob.ExportParameters(true);
        var nonceA = Crypto.RandomBytes(16);
        var nonceB = Crypto.RandomBytes(16);
        var aKeys = SessionKdf.Derive(aliceParams, Crypto.PublicFromParams(bobParams), nonceA, nonceB, true);
        var bKeys = SessionKdf.Derive(bobParams, Crypto.PublicFromParams(aliceParams), nonceA, nonceB, false);

        var client = new SecureSession(aKeys.SendKey, aKeys.RecvKey, aKeys.IvPrefix, aKeys.MediaSendKey, aKeys.MediaRecvKey, aKeys.MediaIvPrefix);
        var server = new SecureSession(bKeys.SendKey, bKeys.RecvKey, bKeys.IvPrefix, bKeys.MediaSendKey, bKeys.MediaRecvKey, bKeys.MediaIvPrefix);

        var packet = new byte[] { 1, 2, 3 };
        var sealedPacket = client.SealMedia(7, packet);
        Assert.Equal(packet, server.OpenMedia(7, sealedPacket));
        var back = server.SealMedia(7, new byte[] { 4, 5, 6 });
        Assert.Equal(new byte[] { 4, 5, 6 }, client.OpenMedia(7, back));
        Assert.Null(client.OpenMedia(7, sealedPacket));
    }

    [Fact]
    public void MailboxMediaKeysMatchForBothSides()
    {
        var alice = Identity.Generate();
        var bob = Identity.Generate();
        var a = Mailbox.MediaKeys(alice, bob.PublicBytes, alice.Number, bob.Number);
        var b = Mailbox.MediaKeys(bob, alice.PublicBytes, bob.Number, alice.Number);
        Assert.Equal(a.SendKey, b.RecvKey);
        Assert.Equal(a.RecvKey, b.SendKey);
        Assert.Equal(a.IvPrefix, b.IvPrefix);
        Assert.False(a.SendKey.AsSpan().SequenceEqual(Mailbox.Keys(alice, bob.PublicBytes, alice.Number, bob.Number).SendKey));
    }

    [Fact]
    public void AdpcmGoldenVector()
    {
        var v = Vectors()["adpcm"]!.AsObject();
        var pcmBytes = Crypto.Unhex(v.Str("pcmHex"));
        var pcm = new short[pcmBytes.Length / 2];
        for (var i = 0; i < pcm.Length; i++)
        {
            pcm[i] = (short)((pcmBytes[i * 2] & 0xFF) | (pcmBytes[i * 2 + 1] << 8));
        }
        var encoded = Adpcm.Encode(pcm, pcm.Length, Adpcm.NewState());
        Assert.Equal(v.Str("encodedHex"), Crypto.Hex(encoded));

        var decoded = new short[pcm.Length];
        var produced = Adpcm.Decode(encoded, decoded, Adpcm.NewState());
        Assert.Equal(pcm.Length, produced);
        Assert.Contains(decoded, sample => sample != 0);
    }

    [Fact]
    public void FrameCodecRoundTrip()
    {
        var payload = new byte[] { 1, 2, 3, 4, 5 };
        var bytes = FrameCodec.Encode(FrameType.Text, payload, FrameCodec.FlagEncrypted);
        using var stream = new MemoryStream(bytes);
        var frame = FrameCodec.Read(stream);
        Assert.Equal(FrameType.Text, frame.Type);
        Assert.True(frame.Encrypted);
        Assert.Equal(payload, frame.Payload);
    }

    [Fact]
    public void SecureSessionBothDirections()
    {
        using var alice = System.Security.Cryptography.ECDiffieHellman.Create(System.Security.Cryptography.ECCurve.NamedCurves.nistP256);
        using var bob = System.Security.Cryptography.ECDiffieHellman.Create(System.Security.Cryptography.ECCurve.NamedCurves.nistP256);
        var aliceParams = alice.ExportParameters(true);
        var bobParams = bob.ExportParameters(true);
        var nonceA = Crypto.RandomBytes(16);
        var nonceB = Crypto.RandomBytes(16);

        var aKeys = SessionKdf.Derive(aliceParams, Crypto.PublicFromParams(bobParams), nonceA, nonceB, true);
        var bKeys = SessionKdf.Derive(bobParams, Crypto.PublicFromParams(aliceParams), nonceA, nonceB, false);

        var client = new SecureSession(aKeys.SendKey, aKeys.RecvKey, aKeys.IvPrefix, aKeys.MediaSendKey, aKeys.MediaRecvKey, aKeys.MediaIvPrefix);
        var server = new SecureSession(bKeys.SendKey, bKeys.RecvKey, bKeys.IvPrefix, bKeys.MediaSendKey, bKeys.MediaRecvKey, bKeys.MediaIvPrefix);

        var hello = Encoding.UTF8.GetBytes("привет, SoF");
        using var s1 = new MemoryStream(client.Seal(FrameType.Text, hello));
        Assert.Equal(hello, server.Open(FrameCodec.Read(s1)));

        var back = new byte[] { 9, 8, 7 };
        using var s2 = new MemoryStream(server.Seal(FrameType.Pong, back));
        Assert.Equal(back, client.Open(FrameCodec.Read(s2)));

        using var s3 = new MemoryStream(client.Seal(FrameType.Text, hello));
        var tampered = FrameCodec.Read(s3);
        tampered.Payload[0] ^= 0x01;
        Assert.ThrowsAny<Exception>(() => server.Open(tampered));
    }

    [Fact]
    public void MailboxEndToEnd()
    {
        var alice = Identity.Generate();
        var bob = Identity.Generate();
        var cipher = Identity.Generate();

        var message = Protocol.Text("id-1", 1234567890L, "секретное сообщение");
        var keys = Mailbox.Keys(alice, bob.PublicBytes, alice.Number, bob.Number);
        var envelope = Mailbox.Seal(keys, alice, message);

        var opened = Mailbox.Open(bob, envelope);
        Assert.NotNull(opened);
        Assert.Equal(alice.Number, opened!.Value.From);
        Assert.Equal(message, opened.Value.Plaintext);

        Assert.Null(Mailbox.Open(cipher, envelope));
    }

    [Fact]
    public void ContactCardRoundTrip()
    {
        var alice = Identity.Generate();
        var card = ContactCard.Of(alice, "Алиса", "fcm-token", new[] { "10.0.0.5:47544" });
        var decoded = ContactCard.Decode(card.Encode());
        Assert.NotNull(decoded);
        Assert.Equal(alice.Number, decoded!.Number);
        Assert.Equal(alice.PublicBytes, decoded.PublicKey);
        Assert.Equal("Алиса", decoded.Name);

        var json = Encoding.UTF8.GetString(Crypto.UnB64Url(card.Encode()["SOF1:".Length..]));
        var tampered = json.Replace(alice.Number, "SOF-0000-0000-0000-0000");
        Assert.Null(ContactCard.Decode("SOF1:" + Crypto.B64Url(Encoding.UTF8.GetBytes(tampered))));
        Assert.Null(ContactCard.Decode("мусор"));
    }

    [Fact]
    public void IdentityExportImportKeepsNumber()
    {
        var identity = Identity.Generate();
        var restored = Identity.Import(identity.Export());
        Assert.Equal(identity.Number, restored.Number);
        Assert.Equal(identity.PublicBytes, restored.PublicBytes);
    }

    [Fact]
    public void HelloSignatureIsVerified()
    {
        var alice = Identity.Generate();
        using var ephemeral = System.Security.Cryptography.ECDiffieHellman.Create(System.Security.Cryptography.ECCurve.NamedCurves.nistP256);
        var ephemeralParams = ephemeral.ExportParameters(true);
        var nonce = Crypto.RandomBytes(16);
        var payload = Protocol.EncodeHello(
            alice, Crypto.PublicFromParams(ephemeralParams), nonce, "Алиса", 47544, 47545, "token");
        var hello = Protocol.ParseHello(payload);
        Assert.Equal(alice.Number, hello.Number);
        Assert.True(Protocol.VerifyHello(hello));

        var bad = Protocol.ParseHello(payload);
        bad.IdPub[5] ^= 0x01;
        Assert.False(Protocol.VerifyHello(bad));
    }

    [Fact]
    public void FileChunkRoundTrip()
    {
        var data = Enumerable.Range(0, 1000).Select(i => (byte)(i % 251)).ToArray();
        var payload = Protocol.FileChunk("abc123", 65536L, data, data.Length);
        var chunk = Protocol.ParseFileChunk(payload);
        Assert.Equal("abc123", chunk.Id);
        Assert.Equal(65536L, chunk.Offset);
        Assert.Equal(data, chunk.Data);
    }

    [Fact]
    public void JsonEscapesAndUnicode()
    {
        var original = Js.Obj(
            ("text", "кавычки \" и \\ и \n перевод"),
            ("n", 42L),
            ("flag", true));
        var restored = Js.Parse(original.ToJsonString());
        Assert.Equal("кавычки \" и \\ и \n перевод", restored.Str("text"));
        Assert.Equal(42L, restored.Long("n"));
        Assert.True(restored.Bool("flag"));
    }
}
