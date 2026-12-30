package dev.sof.messenger.core

/**
 * Mailbox-крипто: статический ECDH между ключами идентичности. Позволяет доставить сообщение
 * через посторонний релей или Google Push, не имея прямой сессии. Читать может только адресат.
 */
class MailboxKeys(val sendKey: ByteArray, val recvKey: ByteArray)

object Mailbox {

    private val INFO = "SoF/v1/mailbox".toByteArray(Charsets.UTF_8)
    private val AAD = byteArrayOf(0x4D)

    fun keys(own: Identity, peerPublic: ByteArray, ownNumber: String, peerNumber: String): MailboxKeys {
        val shared = own.sharedSecretWith(peerPublic)
        val ikm = Crypto.sha256(shared)
        val lo = if (Identity.compareBytes(own.publicBytes, peerPublic) <= 0) own.publicBytes else peerPublic
        val hi = if (lo === own.publicBytes) peerPublic else own.publicBytes
        val salt = Crypto.sha256(lo, hi)
        val material = Crypto.hkdf(ikm, salt, INFO, 64)
        val lowSide = material.copyOfRange(0, 32)
        val highSide = material.copyOfRange(32, 64)
        // Сторона с лексикографически меньшим номером использует первый ключ для отправки.
        return if (ownNumber < peerNumber) MailboxKeys(lowSide, highSide) else MailboxKeys(highSide, lowSide)
    }

    /** Конверт содержит открытый ключ отправителя (иначе адресат не выведет общий секрет). */
    fun seal(keys: MailboxKeys, own: Identity, plaintext: ByteArray): Map<String, Any?> {
        val nonce = Crypto.randomBytes(12)
        val cipherText = Crypto.aesEncrypt(keys.sendKey, nonce, plaintext, AAD)
        return linkedMapOf(
            "v" to 1,
            "from" to own.number,
            "pub" to Crypto.hex(own.publicBytes),
            "nonce" to Crypto.hex(nonce),
            "ct" to Crypto.b64(cipherText)
        )
    }

    /** @return (номер отправителя, открытый текст) или null, если конверт не наш/подделан. */
    fun open(own: Identity, envelope: Map<String, Any?>): Pair<String, ByteArray>? {
        return try {
            val from = envelope.str("from")
            val pub = Crypto.unhex(envelope.str("pub"))
            if (pub.size != 65) return null
            if (Identity.numberFor(pub) != from) return null
            val keys = keys(own, pub, own.number, from)
            val nonce = Crypto.unhex(envelope.str("nonce"))
            val cipherText = Crypto.unb64(envelope.str("ct"))
            val plain = Crypto.aesDecrypt(keys.recvKey, nonce, cipherText, AAD)
            from to plain
        } catch (e: Exception) {
            null
        }
    }
}
