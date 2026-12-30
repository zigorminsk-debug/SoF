using System.Security.Cryptography;
using System.Text;

namespace SoF.Core;

/// <summary>
/// Криптография SoF/1 (идентично Kotlin-реализации): P-256, HKDF-SHA256, AES-256-GCM,
/// Crockford Base32. Golden-векторы: shared/vectors.json.
/// </summary>
public static class Crypto
{
    private const string CrockfordAlphabet = "0123456789ABCDEFGHJKMNPQRSTVWXYZ";

    public static byte[] Sha256(params byte[][] parts)
    {
        using var hash = IncrementalHash.CreateHash(HashAlgorithmName.SHA256);
        foreach (var part in parts) hash.AppendData(part);
        return hash.GetHashAndReset();
    }

    public static byte[] HmacSha256(byte[] key, byte[] data)
    {
        using var hmac = new HMACSHA256(key);
        return hmac.ComputeHash(data);
    }

    /// <summary>HKDF-SHA256 (RFC 5869).</summary>
    public static byte[] Hkdf(byte[] ikm, byte[] salt, byte[] info, int length)
    {
        var effectiveSalt = salt.Length == 0 ? new byte[32] : salt;
        var prk = HmacSha256(effectiveSalt, ikm);
        var okm = new byte[length];
        var block = Array.Empty<byte>();
        var pos = 0;
        var counter = 1;
        while (pos < length)
        {
            var input = new byte[block.Length + info.Length + 1];
            Buffer.BlockCopy(block, 0, input, 0, block.Length);
            Buffer.BlockCopy(info, 0, input, block.Length, info.Length);
            input[^1] = (byte)counter;
            block = HmacSha256(prk, input);
            var n = Math.Min(block.Length, length - pos);
            Buffer.BlockCopy(block, 0, okm, pos, n);
            pos += n;
            counter++;
        }
        return okm;
    }

    public static byte[] RandomBytes(int count)
    {
        var buffer = new byte[count];
        RandomNumberGenerator.Fill(buffer);
        return buffer;
    }

    public static byte[] Concat(params byte[][] parts)
    {
        var size = parts.Sum(p => p.Length);
        var result = new byte[size];
        var pos = 0;
        foreach (var part in parts)
        {
            Buffer.BlockCopy(part, 0, result, pos, part.Length);
            pos += part.Length;
        }
        return result;
    }

    public static bool FixedTimeEquals(byte[] a, byte[] b) =>
        a.Length == b.Length && CryptographicOperations.FixedTimeEquals(a, b);

    // ---- AES-256-GCM --------------------------------------------------------

    public static byte[] AesEncrypt(byte[] key, byte[] nonce, byte[] plaintext, byte[] aad)
    {
        using var gcm = new AesGcm(key, 16);
        var cipherText = new byte[plaintext.Length];
        var tag = new byte[16];
        gcm.Encrypt(nonce, plaintext, cipherText, tag, aad);
        return Concat(cipherText, tag);
    }

    public static byte[] AesDecrypt(byte[] key, byte[] nonce, byte[] cipherTextWithTag, byte[] aad)
    {
        if (cipherTextWithTag.Length < 16) throw new CryptographicException("ciphertext too short");
        using var gcm = new AesGcm(key, 16);
        var cipherText = cipherTextWithTag[..^16];
        var tag = cipherTextWithTag[^16..];
        var plaintext = new byte[cipherText.Length];
        gcm.Decrypt(nonce, cipherText, tag, plaintext, aad);
        return plaintext;
    }

    // ---- EC -----------------------------------------------------------------

    public static ECParameters PublicParams(byte[] raw)
    {
        if (raw.Length != 65 || raw[0] != 0x04) throw new ArgumentException($"bad public key length {raw.Length}");
        return new ECParameters
        {
            Curve = ECCurve.NamedCurves.nistP256,
            Q = new ECPoint { X = raw[1..33], Y = raw[33..65] }
        };
    }

    public static byte[] PublicFromParams(ECParameters parameters)
    {
        var raw = new byte[65];
        raw[0] = 0x04;
        Buffer.BlockCopy(parameters.Q.X!, 0, raw, 1, 32);
        Buffer.BlockCopy(parameters.Q.Y!, 0, raw, 33, 32);
        return raw;
    }

    // ---- кодировки ----------------------------------------------------------

    public static string Hex(byte[] bytes)
    {
        var sb = new StringBuilder(bytes.Length * 2);
        foreach (var b in bytes) sb.Append(b.ToString("x2"));
        return sb.ToString();
    }

    public static byte[] Unhex(string hex)
    {
        var clean = (hex ?? string.Empty).Trim();
        if (clean.Length % 2 != 0) throw new ArgumentException("odd hex length");
        var result = new byte[clean.Length / 2];
        for (var i = 0; i < result.Length; i++)
        {
            result[i] = Convert.ToByte(clean.Substring(i * 2, 2), 16);
        }
        return result;
    }

    /// <summary>Crockford Base32 без I, L, O, U.</summary>
    public static string Crockford(byte[] data, int chars)
    {
        var sb = new StringBuilder(chars);
        var buffer = 0;
        var bits = 0;
        foreach (var b in data)
        {
            buffer = (buffer << 8) | (b & 0xFF);
            bits += 8;
            while (bits >= 5)
            {
                bits -= 5;
                sb.Append(CrockfordAlphabet[(buffer >> bits) & 0x1F]);
                if (sb.Length == chars) return sb.ToString();
            }
        }
        if (sb.Length < chars && bits > 0)
        {
            sb.Append(CrockfordAlphabet[(buffer << (5 - bits)) & 0x1F]);
        }
        return sb.ToString();
    }

    public static string B64(byte[] bytes) => Convert.ToBase64String(bytes);

    public static byte[] UnB64(string text) => Convert.FromBase64String(text);

    public static string B64Url(byte[] bytes) =>
        Convert.ToBase64String(bytes).TrimEnd('=').Replace('+', '-').Replace('/', '_');

    public static byte[] UnB64Url(string text)
    {
        var value = text.Replace('-', '+').Replace('_', '/');
        switch (value.Length % 4)
        {
            case 2: value += "=="; break;
            case 3: value += "="; break;
        }
        return Convert.FromBase64String(value);
    }
}
