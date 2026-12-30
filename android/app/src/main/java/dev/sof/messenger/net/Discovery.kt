package dev.sof.messenger.net

import dev.sof.messenger.core.Json
import dev.sof.messenger.core.Logx
import dev.sof.messenger.core.aLong
import dev.sof.messenger.core.anInt
import dev.sof.messenger.core.asObj
import dev.sof.messenger.core.str
import java.net.DatagramPacket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.SocketAddress

/**
 * LAN-обнаружение: multicast-побудка. Устройства в одной сети узнают адрес друг друга
 * и поднимают прямой TCP-канал (самый быстрый и бесплатный вариант).
 */
class Discovery(
    private val selfNumber: String,
    private val displayName: String,
    private val tcpPort: Int,
    private val onBeacon: (Beacon) -> Unit
) {

    data class Beacon(val number: String, val name: String, val host: String, val tcpPort: Int, val ts: Long)

    companion object {
        const val GROUP = "239.255.72.79"
        const val PORT = 47543
        private const val BEACON_INTERVAL_MS = 5000L
    }

    @Volatile
    private var running = false
    private var socket: MulticastSocket? = null
    private var beaconThread: Thread? = null
    private var listenThread: Thread? = null
    private val group: InetAddress = InetAddress.getByName(GROUP)

    fun start() {
        if (running) return
        running = true
        try {
            val s = MulticastSocket(null as SocketAddress?)
            s.reuseAddress = true
            s.bind(InetSocketAddress(PORT))
            s.joinGroup(group)
            s.soTimeout = 1000
            socket = s
        } catch (e: Exception) {
            Logx.i("lan", "multicast недоступен: ${e.message}")
            running = false
            return
        }

        listenThread = Thread({
            val buffer = ByteArray(2048)
            while (running) {
                try {
                    val packet = DatagramPacket(buffer, buffer.size)
                    socket?.receive(packet)
                    val text = String(packet.data, 0, packet.length, Charsets.UTF_8)
                    val json = Json.parse(text).asObj()
                    if (json.str("sof") != "beacon") continue
                    val number = json.str("number")
                    if (number.isEmpty() || number == selfNumber) continue
                    onBeacon(
                        Beacon(
                            number = number,
                            name = json.str("name"),
                            host = packet.address.hostAddress ?: "",
                            tcpPort = json.anInt("tcpPort"),
                            ts = json.aLong("ts")
                        )
                    )
                } catch (e: Exception) {
                    if (!running) break
                }
            }
        }, "sof-lan-listen").apply { isDaemon = true; start() }

        beaconThread = Thread({
            while (running) {
                try {
                    val payload = Json.write(
                        mapOf(
                            "sof" to "beacon",
                            "v" to 1,
                            "number" to selfNumber,
                            "name" to displayName,
                            "tcpPort" to tcpPort,
                            "ts" to System.currentTimeMillis()
                        )
                    ).toByteArray(Charsets.UTF_8)
                    socket?.send(DatagramPacket(payload, payload.size, group, PORT))
                } catch (e: Exception) {
                    Logx.i("lan", "beacon: ${e.message}")
                }
                Thread.sleep(BEACON_INTERVAL_MS)
            }
        }, "sof-lan-beacon").apply { isDaemon = true; start() }
    }

    fun stop() {
        running = false
        try {
            socket?.leaveGroup(group)
        } catch (e: Exception) {
            // игнорируем
        }
        try {
            socket?.close()
        } catch (e: Exception) {
            // игнорируем
        }
        socket = null
    }
}
