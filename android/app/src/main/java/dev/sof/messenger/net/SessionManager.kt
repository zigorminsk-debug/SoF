package dev.sof.messenger.net

import dev.sof.messenger.core.ContactCard
import dev.sof.messenger.core.Crypto
import dev.sof.messenger.core.FcmSender
import dev.sof.messenger.core.Frame
import dev.sof.messenger.core.FrameType
import dev.sof.messenger.core.Identity
import dev.sof.messenger.core.Json
import dev.sof.messenger.core.Logx
import dev.sof.messenger.core.Mailbox
import dev.sof.messenger.core.Protocol
import dev.sof.messenger.core.SecureSession
import dev.sof.messenger.core.SessionKdf
import dev.sof.messenger.core.aLong
import dev.sof.messenger.core.anInt
import dev.sof.messenger.core.asObj
import dev.sof.messenger.core.str
import dev.sof.messenger.core.strList
import dev.sof.messenger.data.AppSettings
import dev.sof.messenger.data.Contact
import dev.sof.messenger.data.OutboxItem
import dev.sof.messenger.data.Store
import dev.sof.messenger.data.StoredMessage
import java.io.File
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Ядро связи: держит TCP-сервер, LAN-обнаружение, сессии, выбор канала, outbox,
 * релей (store-and-forward через онлайн-пира), файлы и звонки.
 */
class SessionManager(
    private val store: Store,
    val identity: Identity,
    private val listener: Listener
) {

    interface Listener {
        fun onMessage(peer: String, message: StoredMessage)
        fun onMessageStatus(peer: String, id: String, status: String)
        fun onProgress(peer: String, id: String, done: Long, total: Long)
        fun onIncomingCall(peer: String, callId: String)
        fun onCallState(state: String)
        fun onPeerStatus(number: String, online: Boolean)
        fun onLog(line: String)
    }

    companion object {
        private const val CONNECT_TIMEOUT_MS = 2500
        private const val FILE_CHUNK = 32 * 1024
        private const val MAX_RELAY_QUEUE = 64
        private const val RELAY_TTL_MS = 24L * 60 * 60 * 1000
        private const val PUSH_MAX_ENVELOPE = 3500
        private const val CLOUD_CHUNK = 12 * 1024
        private const val OFFER_INTERVAL_MS = 30000L
        private const val RZ_CONNECT_GAP_MS = 6000L
    }

    @Volatile
    var fcmSender: FcmSender? = null

    @Volatile
    var displayName: String = ""

    @Volatile
    var fcmToken: String = ""

    @Volatile
    private var running = false

    private var settings: AppSettings = AppSettings()

    @Volatile
    var myTcpPort: Int = 0
        private set

    private var serverSocket: ServerSocket? = null
    private var discovery: Discovery? = null
    private var audio: AudioEngine? = null
    private var rendezvous: Rendezvous? = null

    @Volatile
    private var lastOfferBroadcast = 0L

    /** Точки входа, которые собеседник прислал через free-сервер. */
    private val peerOffers = ConcurrentHashMap<String, List<Rendezvous.Candidate>>()

    private val sessions = ConcurrentHashMap<String, PeerSession>()
    private val discovered = ConcurrentHashMap<String, Discovery.Beacon>()
    private val lastConnectAttempt = ConcurrentHashMap<String, Long>()
    private val incomingFiles = ConcurrentHashMap<String, IncomingFile>()
    private val relayQueue = ConcurrentHashMap<String, ConcurrentLinkedQueue<RelayItem>>()
    private val threads = CopyOnWriteArrayList<Thread>()

    class IncomingFile(
        val id: String,
        val peer: String,
        val name: String,
        val size: Long,
        val sha256: String,
        val file: File,
        val out: java.io.OutputStream,
        var received: Long = 0
    )

    class RelayItem(val id: String, val from: String, val envelopeJson: String, val createdAt: Long)

    class CallState(
        val peer: String,
        val callId: String,
        val outgoing: Boolean,
        var localPort: Int,
        var remotePort: Int,
        var remoteHost: String = "",
        var remoteHostAlt: String = "",
        var mediaSend: ByteArray = ByteArray(32),
        var mediaRecv: ByteArray = ByteArray(32),
        var mediaIv: ByteArray = ByteArray(8),
        var signal: (Int, ByteArray) -> Unit = { _, _ -> },
        var answeredAt: Long = 0L,
        var notified: Boolean = false
    )

    /** Куда отправлять кадры: прямой канал или free-сервер. */
    private class PeerCtx(
        val number: String,
        val host: String,
        val mediaSend: ByteArray,
        val mediaRecv: ByteArray,
        val mediaIv: ByteArray,
        val out: (Int, ByteArray) -> Unit,
        val transport: String
    )

    private interface Outbound {
        val label: String
        val direct: Boolean
        fun send(type: Int, payload: ByteArray)
    }

    @Volatile
    var activeCall: CallState? = null
        private set

    // ---- жизненный цикл ------------------------------------------------------

    fun start() {
        if (running) return
        running = true
        settings = store.settings()
        startServer(settings.tcpPort)
        if (settings.discoveryEnabled) {
            val d = Discovery(identity.number, displayName, myTcpPort) { beacon -> onBeacon(beacon) }
            discovery = d
            d.start()
        }
        if (settings.rendezvousEnabled) startRendezvous()
        spawn("sof-outbox") { outboxLoop() }
        spawn("sof-pinger") { pingLoop() }
        Logx.i("net", "SoF запущен: TCP $myTcpPort, номер ${identity.number}")
    }

    fun stop() {
        running = false
        discovery?.stop()
        discovery = null
        try {
            serverSocket?.close()
        } catch (e: Exception) {
            // игнорируем
        }
        serverSocket = null
        rendezvous?.stop()
        rendezvous = null
        peerOffers.clear()
        for (session in sessions.values) session.close()
        sessions.clear()
        audio?.close()
        audio = null
        activeCall = null
    }

    fun isRunning(): Boolean = running

    fun reload(settings: AppSettings) {
        val needRestart = settings.tcpPort != this.settings.tcpPort ||
            settings.discoveryEnabled != this.settings.discoveryEnabled ||
            settings.relayEnabled != this.settings.relayEnabled ||
            settings.rendezvousEnabled != this.settings.rendezvousEnabled ||
            settings.brokers != this.settings.brokers
        this.settings = settings
        if (needRestart && running) {
            stop()
            start()
        }
    }

    private fun spawn(name: String, body: () -> Unit): Thread {
        val thread = Thread({
            try {
                body()
            } catch (e: Throwable) {
                Logx.i("net", "$name упал: ${e.message}")
            }
        }, name)
        thread.isDaemon = true
        thread.start()
        threads.add(thread)
        return thread
    }

    // ---- сервер --------------------------------------------------------------

    private fun startServer(preferredPort: Int) {
        var socket: ServerSocket? = try {
            ServerSocket().apply {
                reuseAddress = true
                bind(InetSocketAddress(preferredPort))
            }
        } catch (e: Exception) {
            Logx.i("net", "порт $preferredPort занят (${e.message}), беру свободный")
            try {
                ServerSocket(0)
            } catch (e2: Exception) {
                null
            }
        }
        if (socket == null) {
            Logx.i("net", "не удалось открыть TCP-сервер")
            return
        }
        val ss = socket
        serverSocket = ss
        myTcpPort = ss.localPort
        spawn("sof-accept") {
            while (running) {
                try {
                    val client = ss.accept()
                    spawn("sof-in-${client.port}") { handleIncoming(client) }
                } catch (e: Exception) {
                    if (!running) break
                    Thread.sleep(200)
                }
            }
        }
    }

    private fun handleIncoming(client: Socket) {
        client.tcpNoDelay = true
        client.soTimeout = 60000
        val link = Link(client)
        try {
            val helloFrame = link.readFrame()
            if (helloFrame.type != FrameType.HELLO) {
                link.close()
                return
            }
            val hello = Protocol.parseHello(helloFrame.payload)
            if (!Protocol.verifyHello(hello)) {
                Logx.i("net", "HELLO с неверной подписью от ${hello.number}")
                link.close()
                return
            }
            val ephemeral = Crypto.generateEcKeyPair()
            val nonce = Crypto.randomBytes(16)
            val ack = Protocol.encodeHello(
                identity,
                Crypto.publicBytes(ephemeral.public),
                nonce,
                displayName,
                myTcpPort,
                settings.udpPort,
                fcmToken
            )
            link.sendPlain(FrameType.HELLO_ACK, ack)
            val keys = SessionKdf.derive(
                ephemeral.private,
                Crypto.publicFromBytes(hello.ephPub),
                hello.nonce,
                nonce,
                isClient = false
            )
            val secure = SecureSession(keys.sendKey, keys.recvKey, keys.ivPrefix, keys.mediaSendKey, keys.mediaRecvKey, keys.mediaIvPrefix)
            val session = PeerSession(
                number = hello.number,
                displayName = hello.name,
                publicKey = hello.idPub,
                channel = link,
                secure = secure,
                remoteTcpPort = hello.tcpPort,
                remoteUdpPort = hello.udpPort,
                remoteFcmToken = hello.fcmToken,
                isClient = false,
                channelName = "входящая"
            )
            register(session)
            // читающий цикл уже запущен внутри register()
        } catch (e: Exception) {
            Logx.i("net", "входящее соединение: ${e.message}")
            link.close()
        }
    }

    // ---- выбор канала и установка сессии -------------------------------------

    fun ensureSession(contact: Contact, timeoutMs: Int = 5000): PeerSession? {
        sessions[contact.number]?.let { if (it.alive) return it }
        for (candidate in candidates(contact)) {
            val session = tryConnect(contact, candidate, timeoutMs)
            if (session != null) return session
        }
        return null
    }

    /** Кандидаты по возрастанию приоритета: LAN -> известные адреса из карточки/истории. */
    private fun candidates(contact: Contact): List<String> {
        val out = LinkedHashSet<String>()
        val beacon = discovered[contact.number]
        if (beacon != null && System.currentTimeMillis() - beacon.ts < 30000) {
            out.add("${beacon.host}:${beacon.tcpPort}")
        }
        for (endpoint in contact.endpoints) {
            if (endpoint.contains(":")) out.add(endpoint)
        }
        return out.toList()
    }

    private fun tryConnect(contact: Contact, endpoint: String, timeoutMs: Int): PeerSession? {
        val host = endpoint.substringBeforeLast(':')
        val port = endpoint.substringAfterLast(':').toIntOrNull() ?: return null
        if (host.isBlank()) return null
        var socket: Socket? = null
        return try {
            socket = Socket()
            socket.tcpNoDelay = true
            socket.connect(InetSocketAddress(host, port), CONNECT_TIMEOUT_MS)
            socket.soTimeout = timeoutMs
            val link = Link(socket)
            val ephemeral = Crypto.generateEcKeyPair()
            val nonce = Crypto.randomBytes(16)
            link.sendPlain(
                FrameType.HELLO,
                Protocol.encodeHello(
                    identity,
                    Crypto.publicBytes(ephemeral.public),
                    nonce,
                    displayName,
                    myTcpPort,
                    settings.udpPort,
                    fcmToken
                )
            )
            val ackFrame = link.readFrame()
            if (ackFrame.type != FrameType.HELLO_ACK) {
                link.close()
                return null
            }
            val ack = Protocol.parseHello(ackFrame.payload)
            if (!Protocol.verifyHello(ack)) {
                link.close()
                return null
            }
            if (ack.number != contact.number) {
                Logx.i("net", "на $endpoint отвечает ${ack.number}, ожидали ${contact.number}")
                link.close()
                return null
            }
            if (contact.publicKeyHex.isNotEmpty() && !contact.publicKeyHex.equals(Crypto.hex(ack.idPub), true)) {
                Logx.i("net", "ключ на $endpoint не совпадает с сохранённым — возможно, MITM")
                link.close()
                return null
            }
            val keys = SessionKdf.derive(
                ephemeral.private,
                Crypto.publicFromBytes(ack.ephPub),
                nonce,
                ack.nonce,
                isClient = true
            )
            val secure = SecureSession(keys.sendKey, keys.recvKey, keys.ivPrefix, keys.mediaSendKey, keys.mediaRecvKey, keys.mediaIvPrefix)
            val session = PeerSession(
                number = ack.number,
                displayName = ack.name,
                publicKey = ack.idPub,
                channel = link,
                secure = secure,
                remoteTcpPort = ack.tcpPort,
                remoteUdpPort = ack.udpPort,
                remoteFcmToken = ack.fcmToken,
                isClient = true,
                channelName = if (host == discovered[contact.number]?.host) "LAN" else "прямой"
            )
            register(session)
            Logx.i("net", "канал с ${contact.number} установлен по $endpoint")
            session
        } catch (e: Exception) {
            try {
                socket?.close()
            } catch (e2: Exception) {
                // игнорируем
            }
            Logx.i("net", "не удалось $endpoint: ${e.message}")
            null
        }
    }

    private fun register(session: PeerSession) {
        sessions.put(session.number, session)?.close()
        (session.channel as? Link)?.socket?.soTimeout = 0
        // запомним адрес и токен собеседника
        val contact = store.contact(session.number) ?: Contact(number = session.number)
        if (contact.publicKeyHex.isEmpty()) contact.publicKeyHex = Crypto.hex(session.publicKey)
        if (session.displayName.isNotBlank()) contact.name = session.displayName
        if (session.remoteFcmToken.isNotBlank()) contact.fcmToken = session.remoteFcmToken
        contact.lastSeen = System.currentTimeMillis()
        store.upsertContact(contact)
        store.rememberEndpoint(session.number, "${session.remoteHost}:${session.remoteTcpPort}")
        listener.onPeerStatus(session.number, true)
        spawn("sof-read-${session.number}") { readLoop(session) }
        flushRelayQueue(session)
    }

    private fun readLoop(session: PeerSession) {
        try {
            while (running && session.alive) {
                val frame = session.channel.readFrame()
                session.lastActivity = System.currentTimeMillis()
                handleFrame(session, frame)
            }
        } catch (e: Exception) {
            if (running && session.alive) Logx.i("net", "сессия ${session.number} закрыта: ${e.message}")
        } finally {
            session.close()
            sessions.remove(session.number, session)
            listener.onPeerStatus(session.number, false)
        }
    }

    // ---- обработка кадров ----------------------------------------------------

    private fun handleFrame(session: PeerSession, frame: Frame) {
        val plain = try {
            session.secure.open(frame)
        } catch (e: Exception) {
            Logx.i("net", "не расшифровался кадр ${FrameType.name(frame.type)}: ${e.message}")
            session.close()
            return
        }
        dispatchEncrypted(sessionCtx(session), frame.type, plain)
    }

    /** Единая обработка расшифрованных кадров: и по прямому каналу, и через free-сервер. */
    private fun dispatchEncrypted(ctx: PeerCtx, type: Int, plain: ByteArray) {
        when (type) {
            FrameType.PING -> ctx.out(FrameType.PONG, plain)
            FrameType.PONG -> {
                val sent = Protocol.parseJson(plain).aLong("t")
                if (sent > 0) sessions[ctx.number]?.rttMs = System.currentTimeMillis() - sent
            }
            FrameType.TEXT -> onIncomingText(ctx, plain)
            FrameType.DELIVERED -> {
                val id = Protocol.parseJson(plain).str("id")
                store.updateMessage(ctx.number, id) { it.status = "delivered" }
                listener.onMessageStatus(ctx.number, id, "delivered")
            }
            FrameType.TYPING -> Unit
            FrameType.FILE_OFFER -> onFileOffer(ctx, plain)
            FrameType.FILE_CHUNK -> onFileChunk(plain)
            FrameType.FILE_DONE -> onFileDone(ctx, plain)
            FrameType.FILE_RESULT -> Logx.i("net", "файл: ${Protocol.parseJson(plain).str("status")}")
            FrameType.CALL_INVITE -> onCallInvite(ctx, plain)
            FrameType.CALL_ACCEPT -> onCallAccept(ctx, plain)
            FrameType.CALL_REJECT, FrameType.CALL_HANGUP -> endCall("собеседник завершил звонок")
            FrameType.RELAY_MSG -> onRelayMsg(ctx, plain)
            FrameType.RELAY_RESULT -> Logx.i("net", "релей: ${Protocol.parseJson(plain).str("status")}")
            FrameType.RELAY_PRESENCE -> Unit
            FrameType.BYE -> sessions[ctx.number]?.close()
            else -> Logx.i("net", "неизвестный кадр ${FrameType.name(type)}")
        }
    }

    private fun sessionCtx(session: PeerSession): PeerCtx = PeerCtx(
        number = session.number,
        host = session.remoteHost,
        mediaSend = session.secure.mediaSendKey,
        mediaRecv = session.secure.mediaRecvKey,
        mediaIv = session.secure.mediaIvPrefix,
        out = { type, payload -> session.send(type, payload) },
        transport = session.channelName
    )

    private fun sessionCtxOrNull(contact: Contact): PeerCtx? {
        val session = ensureSession(contact) ?: return null
        return sessionCtx(session)
    }

    /**
     * Контекст «через бесплатный публичный сервер»: тот же mailbox-конверт (E2E),
     * но транспорт — MQTT-брокер. Брокер видит только хеш номера и шифротекст.
     */
    private fun cloudCtx(contact: Contact): PeerCtx? {
        val rz = rendezvous ?: return null
        if (contact.publicKeyHex.isEmpty()) return null
        val peerPublic = try {
            Crypto.unhex(contact.publicKeyHex)
        } catch (e: Exception) {
            return null
        }
        if (peerPublic.size != 65) return null
        val media = try {
            Mailbox.mediaKeys(identity, peerPublic, identity.number, contact.number)
        } catch (e: Exception) {
            return null
        }
        return PeerCtx(
            number = contact.number,
            host = offerHost(contact.number),
            mediaSend = media.sendKey,
            mediaRecv = media.recvKey,
            mediaIv = media.ivPrefix,
            out = { type, payload ->
                if (!rz.sendFrame(contact, type, payload)) throw IllegalStateException("free-сервер недоступен")
            },
            transport = "free-сервер"
        )
    }

    /** Внешний UDP-адрес собеседника из его оффера — нужен для медиа-канала звонка. */
    private fun offerHost(number: String): String {
        val candidates = peerOffers[number] ?: return ""
        return candidates.firstOrNull { it.kind == "udp" }?.host ?: ""
    }

    /** Первый доступный транспорт: прямой канал, иначе free-сервер. */
    private fun resolveOutbound(contact: Contact): Outbound? {
        val session = ensureSession(contact)
        if (session != null) {
            return object : Outbound {
                override val label = "прямой канал"
                override val direct = true
                override fun send(type: Int, payload: ByteArray) = session.send(type, payload)
            }
        }
        val cloud = cloudCtx(contact) ?: return null
        return object : Outbound {
            override val label = "free-сервер"
            override val direct = false
            override fun send(type: Int, payload: ByteArray) = cloud.out(type, payload)
        }
    }

    private fun onIncomingText(ctx: PeerCtx, plain: ByteArray) {
        val json = Protocol.parseJson(plain)
        val message = StoredMessage(
            id = json.str("id"),
            peer = ctx.number,
            ts = json.aLong("ts"),
            outgoing = false,
            kind = "text",
            body = json.str("body"),
            status = "received"
        )
        store.appendMessage(message)
        ctx.out(FrameType.DELIVERED, Protocol.delivered(message.id))
        listener.onMessage(ctx.number, message)
    }

    // ---- отправка ------------------------------------------------------------

    fun sendText(peer: String, body: String) {
        val contact = store.contact(peer) ?: return
        if (body.isBlank()) return
        val message = StoredMessage(
            id = randomId(),
            peer = peer,
            ts = System.currentTimeMillis(),
            outgoing = true,
            kind = "text",
            body = body,
            status = "pending"
        )
        store.appendMessage(message)
        listener.onMessage(peer, message)
        spawn("sof-send-${message.id}") { deliver(contact, message) }
    }

    private fun deliver(contact: Contact, message: StoredMessage) {
        val session = ensureSession(contact)
        if (session != null) {
            try {
                session.send(FrameType.TEXT, Protocol.text(message.id, message.ts, message.body))
                setStatus(contact.number, message.id, "sent")
                return
            } catch (e: Exception) {
                session.close()
            }
        }
        if (contact.publicKeyHex.isEmpty()) {
            Logx.i("net", "нельзя отправить ${contact.number}: нет публичного ключа (добавьте карточку)")
            setStatus(contact.number, message.id, "failed")
            return
        }
        // Бесплатные публичные брокеры: тот же E2E-конверт, но транспорт MQTT.
        val cloud = cloudCtx(contact)
        if (cloud != null) {
            try {
                cloud.out(FrameType.TEXT, Protocol.text(message.id, message.ts, message.body))
                setStatus(contact.number, message.id, "sent")
                Logx.i("net", "сообщение ${message.id} доставлено через free-сервер")
                return
            } catch (e: Exception) {
                Logx.i("net", "free-сервер не принял ${message.id}: ${e.message}")
            }
        }
        val envelope = sealMailbox(contact, Protocol.text(message.id, message.ts, message.body)) ?: run {
            setStatus(contact.number, message.id, "failed")
            return
        }
        val relayed = tryRelay(contact, message.id, envelope)
        val pushed = !relayed && tryPush(contact, envelope)
        if (relayed || pushed) {
            setStatus(contact.number, message.id, "sent")
        } else {
            setStatus(contact.number, message.id, "pending")
            val outbox = store.outbox()
            outbox.add(
                OutboxItem(
                    id = message.id,
                    peer = contact.number,
                    envelopeJson = Json.write(envelope),
                    createdAt = System.currentTimeMillis()
                )
            )
            store.saveOutbox(outbox)
        }
    }

    private fun setStatus(peer: String, id: String, status: String) {
        store.updateMessage(peer, id) { it.status = status }
        listener.onMessageStatus(peer, id, status)
    }

    private fun sealMailbox(contact: Contact, plaintext: ByteArray): Map<String, Any?>? = try {
        val keys = Mailbox.keys(identity, Crypto.unhex(contact.publicKeyHex), identity.number, contact.number)
        Mailbox.seal(keys, identity, plaintext)
    } catch (e: Exception) {
        Logx.i("net", "mailbox: ${e.message}")
        null
    }

    // ---- файлы ---------------------------------------------------------------

    fun sendFile(peer: String, file: File, name: String, mime: String) {
        val contact = store.contact(peer) ?: return
        val id = randomId()
        val size = file.length()
        val digest = try {
            sha256Of(file)
        } catch (e: Exception) {
            Logx.i("net", "не читается файл ${file.path}")
            return
        }
        val message = StoredMessage(
            id = id,
            peer = peer,
            ts = System.currentTimeMillis(),
            outgoing = true,
            kind = "file",
            body = name,
            status = "pending",
            fileName = name,
            fileSize = size,
            progress = 0
        )
        store.appendMessage(message)
        listener.onMessage(peer, message)
        spawn("sof-file-$id") {
            val out = resolveOutbound(contact)
            if (out == null) {
                setStatus(peer, id, "failed")
                return@spawn
            }
            try {
                out.send(FrameType.FILE_OFFER, Protocol.fileOffer(id, name, size, digest, mime))
                file.inputStream().use { input ->
                    val buffer = ByteArray(if (out.direct) FILE_CHUNK else CLOUD_CHUNK)
                    var offset = 0L
                    while (running) {
                        val read = input.read(buffer)
                        if (read <= 0) break
                        out.send(FrameType.FILE_CHUNK, Protocol.fileChunk(id, offset, buffer, read))
                        offset += read
                        store.updateMessage(peer, id) { it.progress = offset }
                        listener.onProgress(peer, id, offset, size)
                    }
                }
                out.send(FrameType.FILE_DONE, Protocol.fileDone(id, digest))
                store.updateMessage(peer, id) {
                    it.status = "sent"
                    it.progress = size
                }
                listener.onMessageStatus(peer, id, "sent")
            } catch (e: Exception) {
                Logx.i("net", "файл $id не отправлен: ${e.message}")
                setStatus(peer, id, "failed")
            }
        }
    }

    private fun onFileOffer(ctx: PeerCtx, plain: ByteArray) {
        val json = Protocol.parseJson(plain)
        val id = json.str("id")
        val name = json.str("name").ifBlank { "file.bin" }
        val size = json.aLong("size")
        val digest = json.str("sha256")
        val safeName = name.replace(Regex("[^A-Za-z0-9._-]"), "_")
        val target = File(store.filesDir, "${id}_$safeName")
        try {
            val out = java.io.BufferedOutputStream(target.outputStream(), 64 * 1024)
            incomingFiles[id] = IncomingFile(id, ctx.number, name, size, digest, target, out)
            ctx.out(FrameType.FILE_RESULT, Protocol.fileResult(id, "accept", 0))
            val message = StoredMessage(
                id = id,
                peer = ctx.number,
                ts = System.currentTimeMillis(),
                outgoing = false,
                kind = "file",
                body = name,
                status = "receiving",
                filePath = target.absolutePath,
                fileName = name,
                fileSize = size,
                progress = 0
            )
            store.appendMessage(message)
            listener.onMessage(ctx.number, message)
        } catch (e: Exception) {
            Logx.i("net", "не могу принять файл $name: ${e.message}")
            ctx.out(FrameType.FILE_RESULT, Protocol.fileResult(id, "reject", 0))
        }
    }

    private fun onFileChunk(plain: ByteArray) {
        val chunk = try {
            Protocol.parseFileChunk(plain)
        } catch (e: Exception) {
            return
        }
        val incoming = incomingFiles[chunk.id] ?: return
        try {
            incoming.out.write(chunk.data)
            incoming.received += chunk.data.size
            store.updateMessage(incoming.peer, incoming.id) { it.progress = incoming.received }
            listener.onProgress(incoming.peer, incoming.id, incoming.received, incoming.size)
        } catch (e: Exception) {
            Logx.i("net", "ошибка записи файла ${chunk.id}: ${e.message}")
        }
    }

    private fun onFileDone(ctx: PeerCtx, plain: ByteArray) {
        val json = Protocol.parseJson(plain)
        val id = json.str("id")
        val incoming = incomingFiles.remove(id) ?: return
        try {
            incoming.out.flush()
            incoming.out.close()
        } catch (e: Exception) {
            // игнорируем
        }
        val actual = try {
            sha256Of(incoming.file)
        } catch (e: Exception) {
            ""
        }
        val ok = actual.equals(incoming.sha256, true)
        store.updateMessage(incoming.peer, id) {
            it.status = if (ok) "received" else "corrupt"
            it.progress = incoming.received
        }
        listener.onMessageStatus(incoming.peer, id, if (ok) "received" else "corrupt")
        ctx.out(FrameType.FILE_RESULT, Protocol.fileResult(id, if (ok) "ok" else "hash-mismatch", incoming.received))
        Logx.i("net", "файл ${incoming.name} получен (${incoming.received} байт), sha256 ${if (ok) "совпал" else "НЕ совпал"}")
    }

    // ---- звонки --------------------------------------------------------------

    /**
     * Исходящий звонок по номеру. Карточка собеседника не обязательна: если ключа ещё нет,
     * отправляем через free-сервер «probe» (номер + наш ключ) и ждём зашифрованный «intro».
     * Так позвонить может каждый, кто знает номер, в обе стороны.
     */
    fun startCall(peer: String): String? {
        val number = Identity.normalizeNumber(peer) ?: store.contact(peer)?.number ?: return null
        if (number == identity.number) {
            Logx.i("call", "нельзя позвонить самому себе")
            return null
        }
        if (activeCall != null) {
            Logx.i("call", "уже есть активный звонок")
            return null
        }
        val contact = store.contact(number) ?: Contact(number = number).also { store.upsertContact(it) }
        val callId = randomId()
        val direct = contact.publicKeyHex.isNotEmpty() && placeCall(contact, callId)
        if (!direct) {
            // ключа нет (или нет канала и free-сервера): сначала «знакомство» по номеру
            activeCall = CallState(number, callId, true, 0, 0)
            listener.onCallState("outgoing")
            watchUnansweredCall(callId)
        }
        probePeer(number, callId)
        return callId
    }

    /** Открывает медиа-канал и отправляет приглашение. true — приглашение ушло. */
    private fun placeCall(contact: Contact, callId: String): Boolean {
        val ctx = sessionCtxOrNull(contact) ?: cloudCtx(contact) ?: return false
        val engine = AudioEngine()
        val localPort = try {
            engine.open(settings.udpPort, ctx.mediaSend, ctx.mediaRecv, ctx.mediaIv, mediaStunServers(ctx))
        } catch (e: Exception) {
            Logx.i("call", "аудио не открылось: ${e.message}")
            engine.close()
            return false
        }
        audio = engine
        val call = activeCall ?: CallState(contact.number, callId, true, localPort, 0)
        call.localPort = localPort
        call.remoteHost = ctx.host
        call.mediaSend = ctx.mediaSend
        call.mediaRecv = ctx.mediaRecv
        call.mediaIv = ctx.mediaIv
        call.signal = ctx.out
        activeCall = call
        val advertised = advertisedMedia(engine)
        if (!sendInvite(ctx, call, advertised)) {
            endCall("не удалось отправить приглашение")
            return false
        }
        listener.onCallState("outgoing")
        watchUnansweredCall(callId)
        Logx.i(
            "call",
            "звонок ${contact.number} через ${ctx.transport}: медиа UDP $localPort, " +
                "для собеседника ${advertised.first}:${advertised.second}"
        )
        return true
    }

    private fun sendInvite(ctx: PeerCtx, call: CallState, advertised: Triple<String, Int, String>): Boolean {
        val payload = Protocol.callInvite(call.callId, advertised.second, advertised.first, advertised.third)
        return try {
            ctx.out(FrameType.CALL_INVITE, payload)
            pushCall(call.peer, payload)
            true
        } catch (e: Exception) {
            Logx.i("call", "приглашение не ушло: ${e.message}")
            pushCall(call.peer, payload)
            false
        }
    }

    /** (host, port, запасной host) — что сообщить собеседнику, чтобы он слал медиа нам. */
    private fun advertisedMedia(engine: AudioEngine): Triple<String, Int, String> {
        val external = engine.externalEndpoint()
        val lan = localAddresses().firstOrNull()
        return if (external != null) {
            Triple(external.host, external.port, lan ?: "")
        } else {
            // без STUN собеседник возьмёт наш адрес из своего канала (LAN/прямой)
            Triple("", engine.localPort, lan ?: "")
        }
    }

    private fun mediaStunServers(ctx: PeerCtx): List<String> =
        if (ctx.transport == "LAN") emptyList() else settings.stunList()

    private fun mediaDestinations(call: CallState): List<Pair<String, Int>> {
        val list = mutableListOf<Pair<String, Int>>()
        if (call.remoteHost.isNotBlank() && call.remotePort > 0) list.add(call.remoteHost to call.remotePort)
        if (call.remoteHostAlt.isNotBlank() && call.remotePort > 0) list.add(call.remoteHostAlt to call.remotePort)
        val offer = offerHost(call.peer)
        if (offer.isNotBlank() && call.remotePort > 0) list.add(offer to call.remotePort)
        return list.distinct()
    }

    /** «Знакомство» по номеру через free-сервер. */
    private fun probePeer(number: String, callId: String) {
        val rz = rendezvous
        if (rz == null || !rz.isConnected) {
            Logx.i("call", "free-сервер недоступен — звонок возможен только при известном канале")
            if (activeCall?.callId == callId && activeCall?.remotePort == 0) {
                endCall("нет канала и нет free-сервера")
            }
            return
        }
        if (!rz.publishProbe(number, callId)) Logx.i("call", "probe для $number не опубликован")
    }

    /** Нас нашли по номеру: запоминаем ключ, отвечаем зашифрованным intro и звоним. */
    private fun onCallProbe(from: String, publicKeyHex: String, name: String, callId: String) {
        val peerPublic = try {
            Crypto.unhex(publicKeyHex)
        } catch (e: Exception) {
            return
        }
        if (peerPublic.size != 65) return
        if (Identity.numberFor(peerPublic) != from) {
            Logx.i("call", "probe: ключ не порождает номер $from — игнорирую")
            return
        }
        val contact = store.contact(from) ?: Contact(number = from)
        contact.publicKeyHex = publicKeyHex
        if (name.isNotBlank()) contact.name = name
        store.upsertContact(contact)
        // отвечаем зашифрованным intro — теперь вызывающий знает наш ключ
        rendezvous?.publishSealedTo(
            from,
            publicKeyHex,
            linkedMapOf(
                "t" to "intro",
                "n" to identity.number,
                "nm" to displayName,
                "ts" to System.currentTimeMillis()
            )
        )
        val current = activeCall
        if (current != null) {
            if (current.peer != from || current.callId != callId) {
                Logx.i("call", "занято: уже звонок с ${current.peer}")
                val ctx = cloudCtx(contact)
                try {
                    ctx?.out(FrameType.CALL_REJECT, Protocol.callReject(callId, "busy"))
                } catch (e: Exception) {
                    // игнорируем
                }
            }
            return
        }
        if (callId.isBlank()) return
        val ring = CallState(from, callId, false, 0, 0)
        val ctx = cloudCtx(contact)
        if (ctx != null) {
            ring.mediaSend = ctx.mediaSend
            ring.mediaRecv = ctx.mediaRecv
            ring.mediaIv = ctx.mediaIv
            ring.signal = ctx.out
            ring.remoteHost = ctx.host
        }
        ring.notified = true
        activeCall = ring
        listener.onIncomingCall(from, callId)
        listener.onCallState("incoming")
        Logx.i("call", "входящий звонок от $from (по номеру, через free-сервер)")
    }

    /** Вызывающий получил наш ключ — можно открывать медиа и слать приглашение. */
    private fun onPeerIntro(from: String, publicKeyHex: String, name: String) {
        val peerPublic = try {
            Crypto.unhex(publicKeyHex)
        } catch (e: Exception) {
            return
        }
        if (peerPublic.size != 65 || Identity.numberFor(peerPublic) != from) {
            Logx.i("call", "intro: ключ не порождает номер $from")
            return
        }
        val contact = store.contact(from) ?: Contact(number = from)
        contact.publicKeyHex = publicKeyHex
        if (name.isNotBlank()) contact.name = name
        store.upsertContact(contact)
        val call = activeCall ?: return
        if (call.peer != from || !call.outgoing) return
        if (call.remotePort != 0) return // приглашение уже отправлено
        Logx.i("call", "ключ $from получен — поднимаю медиа-канал")
        if (!placeCall(contact, call.callId)) endCall("не удалось установить канал")
    }

    fun acceptCall() {
        val call = activeCall ?: return
        val engine = AudioEngine()
        val localPort = try {
            engine.open(settings.udpPort, call.mediaSend, call.mediaRecv, call.mediaIv, settings.stunList())
        } catch (e: Exception) {
            Logx.i("call", "аудио не открылось: ${e.message}")
            engine.close()
            endCall("нет доступа к микрофону")
            return
        }
        val destinations = mediaDestinations(call)
        engine.connect(destinations)
        audio = engine
        call.localPort = localPort
        call.answeredAt = System.currentTimeMillis()
        val advertised = advertisedMedia(engine)
        try {
            call.signal(FrameType.CALL_ACCEPT, Protocol.callAccept(call.callId, advertised.second, advertised.first, advertised.third))
        } catch (e: Exception) {
            endCall("не удалось принять звонок")
            return
        }
        listener.onCallState("active")
        Logx.i("call", "разговор с ${call.peer}: медиа UDP $localPort -> $destinations")
    }

    fun rejectCall() {
        val call = activeCall ?: return
        try {
            call.signal(FrameType.CALL_REJECT, Protocol.callReject(call.callId, "declined"))
        } catch (e: Exception) {
            // игнорируем
        }
        endCall("отклонён")
    }

    fun hangup() {
        val call = activeCall ?: return
        try {
            call.signal(FrameType.CALL_HANGUP, Protocol.callHangup(call.callId))
        } catch (e: Exception) {
            // игнорируем
        }
        endCall("завершён")
    }

    private fun onCallInvite(ctx: PeerCtx, plain: ByteArray) {
        val json = Protocol.parseJson(plain)
        val callId = json.str("callId")
        val mediaPort = json.anInt("mediaPort")
        val mediaHost = json.str("mh")
        val altHost = json.str("mh2")
        val existing = activeCall
        if (existing != null && (existing.callId != callId || existing.peer != ctx.number)) {
            Logx.i("call", "занято: ${ctx.number} звонит, но идёт звонок с ${existing.peer}")
            try {
                ctx.out(FrameType.CALL_REJECT, Protocol.callReject(callId, "busy"))
            } catch (e: Exception) {
                // игнорируем
            }
            return
        }
        applyInvite(ctx.number, callId, mediaPort, mediaHost, altHost, ctx)
        val target = activeCall
        if (target != null && !target.notified) {
            target.notified = true
            listener.onIncomingCall(ctx.number, callId)
        }
        listener.onCallState("incoming")
        Logx.i("call", "входящий звонок от ${ctx.number}, медиа -> ${mediaHost.ifBlank { ctx.host }}:$mediaPort")
    }

    /** Заполняет CallState из приглашения и переключает медиа-ключи на этот канал. */
    private fun applyInvite(
        peer: String,
        callId: String,
        mediaPort: Int,
        mediaHost: String,
        altHost: String,
        ctx: PeerCtx?
    ) {
        val call = activeCall
        val target = if (call != null && call.callId == callId) call else CallState(peer, callId, false, 0, 0)
        target.remotePort = mediaPort
        target.remoteHost = if (mediaHost.isNotBlank()) mediaHost else (ctx?.host ?: "")
        target.remoteHostAlt = altHost
        if (ctx != null) {
            target.mediaSend = ctx.mediaSend
            target.mediaRecv = ctx.mediaRecv
            target.mediaIv = ctx.mediaIv
            target.signal = ctx.out
        }
        activeCall = target
        // если трубку уже взяли до прихода приглашения — перецеливаем медиа на новые адреса
        if (target.answeredAt > 0 && mediaPort > 0) {
            audio?.connect(mediaDestinations(target))
        }
    }

    /** Звонок пришёл пушем (приложение спало): кольцо без предварительного «знакомства». */
    private fun ringFromInvite(from: String, invite: Map<String, Any?>, publicKeyHex: String) {
        if (activeCall != null) {
            Logx.i("call", "занято, пуш-звонок от $from отклонён")
            return
        }
        val contact = store.contact(from) ?: Contact(number = from)
        if (publicKeyHex.isNotBlank()) contact.publicKeyHex = publicKeyHex
        store.upsertContact(contact)
        val ctx = cloudCtx(contact)
        applyInvite(
            from,
            invite.str("callId"),
            invite.anInt("mediaPort"),
            invite.str("mh"),
            invite.str("mh2"),
            ctx
        )
        activeCall?.notified = true
        listener.onIncomingCall(from, invite.str("callId"))
        listener.onCallState("incoming")
        Logx.i("call", "входящий звонок от $from (разбужены пушем)")
    }

    /** Побудка спящего собеседника: пуш несёт зашифрованное приглашение. */
    private fun pushCall(peer: String, invitePayload: ByteArray) {
        val sender = fcmSender ?: return
        val contact = store.contact(peer) ?: return
        if (contact.fcmToken.isBlank() || contact.publicKeyHex.isEmpty()) return
        val envelope = sealMailbox(contact, invitePayload) ?: return
        if (Json.write(envelope).length > PUSH_MAX_ENVELOPE) return
        val data = Protocol.knockData(identity.number, displayName, envelope, contact.endpoints)
        val ok = sender.sendKnock(contact.fcmToken, data)
        Logx.i("push", "побудка-звонок для $peer: ${if (ok) "отправлена" else "не удалась"}")
    }

    /** Если за 45 секунд никто не взял трубку — завершаем, чтобы «звонок» не висел вечно. */
    private fun watchUnansweredCall(callId: String) {
        spawn("sof-call-watch-$callId") {
            val deadline = System.currentTimeMillis() + 45000
            while (running && System.currentTimeMillis() < deadline) {
                Thread.sleep(500)
                val call = activeCall ?: return@spawn
                if (call.callId != callId) return@spawn
                if (call.answeredAt > 0) return@spawn
            }
            val call = activeCall ?: return@spawn
            if (call.callId == callId && call.answeredAt == 0L) endCall("нет ответа")
        }
    }

    private fun onCallAccept(ctx: PeerCtx, plain: ByteArray) {
        val call = activeCall ?: return
        val json = Protocol.parseJson(plain)
        val callId = json.str("callId")
        if (callId.isNotBlank() && callId != call.callId) return
        call.remotePort = json.anInt("mediaPort")
        val host = json.str("mh")
        if (host.isNotBlank()) call.remoteHost = host
        val alt = json.str("mh2")
        if (alt.isNotBlank()) call.remoteHostAlt = alt
        if (call.remoteHost.isBlank()) call.remoteHost = ctx.host
        call.answeredAt = System.currentTimeMillis()
        audio?.connect(mediaDestinations(call))
        listener.onCallState("active")
        Logx.i("call", "собеседник принял: медиа -> ${mediaDestinations(call)}")
    }

    private fun endCall(reason: String) {
        audio?.close()
        audio = null
        val call = activeCall
        activeCall = null
        listener.onCallState("ended:" + reason)
        Logx.i("call", "звонок завершён: $reason")
    }

    // ---- релей и push --------------------------------------------------------

    private fun tryRelay(contact: Contact, id: String, envelope: Map<String, Any?>): Boolean {
        if (!settings.relayEnabled) return false
        val relay = sessions.values.firstOrNull { it.alive && it.number != contact.number } ?: return false
        return try {
            relay.send(FrameType.RELAY_MSG, Protocol.relayMsg(contact.number, id, envelope, 86400))
            Logx.i("net", "конверт $id передан релею ${relay.number}")
            true
        } catch (e: Exception) {
            false
        }
    }

    private fun tryPush(contact: Contact, envelope: Map<String, Any?>): Boolean {
        val sender = fcmSender ?: return false
        if (contact.fcmToken.isBlank()) return false
        if (Json.write(envelope).length > PUSH_MAX_ENVELOPE) return false
        val data = Protocol.knockData(identity.number, displayName, envelope, contact.endpoints)
        val ok = sender.sendKnock(contact.fcmToken, data)
        Logx.i("push", "побудка для ${contact.number}: ${if (ok) "отправлена" else "не удалась"}")
        return ok
    }

    private fun onRelayMsg(ctx: PeerCtx, plain: ByteArray) {
        val json = Protocol.parseJson(plain)
        val to = json.str("to")
        val id = json.str("id")
        val blob = json.str("blob")
        if (to == identity.number) {
            val envelope = try {
                Json.parse(blob).asObj()
            } catch (e: Exception) {
                ctx.out(FrameType.RELAY_RESULT, Protocol.relayResult(id, "bad-envelope"))
                return
            }
            val ok = acceptMailbox(envelope, ctx.number)
            ctx.out(FrameType.RELAY_RESULT, Protocol.relayResult(id, if (ok) "delivered" else "rejected"))
            return
        }
        val target = sessions[to]
        if (target != null && target.alive) {
            try {
                target.send(FrameType.RELAY_MSG, plain)
                ctx.out(FrameType.RELAY_RESULT, Protocol.relayResult(id, "forwarded"))
                return
            } catch (e: Exception) {
                // падаем в очередь
            }
        }
        val queue = relayQueue.getOrPut(to) { ConcurrentLinkedQueue() }
        while (queue.size >= MAX_RELAY_QUEUE) queue.poll()
        queue.add(RelayItem(id, ctx.number, blob, System.currentTimeMillis()))
        ctx.out(FrameType.RELAY_RESULT, Protocol.relayResult(id, "queued"))
        Logx.i("relay", "конверт $id для $to в очереди релея (${queue.size})")
    }

    private fun flushRelayQueue(session: PeerSession) {
        val queue = relayQueue[session.number] ?: return
        var sent = 0
        while (true) {
            val item = queue.poll() ?: break
            if (System.currentTimeMillis() - item.createdAt > RELAY_TTL_MS) continue
            try {
                session.send(
                    FrameType.RELAY_MSG,
                    Protocol.jsonOf("to" to session.number, "id" to item.id, "blob" to item.envelopeJson, "ttl" to 0)
                )
                sent++
            } catch (e: Exception) {
                queue.add(item)
                break
            }
        }
        if (sent > 0) Logx.i("relay", "отдал ${sent} конвертов для ${session.number}")
    }

    /** Конверт mailbox (из push или релея): расшифровать, сохранить, уведомить. */
    private fun acceptMailbox(envelope: Map<String, Any?>, via: String): Boolean {
        val opened = Mailbox.open(identity, envelope) ?: run {
            Logx.i("net", "конверт от $via не расшифровался")
            return false
        }
        val fromNumber = opened.first
        val plain = opened.second
        val pubHex = envelope.str("pub")
        val contact = store.contact(fromNumber) ?: Contact(number = fromNumber)
        if (pubHex.isNotEmpty()) contact.publicKeyHex = pubHex
        contact.lastSeen = System.currentTimeMillis()
        store.upsertContact(contact)
        return try {
            val json = Protocol.parseJson(plain)
            val message = StoredMessage(
                id = json.str("id"),
                peer = fromNumber,
                ts = json.aLong("ts"),
                outgoing = false,
                kind = "text",
                body = json.str("body"),
                status = "received"
            )
            store.appendMessage(message)
            listener.onMessage(fromNumber, message)
            Logx.i("net", "mailbox-сообщение от $fromNumber получено")
            true
        } catch (e: Exception) {
            false
        }
    }

    /** Обработка push-побудки (FCM). */
    fun handleKnock(data: Map<String, String>) {
        val from = data["from"] ?: return
        val name = data["name"] ?: ""
        val endpoints = try {
            Json.parse(data["ep"] ?: "[]") as? List<*> ?: emptyList<Any?>()
        } catch (e: Exception) {
            emptyList<Any?>()
        }
        val contact = store.contact(from) ?: Contact(number = from)
        if (name.isNotBlank()) contact.name = name
        for (item in endpoints) {
            val endpoint = item as? String ?: continue
            if (!contact.endpoints.contains(endpoint)) contact.endpoints.add(endpoint)
        }
        store.upsertContact(contact)
        data["blob"]?.let { blob ->
            try {
                val envelope = Json.parse(blob).asObj()
                val opened = Mailbox.open(identity, envelope)
                val invite = opened?.let { Protocol.parseJson(it.second) }
                // Пуш может нести приглашение в звонок: тогда сразу звоним, а не «читаем сообщение».
                if (opened != null && invite != null && invite.str("callId").isNotBlank() &&
                    invite.anInt("mediaPort") > 0 && invite.str("body").isBlank()
                ) {
                    ringFromInvite(opened.first, invite, envelope.str("pub"))
                } else {
                    acceptMailbox(envelope, "push")
                }
            } catch (e: Exception) {
                Logx.i("push", "плохой blob: ${e.message}")
            }
        }
        // поднимаем обратный канал, чтобы отдать накопленное
        spawn("sof-knock-connect") {
            val fresh = store.contact(from)
            if (fresh != null) ensureSession(fresh)
        }
    }

    fun registerCard(card: ContactCard, verified: Boolean = false): Contact {
        val existing = store.contact(card.number)
        val contact = existing ?: Contact(number = card.number)
        contact.publicKeyHex = Crypto.hex(card.publicKey)
        contact.name = card.name.ifBlank { card.number }
        if (card.fcmToken.isNotBlank()) contact.fcmToken = card.fcmToken
        for (endpoint in card.endpoints) if (!contact.endpoints.contains(endpoint)) contact.endpoints.add(endpoint)
        contact.verified = verified || existing?.verified == true
        store.upsertContact(contact)
        return contact
    }

    // ---- фоновые задачи ------------------------------------------------------

    private fun pingLoop() {
        while (running) {
            Thread.sleep(20000)
            if (!running) break
            val now = System.currentTimeMillis()
            for (session in sessions.values) {
                if (!session.alive) continue
                try {
                    session.send(FrameType.PING, Protocol.ping(now))
                } catch (e: Exception) {
                    session.close()
                }
                if (now - session.lastActivity > 120000) {
                    Logx.i("net", "сессия ${session.number} молчит 2 минуты — закрываю")
                    session.close()
                }
            }
            // чистим устаревшие LAN-beacon'ы
            discovered.entries.removeIf { now - it.value.ts > 60000 }
            // предлагаем себя собеседникам без прямого канала (через free-серверы)
            if (now - lastOfferBroadcast > OFFER_INTERVAL_MS) {
                lastOfferBroadcast = now
                publishOffers()
            }
        }
    }

    private fun outboxLoop() {
        while (running) {
            Thread.sleep(15000)
            if (!running) break
            val items = store.outbox()
            if (items.isEmpty()) continue
            val now = System.currentTimeMillis()
            val remaining = mutableListOf<OutboxItem>()
            for (item in items) {
                if (item.nextAttemptAt > now) {
                    remaining.add(item)
                    continue
                }
                val contact = store.contact(item.peer)
                if (contact == null) continue
                val envelope = try {
                    Json.parse(item.envelopeJson).asObj()
                } catch (e: Exception) {
                    continue
                }
                val relayed = tryRelay(contact, item.id, envelope)
                val pushed = !relayed && tryPush(contact, envelope)
                if (relayed || pushed) {
                    setStatus(item.peer, item.id, "sent")
                } else {
                    item.attempts += 1
                    item.nextAttemptAt = now + minOf(300_000L, 15_000L * item.attempts)
                    if (item.attempts < 200) remaining.add(item)
                }
            }
            store.saveOutbox(remaining)
        }
    }

    // ---- LAN --------------------------------------------------------------

    private fun onBeacon(beacon: Discovery.Beacon) {
        discovered[beacon.number] = beacon
        val contact = store.contact(beacon.number) ?: return
        if (sessions[beacon.number]?.alive == true) return
        // Чтобы два устройства не дозванивались друг другу одновременно (и не рвали сессии),
        // инициатор строго определён: дозванивается тот, чей номер лексикографически больше.
        if (identity.number < beacon.number) return
        val now = System.currentTimeMillis()
        val last = lastConnectAttempt[beacon.number] ?: 0L
        if (now - last < 8000) return
        lastConnectAttempt[beacon.number] = now
        spawn("sof-lan-connect") { ensureSession(contact) }
    }

    // ---- бесплатные публичные серверы (рандеву) ------------------------------

    private fun startRendezvous() {
        val brokers = settings.brokerList()
        val rv = Rendezvous(
            identity = identity,
            displayName = { displayName },
            fcmToken = { fcmToken },
            tcpPort = { myTcpPort },
            udpPort = { settings.udpPort },
            brokers = brokers,
            stunServers = settings.stunList(),
            onOffer = { from, candidates -> onPeerOffer(from, candidates) },
            onProbe = { from, publicKeyHex, name, callId -> onCallProbe(from, publicKeyHex, name, callId) },
            onIntro = { from, publicKeyHex, name -> onPeerIntro(from, publicKeyHex, name) },
            onFrame = { from, type, payload -> onCloudFrame(from, type, payload) },
            onCallSignal = { from, signal -> onCloudCall(from, signal) },
            log = { line -> Logx.i("rz", line) }
        )
        rendezvous = rv
        rv.start()
        Logx.i("net", "рандеву через free-серверы: ${brokers.joinToString()}")
    }

    private fun publishOffers() {
        val rz = rendezvous ?: return
        if (!rz.isConnected) return
        var sent = 0
        for (contact in store.contacts()) {
            if (contact.publicKeyHex.isEmpty()) continue
            if (sessions[contact.number]?.alive == true) continue
            if (rz.publishOffer(contact)) sent++
        }
        if (sent > 0) Logx.i("rz", "оффер опубликован для $sent собеседников")
    }

    private fun onPeerOffer(from: String, candidates: List<Rendezvous.Candidate>) {
        if (candidates.isEmpty()) return
        peerOffers[from] = candidates
        for (candidate in candidates) {
            if (candidate.kind == "tcp") store.rememberEndpoint(from, "${candidate.host}:${candidate.port}")
        }
        val contact = store.contact(from) ?: return
        if (sessions[from]?.alive == true) return
        // как и в LAN, инициатор строго один — лексикографически больший номер
        if (identity.number < from) return
        val now = System.currentTimeMillis()
        if (now - (lastConnectAttempt[from] ?: 0L) < RZ_CONNECT_GAP_MS) return
        lastConnectAttempt[from] = now
        Logx.i("net", "рандеву: пробую прямой канал с $from (${candidates.size} адресов)")
        spawn("sof-rz-connect-$from") { ensureSession(contact) }
    }

    private fun onCloudFrame(from: String, frameType: Int, payload: ByteArray) {
        val contact = store.contact(from) ?: Contact(number = from)
        if (contact.publicKeyHex.isEmpty()) {
            Logx.i("net", "кадр от $from через free-сервер, но ключа нет — игнорирую")
            return
        }
        val ctx = cloudCtx(contact) ?: return
        dispatchEncrypted(ctx, frameType, payload)
    }

    private fun onCloudCall(from: String, signal: Map<String, Any?>) {
        val contact = store.contact(from) ?: return
        val ctx = cloudCtx(contact) ?: return
        when (signal.str("a")) {
            "invite" -> {
                val callId = signal.str("id")
                applyInvite(from, callId, signal.anInt("mp"), signal.str("mh"), signal.str("mh2"), ctx)
                activeCall?.notified = true
                listener.onIncomingCall(from, callId)
                listener.onCallState("incoming")
            }
            "accept" -> {
                val call = activeCall ?: return
                call.remotePort = signal.anInt("mp")
                if (signal.str("mh").isNotBlank()) call.remoteHost = signal.str("mh")
                call.answeredAt = System.currentTimeMillis()
                audio?.connect(mediaDestinations(call))
                listener.onCallState("active")
            }
            else -> endCall("собеседник завершил звонок")
        }
    }

    // ---- утилиты

    fun onlineCount(): Int = sessions.values.count { it.alive }

    fun statusSummary(): String {
        val count = onlineCount()
        val cloud = when {
            !settings.rendezvousEnabled -> "free-серверы выключены"
            rendezvous?.isConnected == true -> "free-сервер на связи"
            else -> "free-сервер недоступен"
        }
        return if (count == 0) "нет прямых каналов · $cloud" else "прямых каналов: $count · $cloud"
    }

    fun statusText(peer: String): String {
        val session = sessions[peer]
        if (session != null && session.alive) {
            val rtt = if (session.rttMs >= 0) ", RTT ${session.rttMs} мс" else ""
            return "на связи (${session.channelName}$rtt)"
        }
        val cached = peerOffers[peer]
        if (cached != null && cached.isNotEmpty()) return "адрес известен (${cached.first()}), канал поднимается"
        return "нет прямого канала"
    }

    fun connectedPeers(): List<String> = sessions.values.filter { it.alive }.map { it.number }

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
            Logx.i("net", "localAddresses: ${e.message}")
        }
        return result
    }

    private fun randomId(): String = Crypto.hex(Crypto.randomBytes(8))

    private fun sha256Of(file: File): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                digest.update(buffer, 0, read)
            }
        }
        return Crypto.hex(digest.digest())
    }
}
