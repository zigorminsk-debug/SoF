#!/usr/bin/env python3
"""Generates golden test vectors shared by the Android (Kotlin) and Windows (C#) test suites.
Must stay dependency free (stdlib only)."""
import hashlib, hmac, json, base64

CROCKFORD = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"

def crockford(data: bytes) -> str:
    bits = 0; value = 0; out = []
    for b in data:
        value = (value << 8) | b
        bits += 8
        while bits >= 5:
            bits -= 5
            out.append(CROCKFORD[(value >> bits) & 0x1F])
    if bits:
        out.append(CROCKFORD[(value << (5 - bits)) & 0x1F])
    return "".join(out)

def number_for(pub: bytes) -> str:
    h = hashlib.sha256(pub).digest()[:10]
    raw = crockford(h)[:16]
    return "SOF-" + "-".join(raw[i:i+4] for i in range(0, 16, 4))

def hkdf(ikm, salt, info, length, hashfn=hashlib.sha256):
    hash_len = hashfn().digest_size
    if not salt:
        salt = b"\x00" * hash_len
    prk = hmac.new(salt, ikm, hashfn).digest()
    t = b""; okm = b""; i = 1
    while len(okm) < length:
        t = hmac.new(prk, t + info + bytes([i]), hashfn).digest()
        okm += t
        i += 1
    return okm[:length]

def safety_code(a_pub: bytes, b_pub: bytes) -> str:
    lo, hi = sorted([hashlib.sha256(a_pub).digest(), hashlib.sha256(b_pub).digest()])
    h = hashlib.sha256(b"SOF-SAFETY-V1" + lo + hi).digest()
    digits = ""
    for i in range(0, 12, 2):
        v = int.from_bytes(h[i:i+2], "big") % 10000
        digits += f"{v:04d}"
    return "-".join(digits[i:i+4] for i in range(0, 12, 4))

# ---- IMA ADPCM (standard tables) -------------------------------------------------
STEP_TABLE = [
    7, 8, 9, 10, 11, 12, 13, 14, 16, 17, 19, 21, 23, 25, 28, 31, 34, 37, 41, 45, 50,
    55, 60, 66, 73, 80, 88, 97, 107, 118, 130, 143, 157, 173, 190, 209, 230, 253, 279,
    307, 337, 371, 408, 449, 494, 544, 598, 658, 724, 796, 876, 963, 1060, 1166, 1282,
    1411, 1552, 1707, 1878, 2066, 2272, 2499, 2749, 3024, 3327, 3660, 4026, 4428, 4871,
    5358, 5894, 6484, 7132, 7845, 8630, 9493, 10442, 11487, 12635, 13899, 15289, 16818,
    18500, 20350, 22385, 24623, 27086, 29794, 32767]
INDEX_TABLE = [-1, -1, -1, -1, 2, 4, 6, 8, -1, -1, -1, -1, 2, 4, 6, 8]

def adpcm_encode(pcm):
    pred = 0; index = 0; nibbles = []
    for s in pcm:
        step = STEP_TABLE[index]
        diff = s - pred
        code = 0
        if diff < 0:
            code = 8
            diff = -diff
        delta = step >> 3
        if diff >= step:
            code |= 4; diff -= step; delta += step
        if diff >= (step >> 1):
            code |= 2; diff -= step >> 1; delta += step >> 1
        if diff >= (step >> 2):
            code |= 1; delta += step >> 2
        if code & 8:
            pred -= delta
        else:
            pred += delta
        pred = max(-32768, min(32767, pred))
        index += INDEX_TABLE[code & 0xF]
        index = max(0, min(88, index))
        nibbles.append(code & 0xF)
    out = bytearray()
    for i in range(0, len(nibbles), 2):
        hi = nibbles[i + 1] if i + 1 < len(nibbles) else 0
        out.append((nibbles[i] & 0xF) | (hi << 4))
    return bytes(out)

# deterministic 32 sample ramp, 16-bit little endian
pcm = [(i * 1000 - 15000) for i in range(32)]
pcm_bytes = b"".join(int(v).to_bytes(2, "little", signed=True) for v in pcm)
enc = adpcm_encode(pcm)

vectors = {
    "protocolVersion": 1,
    "number": {
        "pubkeyHex": "04" + "11" * 32 + "22" * 32,
        "expected": number_for(bytes.fromhex("04" + "11" * 32 + "22" * 32)),
        "secondPubkeyHex": "04" + "33" * 32 + "44" * 32,
        "secondExpected": number_for(bytes.fromhex("04" + "33" * 32 + "44" * 32)),
    },
    "crockford": {
        "inputHex": "00010203040506070809",
        "expected": crockford(bytes.fromhex("00010203040506070809")),
        "allZero10Expected": crockford(b"\x00" * 10),
        "allFF10Expected": crockford(b"\xff" * 10),
    },
    "hkdf": {
        "ikmHex": "0b" * 22,
        "saltHex": "".join(f"{i:02x}" for i in range(13)),
        "infoHex": "".join(f"{0xf0 + i:02x}" for i in range(10)),
        "length": 42,
        "okmHex": "3cb25f25faacd57a90434f64d0362f2a2d2d0a90cf1a5a4c5db02d56ecc4c5bf34007208d5b887185865",
    },
    "safetyCode": {
        "aPubkeyHex": "04" + "11" * 32 + "22" * 32,
        "bPubkeyHex": "04" + "33" * 32 + "44" * 32,
        "expected": safety_code(bytes.fromhex("04" + "11" * 32 + "22" * 32),
                               bytes.fromhex("04" + "33" * 32 + "44" * 32)),
    },
    "adpcm": {
        "pcmHex": pcm_bytes.hex(),
        "encodedHex": enc.hex(),
    },
    "sessionKdf": {
        "sharedSecretHex": "a5" * 32,
        "nonceClientHex": "0102030405060708090a0b0c0d0e0f10",
        "nonceServerHex": "1112131415161718191a1b1c1d1e1f20",
        # ikm = SHA-256(raw ECDH secret) — ровно так это делают обе реализации
        "materialHex": hkdf(hashlib.sha256(bytes.fromhex("a5" * 32)).digest(),
                            hashlib.sha256(bytes.fromhex("0102030405060708090a0b0c0d0e0f10") +
                                           bytes.fromhex("1112131415161718191a1b1c1d1e1f20")).digest(),
                            b"SoF/v1/session", 72).hex(),
        # медиа-материал: отдельная метка, чтобы медиа-ключи не совпадали с ключами кадра
        "mediaMaterialHex": hkdf(hashlib.sha256(bytes.fromhex("a5" * 32)).digest(),
                                 hashlib.sha256(bytes.fromhex("0102030405060708090a0b0c0d0e0f10") +
                                                bytes.fromhex("1112131415161718191a1b1c1d1e1f20")).digest(),
                                 b"SoF/v1/media", 72).hex(),
    },
}
with open("/home/user/SoF/shared/vectors.json", "w") as f:
    json.dump(vectors, f, indent=2)
    f.write("\n")
print(json.dumps(vectors, indent=2))
