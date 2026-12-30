package dev.sof.messenger.data

/** Контакт: то, что нужно для связи — номер, публичный ключ, push-токен, известные адреса. */
data class Contact(
    val number: String,
    var publicKeyHex: String = "",
    var name: String = "",
    var fcmToken: String = "",
    var endpoints: MutableList<String> = mutableListOf(),
    var addedAt: Long = System.currentTimeMillis(),
    var lastSeen: Long = 0L,
    var verified: Boolean = false
)

/** Сообщение истории (текст или файл). */
data class StoredMessage(
    val id: String,
    val peer: String,
    val ts: Long,
    val outgoing: Boolean,
    val kind: String,
    val body: String,
    var status: String,
    val filePath: String? = null,
    val fileName: String? = null,
    val fileSize: Long = 0L,
    var progress: Long = -1L
)

/** Недоставленный mailbox-конверт (store-and-forward в outbox). */
data class OutboxItem(
    val id: String,
    val peer: String,
    val envelopeJson: String,
    val createdAt: Long,
    var attempts: Int = 0,
    var nextAttemptAt: Long = 0L
)

data class AppSettings(
    val displayName: String = "",
    val tcpPort: Int = 47544,
    val udpPort: Int = 47545,
    val discoveryEnabled: Boolean = true,
    val relayEnabled: Boolean = true,
    val autoAcceptFiles: Boolean = true,
    val firebaseClientJson: String = "",
    val serviceAccountJson: String = "",
    val rendezvousEnabled: Boolean = true,
    val brokers: String = "",
    val stunServers: String = ""
) {
    /** Публичные MQTT-брокеры: свои значения или бесплатные по умолчанию. */
    fun brokerList(): List<String> =
        dev.sof.messenger.core.FreeServers.parseList(brokers, dev.sof.messenger.core.FreeServers.BROKERS)

    /** STUN-серверы для определения внешнего адреса. */
    fun stunList(): List<String> =
        dev.sof.messenger.core.FreeServers.parseList(stunServers, dev.sof.messenger.core.FreeServers.STUN)
}
