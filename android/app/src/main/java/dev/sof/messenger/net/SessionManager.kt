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
        var remoteHost: String = ""
    )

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
            settings.relayEnabled != this.settings.relayEnabled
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
            val secure = SecureSession(keys.sendKey, keys.recvKey, keys.ivPrefix, keys.mediaKey)
            val session = PeerSession(
                number = hello.number,
                displayName = hello.name,
                publicKey = hello.idPub,
                link = link,
                secure = secure,
                remoteTcpPort = hello.tcpPort,
                remoteUdpPort = hello.udpPort,
                remoteFcmToken = hello.fcmToken,
                isClient = false,
                channel = "входящая"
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
            val secure = SecureSession(keys.sendKey, keys.recvKey, keys.ivPrefix, keys.mediaKey)
            val session = PeerSession(
                number = ack.number,
                displayName = ack.name,
                publicKey = ack.idPub,
                link = link,
                secure = secure,
                remoteTcpPort = ack.tcpPort,
                remoteUdpPort = ack.udpPort,
                remoteFcmToken = ack.fcmToken,
                isClient = true,
                channel = if (host == discovered[contact.number]?.host) "LAN" else "прямой"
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
        session.link.socket.soTimeout = 0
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
                val frame = session.link.readFrame()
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
        when (frame.type) {
            FrameType.PING -> session.send(FrameType.PONG, plain)
            FrameType.PONG -> {
                val sent = Protocol.parseJson(plain).aLong("t")
                if (sent > 0) session.rttMs = System.currentTimeMillis() - sent
            }
            FrameType.TEXT -> onIncomingText(session, plain)
            FrameType.DELIVERED -> {
                val id = Protocol.parseJson(plain).str("id")
                store.updateMessage(session.number, id) { it.status = "delivered" }
                listener.onMessageStatus(session.number, id, "delivered")
            }
            FrameType.TYPING -> Unit
            FrameType.FILE_OFFER -> onFileOffer(session, plain)
            FrameType.FILE_CHUNK -> onFileChunk(session, plain)
            FrameType.FILE_DONE -> onFileDone(session, plain)
            FrameType.FILE_RESULT -> Logx.i("net", "файл: ${Protocol.parseJson(plain).str("status")}")
            FrameType.CALL_INVITE -> onCallInvite(session, plain)
            FrameType.CALL_ACCEPT -> onCallAccept(session, plain)
            FrameType.CALL_REJECT, FrameType.CALL_HANGUP -> {
                endCall("собеседник завершил звонок")
            }
            FrameType.RELAY_MSG -> onRelayMsg(session, plain)
            FrameType.RELAY_RESULT -> Logx.i("net", "релей: ${Protocol.parseJson(plain).str("status")}")
            FrameType.RELAY_PRESENCE -> Unit
            FrameType.BYE -> session.close()
            else -> Logx.i("net", "неизвестный кадр ${FrameType.name(frame.type)}")
        }
    }

    private fun onIncomingText(session: PeerSession, plain: ByteArray) {
        val json = Protocol.parseJson(plain)
        val message = StoredMessage(
            id = json.str("id"),
            peer = session.number,
            ts = json.aLong("ts"),
            outgoing = false,
            kind = "text",
            body = json.str("body"),
            status = "received"
        )
        store.appendMessage(message)
        session.send(FrameType.DELIVERED, Protocol.delivered(message.id))
        listener.onMessage(session.number, message)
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
            val session = ensureSession(contact)
            if (session == null) {
                setStatus(peer, id, "failed")
                return@spawn
            }
            try {
                session.send(FrameType.FILE_OFFER, Protocol.fileOffer(id, name, size, digest, mime))
                file.inputStream().use { input ->
                    val buffer = ByteArray(FILE_CHUNK)
                    var offset = 0L
                    while (running) {
                        val read = input.read(buffer)
                        if (read <= 0) break
                        session.send(FrameType.FILE_CHUNK, Protocol.fileChunk(id, offset, buffer, read))
                        offset += read
                        store.updateMessage(peer, id) { it.progress = offset }
                        listener.onProgress(peer, id, offset, size)
                    }
                }
                session.send(FrameType.FILE_DONE, Protocol.fileDone(id, digest))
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

    private fun onFileOffer(session: PeerSession, plain: ByteArray) {
        val json = Protocol.parseJson(plain)
        val id = json.str("id")
        val name = json.str("name").ifBlank { "file.bin" }
        val size = json.aLong("size")
        val digest = json.str("sha256")
        val safeName = name.replace(Regex("[^A-Za-z0-9._-]"), "_")
        val target = File(store.filesDir, "${id}_$safeName")
        try {
            val out = java.io.BufferedOutputStream(target.outputStream(), 64 * 1024)
            incomingFiles[id] = IncomingFile(id, session.number, name, size, digest, target, out)
            session.send(FrameType.FILE_RESULT, Protocol.fileResult(id, "accept", 0))
            val message = StoredMessage(
                id = id,
                peer = session.number,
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
            listener.onMessage(session.number, message)
        } catch (e: Exception) {
            Logx.i("net", "не могу принять файл $name: ${e.message}")
            session.send(FrameType.FILE_RESULT, Protocol.fileResult(id, "reject", 0))
        }
    }

    private fun onFileChunk(session: PeerSession, plain: ByteArray) {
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

    private fun onFileDone(session: PeerSession, plain: ByteArray) {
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
        session.send(FrameType.FILE_RESULT, Protocol.fileResult(id, if (ok) "ok" else "hash-mismatch", incoming.received))
        Logx.i("net", "файл ${incoming.name} получен (${incoming.received} байт), sha256 ${if (ok) "совпал" else "НЕ совпал"}")
    }

    // ---- звонки --------------------------------------------------------------

    fun startCall(peer: String): String? {
        val contact = store.contact(peer) ?: return null
        if (activeCall != null) return null
        val session = ensureSession(contact)
        if (session == null) {
            listener.onCallState("failed")
            Logx.i("call", "нет прямого канала с $peer — звонок невозможен")
            return null
        }
        val engine = AudioEngine()
        val localPort = try {
            engine.open(0, session.secure.mediaKey, session.secure.ivPrefix)
        } catch (e: Exception) {
            Logx.i("call", "аудио не открылось: ${e.message}")
            engine.close()
            return null
        }
        audio = engine
        val callId = randomId()
        val call = CallState(peer, callId, true, localPort, 0)
        activeCall = call
        try {
            session.send(FrameType.CALL_INVITE, Protocol.callInvite(callId, localPort))
        } catch (e: Exception) {
            endCall("не удалось отправить приглашение")
            return null
        }
        listener.onCallState("outgoing")
        return callId
    }

    fun acceptCall() {
        val call = activeCall ?: return
        val session = sessions[call.peer] ?: return
        val engine = AudioEngine()
        val localPort = engine.open(0, session.secure.mediaKey, session.secure.ivPrefix)
        engine.connect(session.remoteHost, call.remotePort)
        audio = engine
        try {
            session.send(FrameType.CALL_ACCEPT, Protocol.callAccept(call.callId, localPort))
        } catch (e: Exception) {
            endCall("не удалось принять звонок")
            return
        }
        call.localPort = localPort
        listener.onCallState("active")
    }

    fun rejectCall() {
        val call = activeCall ?: return
        sessions[call.peer]?.let {
            try {
                it.send(FrameType.CALL_REJECT, Protocol.callReject(call.callId, "declined"))
            } catch (e: Exception) {
                // игнорируем
            }
        }
        endCall("отклонён")
    }

    fun hangup() {
        val call = activeCall ?: return
        sessions[call.peer]?.let {
            try {
                it.send(FrameType.CALL_HANGUP, Protocol.callHangup(call.callId))
            } catch (e: Exception) {
                // игнорируем
            }
        }
        endCall("завершён")
    }

    private fun onCallInvite(session: PeerSession, plain: ByteArray) {
        val json = Protocol.parseJson(plain)
        val callId = json.str("callId")
        val mediaPort = json.anInt("mediaPort")
        activeCall = CallState(session.number, callId, false, 0, mediaPort, session.remoteHost)
        listener.onIncomingCall(session.number, callId)
    }

    private fun onCallAccept(session: PeerSession, plain: ByteArray) {
        val call = activeCall ?: return
        val json = Protocol.parseJson(plain)
        call.remotePort = json.anInt("mediaPort")
        audio?.connect(session.remoteHost, call.remotePort)
        listener.onCallState("active")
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

    private fun onRelayMsg(session: PeerSession, plain: ByteArray) {
        val json = Protocol.parseJson(plain)
        val to = json.str("to")
        val id = json.str("id")
        val blob = json.str("blob")
        if (to == identity.number) {
            val envelope = try {
                Json.parse(blob).asObj()
            } catch (e: Exception) {
                session.send(FrameType.RELAY_RESULT, Protocol.relayResult(id, "bad-envelope"))
                return
            }
            val ok = acceptMailbox(envelope, session.number)
            session.send(FrameType.RELAY_RESULT, Protocol.relayResult(id, if (ok) "delivered" else "rejected"))
            return
        }
        val target = sessions[to]
        if (target != null && target.alive) {
            try {
                target.send(FrameType.RELAY_MSG, plain)
                session.send(FrameType.RELAY_RESULT, Protocol.relayResult(id, "forwarded"))
                return
            } catch (e: Exception) {
                // падаем в очередь
            }
        }
        val queue = relayQueue.getOrPut(to) { ConcurrentLinkedQueue() }
        while (queue.size >= MAX_RELAY_QUEUE) queue.poll()
        queue.add(RelayItem(id, session.number, blob, System.currentTimeMillis()))
        session.send(FrameType.RELAY_RESULT, Protocol.relayResult(id, "queued"))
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
                acceptMailbox(envelope, "push")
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

    // ---- утилиты ------------------------------------------------------------

    fun onlineCount(): Int = sessions.values.count { it.alive }

    fun statusSummary(): String {
        val count = onlineCount()
        return if (count == 0) "нет активных каналов" else "активных каналов: $count"
    }

    fun statusText(peer: String): String {
        val session = sessions[peer]
        return when {
            session != null && session.alive -> {
                val rtt = if (session.rttMs >= 0) ", RTT ${session.rttMs} мс" else ""
                "на связи (${session.channel}$rtt)"
            }
            else -> "нет прямого канала"
        }
    }

    fun connectedPeers(): List<String> = sessions.values.filter { it.alive }.map { it.number }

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
