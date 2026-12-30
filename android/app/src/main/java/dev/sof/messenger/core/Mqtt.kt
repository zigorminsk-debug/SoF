package dev.sof.messenger.core

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket

/**
 * Минимальный MQTT 3.1.1 клиент (QoS 0/1, только то, что нужно рандеву SoF).
 * Использует бесплатные публичные брокеры — своего сервера нет.
 * ВАЖНО: содержимое сообщений всегда E2E-зашифровано (mailbox-конверт), брокер видит только
 * хеш-топик и шифртекст.
 */
class MqttCodec {

    companion object {
        const val CONNECT = 1
        const val CONNACK = 2
        const val PUBLISH = 3
        const val PUBACK = 4
        const val SUBSCRIBE = 8
        const val SUBACK = 9
        const val PINGREQ = 12
        const val PINGRESP = 13
        const val DISCONNECT = 14

        fun encodeRemainingLength(length: Int): ByteArray {
            var value = length
            val out = ArrayList<Byte>(4)
            do {
                var digit = value % 128
                value /= 128
                if (value > 0) digit = digit or 0x80
                out.add(digit.toByte())
            } while (value > 0)
            return out.toByteArray()
        }

        fun readRemainingLength(input: InputStream): Int {
            var multiplier = 1
            var value = 0
            var read = 0
            while (true) {
                val digit = input.read()
                if (digit < 0) throw java.io.EOFException("mqtt: stream closed")
                value += (digit and 0x7F) * multiplier
                multiplier *= 128
                read++
                if ((digit and 0x80) == 0) break
                if (read > 4) throw java.io.IOException("mqtt: bad remaining length")
            }
            return value
        }

        fun encodeUtf8(text: String): ByteArray {
            val bytes = text.toByteArray(Charsets.UTF_8)
            val out = ByteArray(2 + bytes.size)
            out[0] = (bytes.size ushr 8).toByte()
            out[1] = bytes.size.toByte()
            System.arraycopy(bytes, 0, out, 2, bytes.size)
            return out
        }

        fun encodeConnect(clientId: String, keepAliveSeconds: Int = 60): ByteArray {
            val variableHeader = Crypto.concat(
                encodeUtf8("MQTT"),
                byteArrayOf(4, 0x02), // уровень 3.1.1, clean session
                byteArrayOf((keepAliveSeconds ushr 8).toByte(), keepAliveSeconds.toByte())
            )
            val payload = encodeUtf8(clientId)
            val body = Crypto.concat(variableHeader, payload)
            return Crypto.concat(byteArrayOf((CONNECT shl 4).toByte()), encodeRemainingLength(body.size), body)
        }

        fun encodeSubscribe(packetId: Int, topic: String, qos: Int = 1): ByteArray {
            val body = Crypto.concat(
                byteArrayOf((packetId ushr 8).toByte(), packetId.toByte()),
                encodeUtf8(topic),
                byteArrayOf(qos.toByte())
            )
            return Crypto.concat(
                byteArrayOf(((SUBSCRIBE shl 4) or 0x02).toByte()),
                encodeRemainingLength(body.size),
                body
            )
        }

        fun encodePublish(topic: String, payload: ByteArray, qos: Int, packetId: Int): ByteArray {
            val topicBytes = encodeUtf8(topic)
            val body = if (qos > 0) {
                Crypto.concat(topicBytes, byteArrayOf((packetId ushr 8).toByte(), packetId.toByte()), payload)
            } else {
                Crypto.concat(topicBytes, payload)
            }
            val header = ((PUBLISH shl 4) or (qos shl 1)).toByte()
            return Crypto.concat(byteArrayOf(header), encodeRemainingLength(body.size), body)
        }

        fun encodePingreq(): ByteArray = byteArrayOf((PINGREQ shl 4).toByte(), 0)

        fun encodeDisconnect(): ByteArray = byteArrayOf((DISCONNECT shl 4).toByte(), 0)

        fun encodePuback(packetId: Int): ByteArray =
            byteArrayOf(((PUBACK shl 4).toByte()), 2, (packetId ushr 8).toByte(), packetId.toByte())

        class Packet(val type: Int, val flags: Int, val body: ByteArray)

        fun readPacket(input: InputStream): Packet {
            val first = input.read()
            if (first < 0) throw java.io.EOFException("mqtt: stream closed")
            val remaining = readRemainingLength(input)
            val body = ByteArray(remaining)
            var read = 0
            while (read < remaining) {
                val n = input.read(body, read, remaining - read)
                if (n < 0) throw java.io.EOFException("mqtt: short packet")
                read += n
            }
            return Packet((first ushr 4) and 0x0F, first and 0x0F, body)
        }

        /** Разбирает PUBLISH: тема, (packetId), payload. */
        fun parsePublish(packet: Packet): Triple<String, Int, ByteArray> {
            val qos = (packet.flags ushr 1) and 0x03
            val topicLength = ((packet.body[0].toInt() and 0xFF) shl 8) or (packet.body[1].toInt() and 0xFF)
            val topic = String(packet.body, 2, topicLength, Charsets.UTF_8)
            var offset = 2 + topicLength
            var packetId = 0
            if (qos > 0) {
                packetId = ((packet.body[offset].toInt() and 0xFF) shl 8) or (packet.body[offset + 1].toInt() and 0xFF)
                offset += 2
            }
            return Triple(topic, packetId, packet.body.copyOfRange(offset, packet.body.size))
        }
    }
}

class MqttClient(
    private val brokerHost: String,
    private val brokerPort: Int,
    private val clientId: String,
    private val onMessage: (topic: String, payload: ByteArray) -> Unit,
    private val log: (String) -> Unit
) {
    private var socket: Socket? = null
    private var input: InputStream? = null
    private var output: OutputStream? = null
    private val writeLock = Any()
    private var packetCounter = 1

    @Volatile
    var connected: Boolean = false
        private set

    @Volatile
    private var closed = false

    fun open(timeoutMs: Int = 6000): Boolean {
        return try {
            val s = Socket()
            s.tcpNoDelay = true
            s.connect(InetSocketAddress(brokerHost, brokerPort), timeoutMs)
            s.soTimeout = 0
            socket = s
            input = BufferedInputStream(s.getInputStream(), 16 * 1024)
            output = BufferedOutputStream(s.getOutputStream(), 16 * 1024)
            send(MqttCodec.encodeConnect(clientId))
            val connack = MqttCodec.readPacket(input!!)
            if (connack.type != MqttCodec.CONNACK) {
                log("$brokerHost: не CONNACK (тип ${connack.type})")
                close()
                return false
            }
            val returnCode = if (connack.body.size >= 2) connack.body[1].toInt() else -1
            if (returnCode != 0) {
                log("$brokerHost: CONNACK код $returnCode")
                close()
                return false
            }
            connected = true
            log("подключились к free-брокеру $brokerHost:$brokerPort")
            true
        } catch (e: Exception) {
            log("$brokerHost: ${e.message}")
            close()
            false
        }
    }

    fun subscribe(topic: String): Boolean {
        val id = nextPacketId()
        return try {
            send(MqttCodec.encodeSubscribe(id, topic))
            true
        } catch (e: Exception) {
            log("subscribe: ${e.message}")
            false
        }
    }

    fun publish(topic: String, payload: ByteArray, qos: Int = 1): Boolean {
        if (!connected) return false
        return try {
            send(MqttCodec.encodePublish(topic, payload, qos, nextPacketId()))
            true
        } catch (e: Exception) {
            log("publish: ${e.message}")
            connected = false
            false
        }
    }

    fun ping() {
        try {
            send(MqttCodec.encodePingreq())
        } catch (e: Exception) {
            connected = false
        }
    }

    /** Блокирующий цикл чтения; выходит при закрытии или ошибке. */
    fun loop() {
        val stream = input ?: return
        while (!closed && connected) {
            try {
                val packet = MqttCodec.readPacket(stream)
                when (packet.type) {
                    MqttCodec.PUBLISH -> {
                        val (topic, packetId, payload) = MqttCodec.parsePublish(packet)
                        onMessage(topic, payload)
                        if (packetId > 0) send(MqttCodec.encodePuback(packetId))
                    }
                    MqttCodec.PUBACK, MqttCodec.SUBACK, MqttCodec.PINGRESP -> Unit
                    else -> Unit
                }
            } catch (e: Exception) {
                if (!closed) log("$brokerHost: обрыв (${e.message})")
                break
            }
        }
        connected = false
    }

    fun close() {
        closed = true
        connected = false
        try {
            if (output != null && socket?.isConnected == true) send(MqttCodec.encodeDisconnect())
        } catch (e: Exception) {
            // игнорируем
        }
        try {
            socket?.close()
        } catch (e: Exception) {
            // игнорируем
        }
        socket = null
        input = null
        output = null
    }

    private fun nextPacketId(): Int {
        packetCounter = if (packetCounter >= 65535) 1 else packetCounter + 1
        return packetCounter
    }

    private fun send(bytes: ByteArray) {
        val stream = output ?: throw java.io.IOException("mqtt: not connected")
        synchronized(writeLock) {
            stream.write(bytes)
            stream.flush()
        }
    }
}
