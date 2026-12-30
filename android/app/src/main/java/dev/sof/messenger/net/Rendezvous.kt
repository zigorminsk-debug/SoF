package dev.sof.messenger.net

import dev.sof.messenger.core.Crypto
import dev.sof.messenger.core.Identity
import dev.sof.messenger.core.Json
import dev.sof.messenger.core.Logx
import dev.sof.messenger.core.Mailbox
import dev.sof.messenger.core.MqttClient
import dev.sof.messenger.core.Stun
import dev.sof.messenger.core.aLong
import dev.sof.messenger.core.anInt
import dev.sof.messenger.core.asObj
import dev.sof.messenger.core.str
import dev.sof.messenger.core.Identity
import dev.sof.messenger.data.Contact

/**
 * Рандеву через БЕСПЛАТНЫЕ публичные серверы (своего сервера нет):
 *
 *  * STUN (`stun.l.google.com` и др.) — узнать свой внешний адрес:порт;
 *  * публичные MQTT-брокеры (`broker.hivemq.com`, `test.mosquitto.org`, `broker.emqx.io`) —
 *    обмен «офферами» с кандидатами и передача зашифрованных кадров, когда прямой путь недоступен.
 *
 * Приватность: топик — это хеш номера, а всё содержимое — mailbox-конверт (E2E, читает только адресат).
 * Брокер/STUN видят только факт и объём трафика.
 */
class Rendezvous(
    private val identity: Identity,
    private val displayName: () -> String,
    private val fcmToken: () -> String,
    private val tcpPort: () -> Int,
    private val udpPort: () -> Int,
    private val brokers: List<String>,
    private val stunServers: List<String> = Stun.DEFAULT_SERVERS,
    private val onOffer: (from: String, candidates: List<Candidate>) -> Unit,
    private val onProbe: (from: String, publicKeyHex: String, name: String, callId: String) -> Unit,
    private val onIntro: (from: String, publicKeyHex: String, name: String) -> Unit,
    private val onFrame: (from: String, frameType: Int, payload: ByteArray) -> Unit,
    private val onCallSignal: (from: String, signal: Map<String, Any?>) -> Unit,
    private val log: (String) -> Unit
) {

    class Candidate(val host: String, val port: Int, val kind: String) {
        override fun toString(): String = "$kind://$host:$port"
    }

    companion object {
        val DEFAULT_BROKERS: List<String> = dev.sof.messenger.core.FreeServers.BROKERS

        fun topicFor(number: String): String {
            val hash = Crypto.hex(Crypto.sha256(number.toByteArray(Charsets.UTF_8)))
            return "sof/v1/r/" + hash.substring(0, 24)
        }
    }

    @Volatile
    private var running = false

    @Volatile
    private var client: MqttClient? = null

    @Volatile
    var externalEndpoint: Stun.Endpoint? = null
        private set

    @Volatile
    var connectedBroker: String = ""
        private set

    private var thread: Thread? = null
    private var stunThread: Thread? = null
    private var brokerIndex = 0
    private val inbox = topicFor(identity.number)

    val isRunning: Boolean get() = running
    val isConnected: Boolean get() = client?.connected == true

    fun start() {
        if (running) return
        running = true
        log("рандеву через free-серверы: STUN + MQTT ($inbox)")
        stunThread = Thread({ refreshExternal() }, "sof-stun").apply { isDaemon = true; start() }
        thread = Thread({ brokerLoop() }, "sof-mqtt").apply { isDaemon = true; start() }
    }

    fun stop() {
        running = false
        client?.close()
        client = null
        connectedBroker = ""
    }

    /** Обновляет внешний адрес через бесплатные STUN-серверы. */
    fun refreshExternal(): Stun.Endpoint? {
        val endpoint = Stun.discover(stunServers)
        externalEndpoint = endpoint
        if (endpoint != null) log("внешний UDP: ${endpoint.host}:${endpoint.port}")
        return endpoint
    }

    /** Кандидаты, которые мы предлагаем собеседнику. */
    fun localCandidates(): List<Candidate> {
        val result = mutableListOf<Candidate>()
        val tcp = tcpPort()
        val udp = udpPort()
        val external = externalEndpoint
        if (external != null) {
            result.add(Candidate(external.host, udp, "udp"))
            result.add(Candidate(external.host, tcp, "tcp"))
        }
        for (address in localAddresses()) {
            result.add(Candidate(address, tcp, "tcp"))
            result.add(Candidate(address, udp, "udp"))
        }
        return result
    }

    /** Публикует оффер (кандидаты + метаданные) в инбокс собеседника. */
    fun publishOffer(contact: Contact): Boolean {
        val candidates = localCandidates().map { mapOf("h" to it.host, "p" to it.port, "k" to it.kind) }
        return publishSealed(
            contact,
            linkedMapOf(
                "t" to "offer",
                "n" to identity.number,
                "nm" to displayName(),
                "fcm" to fcmToken(),
                "ts" to System.currentTimeMillis(),
                "c" to candidates
            )
        )
    }

    /** Отправляет зашифрованный кадр SoF через free-брокер (fallback-транспорт). */
    fun sendFrame(contact: Contact, frameType: Int, payload: ByteArray): Boolean = publishSealed(
        contact,
        linkedMapOf(
            "t" to "frame",
            "ft" to frameType,
            "d" to Crypto.b64(payload),
            "ts" to System.currentTimeMillis()
        )
    )

    /** Сигнализация звонка (invite/accept/reject/hangup) через free-брокер. */
    fun sendCallSignal(contact: Contact, signal: Map<String, Any?>): Boolean =
        publishSealed(contact, linkedMapOf("t" to "call") + signal)

    private fun publishSealed(contact: Contact, inner: Map<String, Any?>): Boolean =
        publishSealedTo(contact.number, contact.publicKeyHex, inner)

    /** Зашифрованное сообщение на известный публичный ключ (ответ на probe, intro). */
    fun publishSealedTo(number: String, peerPublicHex: String, inner: Map<String, Any?>): Boolean {
        val active = client ?: return false
        if (!active.connected) return false
        val peerPublic = try {
            Crypto.unhex(peerPublicHex)
        } catch (e: Exception) {
            return false
        }
        if (peerPublic.size != 65) return false
        if (Identity.numberFor(peerPublic) != number) {
            log("publishSealedTo: ключ не соответствует номеру $number")
            return false
        }
        return try {
            val keys = Mailbox.keys(identity, peerPublic, identity.number, number)
            val envelope = Mailbox.seal(keys, identity, Json.write(inner).toByteArray(Charsets.UTF_8))
            val ok = active.publish(topicFor(number), Json.write(envelope).toByteArray(Charsets.UTF_8), qos = 1)
            if (!ok) log("не удалось опубликовать для $number")
            ok
        } catch (e: Exception) {
            log("publish: ${e.message}")
            false
        }
    }

    /**
     * «Знакомство» открытым текстом: вызывающий может знать только номер, а номер — это хеш ключа.
     * В сообщении наш номер, наш публичный ключ и callId; получатель проверит, что ключ
     * действительно порождает номер (подделать чужой номер без ключа нельзя).
     */
    fun publishProbe(number: String, callId: String): Boolean {
        val active = client ?: return false
        if (!active.connected) return false
        val message = Json.write(
            linkedMapOf(
                "t" to "probe",
                "n" to identity.number,
                "nm" to displayName(),
                "pub" to Crypto.hex(identity.publicBytes),
                "callId" to callId,
                "ts" to System.currentTimeMillis()
            )
        )
        return try {
            active.publish(topicFor(number), message.toByteArray(Charsets.UTF_8), qos = 1)
        } catch (e: Exception) {
            log("probe: ${e.message}")
            false
        }
    }

    private fun brokerLoop() {
        while (running) {
            val broker = brokers.getOrNull(brokerIndex % maxOf(1, brokers.size)) ?: DEFAULT_BROKERS[0]
            brokerIndex++
            val host = broker.substringBeforeLast(':')
            val port = broker.substringAfterLast(':').toIntOrNull() ?: 1883
            val clientId = "sof-" + identity.fingerprint.take(10) + "-" + Crypto.hex(Crypto.randomBytes(3))
            val connection = MqttClient(host, port, clientId, { _, payload -> handleMessage(payload) }, { line -> log(line) })
            if (!connection.open()) {
                sleep(4000)
                continue
            }
            client = connection
            connectedBroker = broker
            connection.subscribe(inbox)
            Logx.i("rz", "инбокс $inbox подписан на $broker")
            // последний известный внешний адрес мог устареть
            if (externalEndpoint == null) refreshExternal()
            var lastPing = System.currentTimeMillis()
            val ticker = Thread({
                while (running && connection.connected) {
                    Thread.sleep(1000)
                    if (System.currentTimeMillis() - lastPing > 25000) {
                        connection.ping()
                        lastPing = System.currentTimeMillis()
                    }
                }
            }, "sof-mqtt-ping").apply { isDaemon = true; start() }
            connection.loop()
            ticker.interrupt()
            client = null
            connectedBroker = ""
            connection.close()
            if (running) sleep(3000)
        }
    }

    private fun handleMessage(payload: ByteArray) {
        try {
            val raw = String(payload, Charsets.UTF_8)
            val head = Json.parse(raw).asObj()
            if (head.str("t") == "probe") {
                val number = head.str("n")
                val publicHex = head.str("pub")
                val publicBytes = try {
                    Crypto.unhex(publicHex)
                } catch (e: Exception) {
                    null
                }
                if (publicBytes == null || publicBytes.size != 65) {
                    log("probe: плохой ключ")
                    return
                }
                if (Identity.numberFor(publicBytes) != number) {
                    log("probe: ключ не порождает номер $number — отбрасываю")
                    return
                }
                onProbe(number, publicHex, head.str("nm"), head.str("callId"))
                return
            }
            val envelope = Json.parse(raw).asObj()
            val opened = Mailbox.open(identity, envelope) ?: run {
                log("конверт не расшифровался (чужой?)")
                return
            }
            val (from, plain) = opened
            val inner = Json.parse(String(plain, Charsets.UTF_8)).asObj()
            when (inner.str("t")) {
                "offer" -> {
                    val candidates = (inner["c"] as? List<*>)?.mapNotNull { item ->
                        val json = item.asObj()
                        val host = json.str("h")
                        val port = json.anInt("p")
                        val kind = json.str("k")
                        if (host.isEmpty() || port == 0) null else Candidate(host, port, kind)
                    } ?: emptyList()
                    onOffer(from, candidates)
                }
                "frame" -> {
                    val frameType = inner.anInt("ft")
                    val data = try {
                        Crypto.unb64(inner.str("d"))
                    } catch (e: Exception) {
                        return
                    }
                    onFrame(from, frameType, data)
                }
                "intro" -> onIntro(from, envelope.str("pub"), inner.str("nm"))
                "call" -> onCallSignal(from, inner)
                else -> log("неизвестный тип сообщения: ${inner.str("t")}")
            }
        } catch (e: Exception) {
            log("handleMessage: ${e.message}")
        }
    }

    private fun localAddresses(): List<String> {
        val result = mutableListOf<String>()
        try {
            for (networkInterface in java.net.NetworkInterface.getNetworkInterfaces()) {
                if (!networkInterface.isUp || networkInterface.isLoopback) continue
                for (address in networkInterface.inetAddresses) {
                    if (address is java.net.Inet4Address && !address.isLoopbackAddress) {
                        address.hostAddress?.let { result.add(it) }
                    }
                }
            }
        } catch (e: Exception) {
            log("localAddresses: ${e.message}")
        }
        return result
    }

    private fun sleep(ms: Long) {
        try {
            Thread.sleep(ms)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }
}
