package dev.sof.messenger.net

import dev.sof.messenger.core.Frame
import dev.sof.messenger.core.FrameChannel
import dev.sof.messenger.core.FrameCodec
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.Socket

/** TCP-соединение с `SOF1`-фреймингом. Потокобезопасная запись, блокирующее чтение. */
class Link(val socket: Socket) : FrameChannel {

    private val input: InputStream = BufferedInputStream(socket.getInputStream(), 64 * 1024)
    private val output: OutputStream = BufferedOutputStream(socket.getOutputStream(), 64 * 1024)
    private val writeLock = Any()

    @Volatile
    private var closed = false

    override val remoteHost: String
        get() = try {
            socket.inetAddress?.hostAddress ?: ""
        } catch (e: Exception) {
            ""
        }

    override fun sendRaw(bytes: ByteArray) {
        synchronized(writeLock) {
            if (closed) throw IllegalStateException("link closed")
            output.write(bytes)
            output.flush()
        }
    }

    fun sendPlain(type: Int, payload: ByteArray) = sendRaw(FrameCodec.encode(type, payload, 0))

    override fun readFrame(): Frame = FrameCodec.read(input)

    override fun close() {
        closed = true
        try {
            socket.close()
        } catch (e: Exception) {
            // уже закрыт
        }
    }
}
