package dev.sof.messenger.core

import java.io.EOFException
import java.io.IOException
import java.io.InputStream

/** Типы кадров протокола SoF/1. */
object FrameType {
    const val HELLO = 0x01
    const val HELLO_ACK = 0x02
    const val PING = 0x10
    const val PONG = 0x11
    const val TEXT = 0x20
    const val DELIVERED = 0x21
    const val TYPING = 0x22
    const val FILE_OFFER = 0x30
    const val FILE_CHUNK = 0x31
    const val FILE_RESULT = 0x32
    const val FILE_DONE = 0x33
    const val CALL_INVITE = 0x40
    const val CALL_ACCEPT = 0x41
    const val CALL_REJECT = 0x42
    const val CALL_HANGUP = 0x43
    const val RELAY_MSG = 0x50
    const val RELAY_RESULT = 0x51
    const val RELAY_PRESENCE = 0x52
    const val BYE = 0x60

    fun name(type: Int): String = when (type) {
        HELLO -> "HELLO"
        HELLO_ACK -> "HELLO_ACK"
        PING -> "PING"
        PONG -> "PONG"
        TEXT -> "TEXT"
        DELIVERED -> "DELIVERED"
        TYPING -> "TYPING"
        FILE_OFFER -> "FILE_OFFER"
        FILE_CHUNK -> "FILE_CHUNK"
        FILE_RESULT -> "FILE_RESULT"
        FILE_DONE -> "FILE_DONE"
        CALL_INVITE -> "CALL_INVITE"
        CALL_ACCEPT -> "CALL_ACCEPT"
        CALL_REJECT -> "CALL_REJECT"
        CALL_HANGUP -> "CALL_HANGUP"
        RELAY_MSG -> "RELAY_MSG"
        RELAY_RESULT -> "RELAY_RESULT"
        RELAY_PRESENCE -> "RELAY_PRESENCE"
        BYE -> "BYE"
        else -> "0x%02x".format(type)
    }
}

/** Абстракция канала с `SOF1`-фреймингом: сейчас это TCP (`Link`), дальше — UDP-путь. */
interface FrameChannel {
    val remoteHost: String
    fun sendRaw(bytes: ByteArray)
    fun readFrame(): Frame
    fun close()
}

class Frame(val type: Int, val flags: Int, val payload: ByteArray) {
    val encrypted: Boolean get() = (flags and FrameCodec.FLAG_ENCRYPTED) != 0
}

/** `SOF1`-фрейминг, см. docs/PROTOCOL.md §2. */
object FrameCodec {
    const val HEADER_SIZE = 12
    const val MAX_PAYLOAD = 4 * 1024 * 1024
    const val FLAG_ENCRYPTED = 1

    private val MAGIC = byteArrayOf('S'.code.toByte(), 'O'.code.toByte(), 'F'.code.toByte(), '1'.code.toByte())

    fun encode(type: Int, payload: ByteArray, flags: Int = 0): ByteArray {
        require(payload.size <= MAX_PAYLOAD) { "frame payload too large: ${payload.size}" }
        val out = ByteArray(HEADER_SIZE + payload.size)
        System.arraycopy(MAGIC, 0, out, 0, 4)
        out[4] = type.toByte()
        out[5] = flags.toByte()
        out[6] = 0
        out[7] = 0
        writeInt(out, 8, payload.size)
        System.arraycopy(payload, 0, out, HEADER_SIZE, payload.size)
        return out
    }

    fun read(input: InputStream): Frame {
        val header = ByteArray(HEADER_SIZE)
        readFully(input, header)
        if (header[0] != MAGIC[0] || header[1] != MAGIC[1] || header[2] != MAGIC[2] || header[3] != MAGIC[3]) {
            throw IOException("SoF: bad frame magic")
        }
        val type = header[4].toInt() and 0xFF
        val flags = header[5].toInt() and 0xFF
        val length = readInt(header, 8)
        if (length < 0 || length > MAX_PAYLOAD) throw IOException("SoF: bad frame length $length")
        val payload = ByteArray(length)
        readFully(input, payload)
        return Frame(type, flags, payload)
    }

    fun readFully(input: InputStream, buffer: ByteArray) {
        var read = 0
        while (read < buffer.size) {
            val n = input.read(buffer, read, buffer.size - read)
            if (n < 0) throw EOFException("SoF: stream closed after $read/${buffer.size} bytes")
            read += n
        }
    }

    fun writeInt(target: ByteArray, offset: Int, value: Int) {
        target[offset] = (value ushr 24).toByte()
        target[offset + 1] = (value ushr 16).toByte()
        target[offset + 2] = (value ushr 8).toByte()
        target[offset + 3] = value.toByte()
    }

    fun readInt(source: ByteArray, offset: Int): Int =
        ((source[offset].toInt() and 0xFF) shl 24) or
            ((source[offset + 1].toInt() and 0xFF) shl 16) or
            ((source[offset + 2].toInt() and 0xFF) shl 8) or
            (source[offset + 3].toInt() and 0xFF)
}

/**
 * Ключи, полученные из рукопожатия. Медиа-ключи РАЗНЫЕ для каждого направления:
 * общий ключ + счётчик с нуля в обе стороны означал бы переиспользование GCM-nonce.
 */
class SessionKeys(
    val sendKey: ByteArray,
    val recvKey: ByteArray,
    val ivPrefix: ByteArray,
    val mediaSendKey: ByteArray,
    val mediaRecvKey: ByteArray,
    val mediaIvPrefix: ByteArray
)

/**
 * Шифрованный канал поверх установленного TCP-соединения.
 * Nonce = ivPrefix(8) || counter(4 BE); счётчики независимы для каждого направления,
 * TCP гарантирует порядок, поэтому повтор/разрыв нумерации считается атакой.
 */
class SecureSession(
    private val sendKey: ByteArray,
    private val recvKey: ByteArray,
    val ivPrefix: ByteArray,
    val mediaSendKey: ByteArray,
    val mediaRecvKey: ByteArray,
    val mediaIvPrefix: ByteArray
) {
    private var sendCounter = 0L
    private var recvCounter = 0L

    @Synchronized
    fun seal(type: Int, plaintext: ByteArray): ByteArray {
        val counter = sendCounter++
        val nonce = sessionNonce(counter)
        val cipherText = Crypto.aesEncrypt(sendKey, nonce, plaintext, byteArrayOf(type.toByte()))
        return FrameCodec.encode(type, cipherText, FrameCodec.FLAG_ENCRYPTED)
    }

    @Synchronized
    fun open(frame: Frame): ByteArray {
        if (!frame.encrypted) throw IOException("SoF: expected encrypted frame")
        val counter = recvCounter
        val plaintext = try {
            Crypto.aesDecrypt(recvKey, sessionNonce(counter), frame.payload, byteArrayOf(frame.type.toByte()))
        } catch (e: Exception) {
            throw IOException("SoF: frame auth failed (${FrameType.name(frame.type)})", e)
        }
        recvCounter = counter + 1
        return plaintext
    }

    /** Шифрование медиа-пакета: свой ключ и свой nonce-префикс для каждого направления. */
    fun sealMedia(sequence: Long, payload: ByteArray): ByteArray =
        Crypto.aesEncrypt(mediaSendKey, mediaNonce(sequence), payload, byteArrayOf(0x4D))

    fun openMedia(sequence: Long, payload: ByteArray): ByteArray? = try {
        Crypto.aesDecrypt(mediaRecvKey, mediaNonce(sequence), payload, byteArrayOf(0x4D))
    } catch (e: Exception) {
        null
    }

    private fun mediaNonce(counter: Long): ByteArray {
        val nonce = ByteArray(12)
        System.arraycopy(mediaIvPrefix, 0, nonce, 0, 8)
        nonce[8] = (counter ushr 24).toByte()
        nonce[9] = (counter ushr 16).toByte()
        nonce[10] = (counter ushr 8).toByte()
        nonce[11] = counter.toByte()
        return nonce
    }

    private fun sessionNonce(counter: Long): ByteArray {
        val nonce = ByteArray(12)
        System.arraycopy(ivPrefix, 0, nonce, 0, 8)
        nonce[8] = (counter ushr 24).toByte()
        nonce[9] = (counter ushr 16).toByte()
        nonce[10] = (counter ushr 8).toByte()
        nonce[11] = counter.toByte()
        return nonce
    }
}

/** Вывод ключей сессии из общего секрета ECDH, см. docs/PROTOCOL.md §3. */
object SessionKdf {
    private val SESSION_INFO = "SoF/v1/session".toByteArray(Charsets.UTF_8)
    private val MEDIA_INFO = "SoF/v1/media".toByteArray(Charsets.UTF_8)

    fun derive(
        ownEphemeralPrivate: java.security.PrivateKey,
        peerEphemeralPublic: java.security.PublicKey,
        nonceClient: ByteArray,
        nonceServer: ByteArray,
        isClient: Boolean
    ): SessionKeys {
        val shared = Crypto.ecdh(ownEphemeralPrivate, peerEphemeralPublic)
        val ikm = Crypto.sha256(shared)
        val salt = Crypto.sha256(nonceClient, nonceServer)
        val material = Crypto.hkdf(ikm, salt, SESSION_INFO, 72)
        val media = Crypto.hkdf(ikm, salt, MEDIA_INFO, 72)
        val keyClient = material.copyOfRange(0, 32)
        val keyServer = material.copyOfRange(32, 64)
        val ivPrefix = material.copyOfRange(64, 72)
        val mediaClient = media.copyOfRange(0, 32)
        val mediaServer = media.copyOfRange(32, 64)
        val mediaIv = media.copyOfRange(64, 72)
        return if (isClient) {
            SessionKeys(keyClient, keyServer, ivPrefix, mediaClient, mediaServer, mediaIv)
        } else {
            SessionKeys(keyServer, keyClient, ivPrefix, mediaServer, mediaClient, mediaIv)
        }
    }
}
