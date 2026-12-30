using System.Security.Cryptography;
using System.Text;

namespace SoF.Core;

/// <summary>
/// Идентичность SoF: одна пара EC P-256 на всё (ECDSA для рукопожатий, ECDH для mailbox).
/// Номер — хэш публичного ключа, поэтому его нельзя «выдать» или «отобрать».
/// </summary>
public sealed class Identity
{
    private readonly ECParameters _private;

    public byte[] PublicBytes { get; }
    public string Number { get; }
    public string Fingerprint { get; }

    public Identity(ECParameters privateParameters)
    {
        _private = privateParameters;
        PublicBytes = Crypto.PublicFromParams(privateParameters);
        Number = NumberFor(PublicBytes);
        Fingerprint = Crypto.Hex(Crypto.Sha256(PublicBytes))[..16];
    }

    public static Identity Generate()
    {
        using var ecdsa = ECDsa.Create(ECCurve.NamedCurves.nistP256);
        return new Identity(ecdsa.ExportParameters(true));
    }

    public static Identity FromKeys(byte[] pkcs8, byte[] publicRaw)
    {
        using var ecdsa = ECDsa.Create();
        ecdsa.ImportPkcs8PrivateKey(pkcs8, out _);
        var parameters = ecdsa.ExportParameters(true);
        var identity = new Identity(parameters);
        if (publicRaw is { Length: 65 } && !Crypto.FixedTimeEquals(publicRaw, identity.PublicBytes))
        {
            throw new CryptographicException("public key не соответствует приватному");
        }
        return identity;
    }

    public byte[] Sign(byte[] data)
    {
        using var ecdsa = ECDsa.Create(_private);
        return ecdsa.SignData(data, HashAlgorithmName.SHA256);
    }

    public static bool Verify(byte[] publicRaw, byte[] data, byte[] signature)
    {
        try
        {
            using var ecdsa = ECDsa.Create(Crypto.PublicParams(publicRaw));
            return ecdsa.VerifyData(data, signature, HashAlgorithmName.SHA256);
        }
        catch (CryptographicException)
        {
            return false;
        }
        catch (ArgumentException)
        {
            return false;
        }
    }

    /// <summary>ikm = SHA-256(ECDH(own, peer)) — ровно то же, что делает Kotlin-реализация.</summary>
    public byte[] SharedIkm(byte[] peerPublicRaw)
    {
        using var mine = ECDiffieHellman.Create(_private);
        using var theirs = ECDiffieHellman.Create(Crypto.PublicParams(peerPublicRaw));
        return mine.DeriveKeyFromHash(theirs.PublicKey, HashAlgorithmName.SHA256);
    }

    public string Export()
    {
        using var ecdsa = ECDsa.Create(_private);
        var pkcs8 = ecdsa.ExportPkcs8PrivateKey();
        var json = Js.Dump(Js.Obj(
            ("v", 1),
            ("number", Number),
            ("priv", Crypto.B64(pkcs8)),
            ("pub", Crypto.Hex(PublicBytes))));
        return "SOFID1:" + Crypto.B64Url(Encoding.UTF8.GetBytes(json));
    }

    public static Identity Import(string text)
    {
        var trimmed = (text ?? string.Empty).Trim();
        if (!trimmed.StartsWith("SOFID1:", StringComparison.Ordinal))
        {
            throw new ArgumentException("не похоже на экспорт идентичности SoF");
        }
        var json = Js.Parse(Encoding.UTF8.GetString(Crypto.UnB64Url(trimmed["SOFID1:".Length..])));
        return FromKeys(Crypto.UnB64(json.Str("priv")), Crypto.Unhex(json.Str("pub")));
    }

    private const string NumberAlphabet = "0123456789ABCDEFGHJKMNPQRSTVWXYZ";

    /// <summary>
    /// Приводит введённое руками значение к каноническому номеру SOF-XXXX-XXXX-XXXX-XXXX.
    /// Принимает пробелы, дефисы, нижний регистр, префикс SOF и «похожие» буквы (O/I/L/U).
    /// </summary>
    public static string NormalizeNumber(string text)
    {
        if (string.IsNullOrWhiteSpace(text)) return null;
        var raw = text.Trim().ToUpperInvariant();
        if (raw.StartsWith("SOF")) raw = raw[3..];
        raw = raw.Replace(" ", "").Replace("-", "").Replace("_", "")
            .Replace("O", "0").Replace("I", "1").Replace("L", "1").Replace("U", "V");
        if (raw.Length != 16) return null;
        foreach (var c in raw)
        {
            if (NumberAlphabet.IndexOf(c) < 0) return null;
        }
        return "SOF-" + string.Join("-", Enumerable.Range(0, 4).Select(i => raw.Substring(i * 4, 4)));
    }

    public static string NumberFor(byte[] publicBytes)
    {
        var digest = Crypto.Sha256(publicBytes)[..10];
        var raw = Crypto.Crockford(digest, 16);
        return "SOF-" + string.Join("-", Enumerable.Range(0, 4).Select(i => raw.Substring(i * 4, 4)));
    }

    public static string SafetyCode(byte[] aPublic, byte[] bPublic)
    {
        var ha = Crypto.Sha256(aPublic);
        var hb = Crypto.Sha256(bPublic);
        var lo = CompareBytes(ha, hb) <= 0 ? ha : hb;
        var hi = ReferenceEquals(lo, ha) ? hb : ha;
        var digest = Crypto.Sha256(Encoding.UTF8.GetBytes("SOF-SAFETY-V1"), lo, hi);
        var sb = new StringBuilder();
        for (var i = 0; i < 12; i += 2)
        {
            var value = (((digest[i] & 0xFF) << 8) | (digest[i + 1] & 0xFF)) % 10000;
            sb.Append(value.ToString("D4"));
        }
        var digits = sb.ToString();
        return $"{digits[..4]}-{digits[4..8]}-{digits[8..12]}";
    }

    public static int CompareBytes(byte[] a, byte[] b)
    {
        var n = Math.Min(a.Length, b.Length);
        for (var i = 0; i < n; i++)
        {
            if (a[i] != b[i]) return a[i] < b[i] ? -1 : 1;
        }
        return a.Length.CompareTo(b.Length);
    }

    /// <summary>Данные, которые подписываются в HELLO / HELLO_ACK.</summary>
    public static byte[] HelloSignatureData(string number, string ephPubHex, string nonceHex) =>
        Encoding.UTF8.GetBytes($"SOF-HELLO|1|{number}|{ephPubHex}|{nonceHex}");
}
