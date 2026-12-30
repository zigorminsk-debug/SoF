package dev.sof.messenger.net

import dev.sof.messenger.core.FrameChannel
import dev.sof.messenger.core.SecureSession

/** Установленная, аутентифицированная и зашифрованная сессия с конкретным абонентом. */
class PeerSession(
    val number: String,
    val displayName: String,
    val publicKey: ByteArray,
    val channel: FrameChannel,
    val secure: SecureSession,
    val remoteTcpPort: Int,
    val remoteUdpPort: Int,
    val remoteFcmToken: String,
    val isClient: Boolean,
    val channelName: String
) {
    @Volatile
    var alive: Boolean = true

    @Volatile
    var lastActivity: Long = System.currentTimeMillis()

    @Volatile
    var rttMs: Long = -1

    val remoteHost: String get() = channel.remoteHost

    fun send(type: Int, payload: ByteArray) {
        if (!alive) throw IllegalStateException("session closed")
        channel.sendRaw(secure.seal(type, payload))
    }

    fun close() {
        alive = false
        channel.close()
    }
}
