package dev.sof.messenger.core

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress

/**
 * Минимальный STUN-клиент (RFC 5389, Binding Request) на бесплатных публичных серверах.
 * Нужен, чтобы узнать свой внешний адрес:порт и предложить его собеседнику в рандеву —
 * без этого «пара» за NAT не поднимается.
 */
object Stun {

    private const val MAGIC = 0x2112A442
    private const val TYPE_BINDING_REQUEST = 0x0001
    private const val TYPE_BINDING_SUCCESS = 0x0101
    private const val ATTR_MAPPED_ADDRESS = 0x0001
    private const val ATTR_XOR_MAPPED_ADDRESS = 0x0020

    /** Бесплатные STUN-серверы (без регистрации). */
    val DEFAULT_SERVERS: List<String> = FreeServers.STUN

    class Endpoint(val host: String, val port: Int, val localPort: Int) {
        override fun toString(): String = "$host:$port (local $localPort)"
    }

    fun buildBindingRequest(transactionId: ByteArray): ByteArray {
        require(transactionId.size == 12) { "transaction id must be 12 bytes" }
        val packet = ByteArray(20)
        packet[0] = 0
        packet[1] = TYPE_BINDING_REQUEST.toByte()
        // длина атрибутов = 0
        packet[4] = (MAGIC ushr 24).toByte()
        packet[5] = (MAGIC ushr 16).toByte()
        packet[6] = (MAGIC ushr 8).toByte()
        packet[7] = MAGIC.toByte()
        System.arraycopy(transactionId, 0, packet, 8, 12)
        return packet
    }

    /** Разбирает Binding Success Response и достаёт внешний адрес:порт. */
    fun parseBindingResponse(packet: ByteArray, localPort: Int = 0): Endpoint? {
        if (packet.size < 20) return null
        val type = ((packet[0].toInt() and 0xFF) shl 8) or (packet[1].toInt() and 0xFF)
        if (type != TYPE_BINDING_SUCCESS) return null
        val length = ((packet[2].toInt() and 0xFF) shl 8) or (packet[3].toInt() and 0xFF)
        var offset = 20
        val end = minOf(packet.size, 20 + length)
        while (offset + 4 <= end) {
            val attrType = ((packet[offset].toInt() and 0xFF) shl 8) or (packet[offset + 1].toInt() and 0xFF)
            val attrLength = ((packet[offset + 2].toInt() and 0xFF) shl 8) or (packet[offset + 3].toInt() and 0xFF)
            val valueStart = offset + 4
            if (valueStart + attrLength > end) break
            if ((attrType == ATTR_XOR_MAPPED_ADDRESS || attrType == ATTR_MAPPED_ADDRESS) && attrLength >= 8) {
                val family = packet[valueStart + 1].toInt() and 0xFF
                if (family == 0x01) {
                    var port = ((packet[valueStart + 2].toInt() and 0xFF) shl 8) or (packet[valueStart + 3].toInt() and 0xFF)
                    val address = ByteArray(4)
                    System.arraycopy(packet, valueStart + 4, address, 0, 4)
                    if (attrType == ATTR_XOR_MAPPED_ADDRESS) {
                        port = port xor (MAGIC ushr 16)
                        address[0] = (address[0].toInt() xor (MAGIC ushr 24)).toByte()
                        address[1] = (address[1].toInt() xor (MAGIC ushr 16)).toByte()
                        address[2] = (address[2].toInt() xor (MAGIC ushr 8)).toByte()
                        address[3] = (address[3].toInt() xor MAGIC).toByte()
                    }
                    val host = InetAddress.getByAddress(address).hostAddress ?: continue
                    return Endpoint(host, port, localPort)
                }
            }
            offset = valueStart + ((attrLength + 3) and 3.inv())
        }
        return null
    }

    /** Спрашивает конкретный сервер. Возвращает внешний адрес и локальный порт сокета. */
    fun query(server: String, timeoutMs: Int = 1500): Endpoint? {
        val host = server.substringBeforeLast(':')
        val port = server.substringAfterLast(':').toIntOrNull() ?: 3478
        val socket = try {
            DatagramSocket()
        } catch (e: Exception) {
            Logx.i("stun", "нет UDP-сокета: ${e.message}")
            return null
        }
        return try {
            socket.soTimeout = timeoutMs
            val request = buildBindingRequest(Crypto.randomBytes(12))
            socket.send(DatagramPacket(request, request.size, InetSocketAddress(host, port)))
            val buffer = ByteArray(1024)
            val response = DatagramPacket(buffer, buffer.size)
            socket.receive(response)
            parseBindingResponse(buffer.copyOfRange(0, response.length), socket.localPort)
        } catch (e: Exception) {
            Logx.i("stun", "$server: ${e.message}")
            null
        } finally {
            try {
                socket.close()
            } catch (e: Exception) {
                // игнорируем
            }
        }
    }

    /**
     * Спрашивает STUN через уже открытый сокет — это единственный способ узнать внешний порт
     * именно медиа-канала: NAT часто выдаёт другой порт, чем у TCP-сессии, и звонок «в одну
     * сторону» получается как раз из-за этого.
     */
    fun query(server: String, socket: DatagramSocket, timeoutMs: Int = 900): Endpoint? {
        val host = server.substringBeforeLast(':')
        val port = server.substringAfterLast(':').toIntOrNull() ?: 3478
        val previousTimeout = try {
            socket.soTimeout
        } catch (e: Exception) {
            0
        }
        return try {
            socket.soTimeout = timeoutMs
            val request = buildBindingRequest(Crypto.randomBytes(12))
            socket.send(DatagramPacket(request, request.size, InetSocketAddress(host, port)))
            val buffer = ByteArray(1024)
            val deadline = System.currentTimeMillis() + timeoutMs
            while (System.currentTimeMillis() < deadline) {
                val response = DatagramPacket(buffer, buffer.size)
                socket.receive(response)
                val data = buffer.copyOfRange(0, response.length)
                // ответ может быть не от STUN (в сокет летят медиа-пакеты) — просто пропускаем
                if (data.size >= 20 && data[0] == 0.toByte() && data[1] == 0x01.toByte()) {
                    return parseBindingResponse(data, socket.localPort)
                }
            }
            null
        } catch (e: Exception) {
            Logx.i("stun", "$server через медиа-сокет: ${e.message}")
            null
        } finally {
            try {
                socket.soTimeout = previousTimeout
            } catch (e: Exception) {
                // сокет уже закрыт
            }
        }
    }

    /** Первый удачный STUN-ответ через конкретный сокет (для медиа-канала). */
    fun discoverWith(socket: DatagramSocket, servers: List<String> = DEFAULT_SERVERS): Endpoint? {
        for (server in servers) {
            val endpoint = query(server, socket)
            if (endpoint != null) {
                Logx.i("stun", "медиа-канал: внешний адрес $endpoint")
                return endpoint
            }
        }
        Logx.i("stun", "медиа-канал: внешний адрес неизвестен (STUN не ответил)")
        return null
    }

    /** Первый успешный ответ среди бесплатных серверов. */
    fun discover(servers: List<String> = DEFAULT_SERVERS): Endpoint? {
        for (server in servers) {
            val endpoint = query(server)
            if (endpoint != null) {
                Logx.i("stun", "внешний адрес: $endpoint (через $server)")
                return endpoint
            }
        }
        Logx.i("stun", "не удалось определить внешний адрес (STUN недоступен)")
        return null
    }
}
