package dev.sof.messenger.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import dev.sof.messenger.BuildConfig
import dev.sof.messenger.R
import dev.sof.messenger.core.ContactCard
import dev.sof.messenger.core.Crypto
import dev.sof.messenger.core.FcmSender
import dev.sof.messenger.core.Identity
import dev.sof.messenger.core.Json
import dev.sof.messenger.core.Logx
import dev.sof.messenger.core.asObj
import dev.sof.messenger.core.str
import dev.sof.messenger.data.AppSettings
import dev.sof.messenger.data.Contact
import dev.sof.messenger.data.Store
import dev.sof.messenger.data.StoredMessage
import dev.sof.messenger.net.SessionManager
import dev.sof.messenger.service.SoFService
import dev.sof.messenger.ui.CallActivity
import dev.sof.messenger.ui.ChatActivity
import dev.sof.messenger.ui.MainActivity
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Глобальное состояние приложения: хранилище, идентичность, менеджер сессий,
 * подписчики UI и уведомления. Тонкий слой над `core` + `net`.
 */
object SofRuntime : SessionManager.Listener {

    interface Observer {
        fun onMessage(peer: String, message: StoredMessage) {}
        fun onStatus(peer: String, id: String, status: String) {}
        fun onProgress(peer: String, id: String, done: Long, total: Long) {}
        fun onIncomingCall(peer: String, callId: String) {}
        fun onCallState(state: String) {}
        fun onPeerStatus(number: String, online: Boolean) {}
        fun onLog(line: String) {}
    }

    private const val CHANNEL_SERVICE = "sof_service"
    private const val CHANNEL_MESSAGES = "sof_messages"
    private const val CHANNEL_CALLS = "sof_calls"

    private val observers = CopyOnWriteArrayList<Observer>()
    private val main = Handler(Looper.getMainLooper())

    @Volatile
    private var attached = false

    lateinit var store: Store
        private set

    lateinit var identity: Identity
        private set

    lateinit var sessionManager: SessionManager
        private set

    var appContext: Context? = null
        private set

    @Volatile
    var fcmToken: String = ""
        private set

    private var multicastLock: WifiManager.MulticastLock? = null

    val buildLabel: String
        get() = "v${BuildConfig.VERSION_NAME} (build ${BuildConfig.BUILD_NUMBER}, протокол SoF/${BuildConfig.PROTOCOL_VERSION})"

    fun attach(context: Context) {
        if (attached) return
        attached = true
        appContext = context.applicationContext
        store = Store(context.applicationContext)
        identity = store.loadOrCreateIdentity()
        Logx.sink = { line -> store.log(line) }
        createChannels(context.applicationContext)
        val settings = store.settings()
        sessionManager = SessionManager(store, identity, this)
        sessionManager.displayName = settings.displayName.ifBlank { "SoF" }
        sessionManager.fcmSender = buildFcmSender(settings)
        initFirebase(context.applicationContext, settings)
        acquireMulticastLock(context.applicationContext)
        Logx.i("sof", "идентичность ${identity.number} готова")
    }

    /** Запуск сети и foreground-сервиса (вызывается из Activity). */
    fun ensureStarted(context: Context) {
        attach(context)
        sessionManager.start()
        try {
            ContextCompat.startForegroundService(context, Intent(context, SoFService::class.java))
        } catch (e: Exception) {
            Logx.i("sof", "сервис не запустился: ${e.message}")
        }
    }

    fun addObserver(observer: Observer) {
        if (!observers.contains(observer)) observers.add(observer)
    }

    fun removeObserver(observer: Observer) {
        observers.remove(observer)
    }

    private fun post(block: () -> Unit) {
        main.post(block)
    }

    // ---- SessionManager.Listener --------------------------------------------

    override fun onMessage(peer: String, message: StoredMessage) {
        post {
            for (o in observers) o.onMessage(peer, message)
            notifyMessage(peer, message)
        }
    }

    override fun onMessageStatus(peer: String, id: String, status: String) {
        post { for (o in observers) o.onStatus(peer, id, status) }
    }

    override fun onProgress(peer: String, id: String, done: Long, total: Long) {
        post { for (o in observers) o.onProgress(peer, id, done, total) }
    }

    override fun onIncomingCall(peer: String, callId: String) {
        post {
            for (o in observers) o.onIncomingCall(peer, callId)
            notifyIncomingCall(peer, callId)
        }
    }

    override fun onCallState(callId: String) {
        post { for (o in observers) o.onCallState(callId) }
    }

    override fun onPeerStatus(number: String, online: Boolean) {
        post { for (o in observers) o.onPeerStatus(number, online) }
    }

    override fun onLog(line: String) {
        post { for (o in observers) o.onLog(line) }
    }

    // ---- контакты и карточки -------------------------------------------------

    fun myCard(): String =
        ContactCard.of(identity, sessionManager.displayName, fcmToken, emptyList()).encode()

    fun contacts(): List<Contact> = store.contacts().sortedBy { it.name.lowercase() }

    /**
     * Позвонить по номеру. Карточка не нужна: ключ собеседника узнаётся через free-сервер
     * («probe» → зашифрованный «intro»), потому что номер — это хеш ключа.
     * Возвращает callId или null, если номер некорректный/уже идёт звонок.
     */
    fun callNumber(numberText: String): String? {
        val number = Identity.normalizeNumber(numberText)
        if (number == null) {
            Logx.i("call", "некорректный номер: $numberText")
            return null
        }
        return sessionManager.startCall(number)
    }

    /** Нормализованный номер для UI (или null, если ввод не похож на номер SoF). */
    fun normalizeNumber(numberText: String): String? = Identity.normalizeNumber(numberText)

    fun safetyCode(contact: Contact): String? {
        if (contact.publicKeyHex.isBlank()) return null
        return try {
            Identity.safetyCode(identity.publicBytes, Crypto.unhex(contact.publicKeyHex))
        } catch (e: Exception) {
            null
        }
    }

    fun addContactFromText(text: String): Contact? {
        val card = ContactCard.decode(text) ?: return null
        if (card.number == identity.number) return null
        return sessionManager.registerCard(card)
    }

    fun settings(): AppSettings = store.settings()

    fun saveSettings(settings: AppSettings) {
        store.saveSettings(settings)
        sessionManager.displayName = settings.displayName.ifBlank { "SoF" }
        sessionManager.fcmSender = buildFcmSender(settings)
        sessionManager.reload(settings)
        appContext?.let { initFirebase(it, settings) }
    }

    private fun buildFcmSender(settings: AppSettings): FcmSender? {
        if (settings.serviceAccountJson.isBlank()) return null
        val sender = FcmSender(settings.serviceAccountJson)
        return if (sender.isConfigured()) sender else null
    }

    // ---- Google Push ---------------------------------------------------------

    fun initFirebase(context: Context, settings: AppSettings) {
        if (settings.firebaseClientJson.isBlank()) return
        try {
            val json = Json.parse(settings.firebaseClientJson).asObj()
            val appId = json.str("applicationId")
            val apiKey = json.str("apiKey")
            val projectId = json.str("projectId")
            val senderId = json.str("gcmSenderId")
            if (appId.isBlank() || apiKey.isBlank() || projectId.isBlank()) {
                Logx.i("push", "не хватает полей firebase-клиента (applicationId/apiKey/projectId)")
                return
            }
            val options = com.google.firebase.FirebaseOptions.Builder()
                .setApplicationId(appId)
                .setApiKey(apiKey)
                .setProjectId(projectId)
                .setGcmSenderId(senderId)
                .build()
            if (com.google.firebase.FirebaseApp.getApps(context).isEmpty()) {
                com.google.firebase.FirebaseApp.initializeApp(context, options)
                Logx.i("push", "FirebaseApp инициализирован ($projectId)")
            }
            com.google.firebase.messaging.FirebaseMessaging.getInstance().token
                .addOnCompleteListener { task ->
                    if (task.isSuccessful) {
                        onNewFcmToken(task.result ?: "")
                    } else {
                        Logx.i("push", "токен не получен: ${task.exception?.message}")
                    }
                }
        } catch (e: Exception) {
            Logx.i("push", "firebase init: ${e.message}")
        }
    }

    fun onNewFcmToken(token: String) {
        fcmToken = token
        sessionManager.fcmToken = token
        Logx.i("push", "FCM token: ${token.take(24)}…")
    }

    fun onKnock(context: Context, data: Map<String, String>) {
        attach(context)
        ensureStarted(context)
        Logx.i("push", "побудка от ${data["from"]}")
        sessionManager.handleKnock(data)
    }

    // ---- уведомления ---------------------------------------------------------

    fun createChannels(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_SERVICE, "Служба SoF", NotificationManager.IMPORTANCE_MIN)
        )
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_MESSAGES, "Сообщения", NotificationManager.IMPORTANCE_DEFAULT)
        )
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_CALLS, "Звонки", NotificationManager.IMPORTANCE_HIGH)
        )
    }

    fun serviceNotification(context: Context): Notification {
        val content = PendingIntent.getActivity(
            context, 0, Intent(context, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(context, CHANNEL_SERVICE)
            .setContentTitle("SoF работает")
            .setContentText("${identity.number} · ${sessionManager.statusSummary()}")
            .setSmallIcon(R.drawable.ic_launcher)
            .setOngoing(true)
            .setContentIntent(content)
            .build()
    }

    private fun notifyMessage(peer: String, message: StoredMessage) {
        if (message.outgoing) return
        val context = appContext ?: return
        val intent = Intent(context, ChatActivity::class.java).apply {
            putExtra(ChatActivity.EXTRA_PEER, peer)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val pending = PendingIntent.getActivity(
            context, peer.hashCode(), intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val title = store.contact(peer)?.name?.ifBlank { peer } ?: peer
        val text = if (message.kind == "file") "файл: ${message.fileName}" else message.body
        val notification = NotificationCompat.Builder(context, CHANNEL_MESSAGES)
            .setContentTitle(title)
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_launcher)
            .setAutoCancel(true)
            .setContentIntent(pending)
            .build()
        manager()?.notify(peer.hashCode(), notification)
    }

    private fun notifyIncomingCall(peer: String, callId: String) {
        val context = appContext ?: return
        val intent = Intent(context, CallActivity::class.java).apply {
            putExtra(CallActivity.EXTRA_CALL_ID, callId)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val pending = PendingIntent.getActivity(
            context, callId.hashCode(), intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val name = store.contact(peer)?.name?.ifBlank { peer } ?: peer
        val notification = NotificationCompat.Builder(context, CHANNEL_CALLS)
            .setContentTitle("Входящий звонок SoF")
            .setContentText(name)
            .setSmallIcon(R.drawable.ic_launcher)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setOngoing(true)
            .setContentIntent(pending)
            .build()
        manager()?.notify(1001, notification)
    }

    private fun manager(): NotificationManager? =
        appContext?.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager

    // ---- прочее --------------------------------------------------------------

    private fun acquireMulticastLock(context: Context) {
        try {
            val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            multicastLock = wifi.createMulticastLock("sof-multicast").apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (e: Exception) {
            Logx.i("lan", "multicast lock: ${e.message}")
        }
    }

    fun identityExport(): String = identity.export()

    fun importIdentity(text: String): Boolean = try {
        val fresh = Identity.import(text)
        store.replaceIdentity(fresh)
        sessionManager.stop()
        identity = fresh
        sessionManager = SessionManager(store, identity, this)
        sessionManager.start()
        true
    } catch (e: Exception) {
        Logx.i("sof", "импорт идентичности: ${e.message}")
        false
    }
}
