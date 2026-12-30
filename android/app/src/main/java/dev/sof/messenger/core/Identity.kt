package dev.sof.messenger.core

import java.security.KeyPair
import java.security.PrivateKey
import java.security.PublicKey

/**
 * Идентичность SoF: одна пара EC P-256 на всё (ECDSA для рукопожатий, ECDH для mailbox-сообщений).
 * Номер устройства — это хэш публичного ключа, поэтому «выдать» или «отобрать» его нельзя.
 */
class Identity(val privateKey: PrivateKey, val publicKey: PublicKey) {

    val publicBytes: ByteArray = Crypto.publicBytes(publicKey)

    /** Внутренний постоянный номер: SOF-XXXX-XXXX-XXXX-XXXX */
    val number: String = numberFor(publicBytes)

    /** Короткий отпечаток ключа для списка контактов. */
    val fingerprint: String = Crypto.hex(Crypto.sha256(publicBytes)).substring(0, 16)

    fun sign(data: ByteArray): ByteArray = Crypto.sign(privateKey, data)

    fun sharedSecretWith(peerPublic: ByteArray): ByteArray =
        Crypto.ecdh(privateKey, Crypto.publicFromBytes(peerPublic))

    /** Экспорт идентичности на другое устройство: SOFID1:<base64url(json)> */
    fun export(): String {
        val json = Json.write(
            mapOf(
                "v" to 1,
                "number" to number,
                "priv" to Crypto.b64(privateKey.encoded),
                "pub" to Crypto.hex(publicBytes)
            )
        )
        return "SOFID1:" + Crypto.b64Url(json.toByteArray(Charsets.UTF_8))
    }

    companion object {
        fun generate(): Identity {
            val pair: KeyPair = Crypto.generateEcKeyPair()
            return Identity(pair.private, pair.public)
        }

        fun fromKeys(privatePkcs8: ByteArray, publicBytes: ByteArray): Identity =
            Identity(Crypto.privateFromPkcs8(privatePkcs8), Crypto.publicFromBytes(publicBytes))

        fun import(text: String): Identity {
            val trimmed = text.trim()
            require(trimmed.startsWith("SOFID1:")) { "не похоже на экспорт идентичности SoF" }
            val json = Json.parse(String(Crypto.unb64Url(trimmed.removePrefix("SOFID1:")), Charsets.UTF_8)).asObj()
            return fromKeys(Crypto.unb64(json.str("priv")), Crypto.unhex(json.str("pub")))
        }

        /** Номер из публичного ключа: SHA-256, первые 10 байт, Crockford Base32. */
        fun numberFor(publicBytes: ByteArray): String {
            val digest = Crypto.sha256(publicBytes).copyOfRange(0, 10)
            val raw = Crypto.crockford(digest, 16)
            return "SOF-" + raw.chunked(4).joinToString("-")
        }

        /** 12-значный код безопасности для сверки ключей по другому каналу. */
        fun safetyCode(aPublic: ByteArray, bPublic: ByteArray): String {
            val ha = Crypto.sha256(aPublic)
            val hb = Crypto.sha256(bPublic)
            val lo = if (compareBytes(ha, hb) <= 0) ha else hb
            val hi = if (lo === ha) hb else ha
            val digest = Crypto.sha256("SOF-SAFETY-V1".toByteArray(Charsets.UTF_8), lo, hi)
            val sb = StringBuilder()
            var i = 0
            while (i < 12) {
                val v = (((digest[i].toInt() and 0xFF) shl 8) or (digest[i + 1].toInt() and 0xFF)) % 10000
                sb.append(v.toString().padStart(4, '0'))
                i += 2
            }
            // 12 цифр = 3 группы по 4 (спецификация PROTOCOL.md §1, совпадает с C#-версией)
            val digits = sb.toString().take(12)
            return digits.chunked(4).joinToString("-")
        }

        fun compareBytes(a: ByteArray, b: ByteArray): Int {
            val n = minOf(a.size, b.size)
            for (i in 0 until n) {
                val x = a[i].toInt() and 0xFF
                val y = b[i].toInt() and 0xFF
                if (x != y) return if (x < y) -1 else 1
            }
            return a.size.compareTo(b.size)
        }

        /** Данные, которые подписываются в HELLO / HELLO_ACK. */
        fun helloSignatureData(number: String, ephPubHex: String, nonceHex: String): ByteArray =
            "SOF-HELLO|1|$number|$ephPubHex|$nonceHex".toByteArray(Charsets.UTF_8)
    }
}
