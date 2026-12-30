package dev.sof.messenger.data

import android.content.Context
import dev.sof.messenger.core.Identity
import dev.sof.messenger.core.Json
import dev.sof.messenger.core.Logx
import dev.sof.messenger.core.aBool
import dev.sof.messenger.core.aLong
import dev.sof.messenger.core.anInt
import dev.sof.messenger.core.asObj
import dev.sof.messenger.core.optStr
import dev.sof.messenger.core.str
import dev.sof.messenger.core.strList
import java.io.File

/**
 * Хранилище состояния SoF: файлы в приватном каталоге приложения.
 * Форматы намеренно простые (JSON/JSONL), чтобы состояние можно было читать и переносить вручную.
 */
class Store(context: Context) {

    private val root: File = File(context.filesDir, "sof").apply { mkdirs() }
    val filesDir: File = File(root, "files").apply { mkdirs() }
    private val messagesDir: File = File(root, "messages").apply { mkdirs() }

    private val identityFile = File(root, "identity.json")
    private val contactsFile = File(root, "contacts.json")
    private val settingsFile = File(root, "settings.json")
    private val outboxFile = File(root, "outbox.jsonl")
    private val logFile = File(root, "log.txt")

    // ---- идентичность --------------------------------------------------------

    fun loadOrCreateIdentity(): Identity {
        if (identityFile.exists()) {
            try {
                val json = Json.parse(identityFile.readText()).asObj()
                return Identity.fromKeys(
                    java.util.Base64.getDecoder().decode(json.str("priv")),
                    dev.sof.messenger.core.Crypto.unhex(json.str("pub"))
                )
            } catch (e: Exception) {
                Logx.i("store", "identity повреждена: ${e.message}")
            }
        }
        val identity = Identity.generate()
        saveIdentity(identity)
        return identity
    }

    fun saveIdentity(identity: Identity) {
        val json = Json.write(
            mapOf(
                "v" to 1,
                "number" to identity.number,
                "priv" to java.util.Base64.getEncoder().encodeToString(identity.privateKey.encoded),
                "pub" to dev.sof.messenger.core.Crypto.hex(identity.publicBytes)
            )
        )
        identityFile.writeText(json)
    }

    fun replaceIdentity(identity: Identity) {
        saveIdentity(identity)
        messagesDir.listFiles()?.forEach { it.delete() }
        outboxFile.delete()
        contactsFile.delete()
    }

    // ---- настройки -----------------------------------------------------------

    fun settings(): AppSettings {
        if (!settingsFile.exists()) return AppSettings()
        return try {
            val json = Json.parse(settingsFile.readText()).asObj()
            AppSettings(
                displayName = json.str("displayName"),
                tcpPort = json.anInt("tcpPort", 47544),
                udpPort = json.anInt("udpPort", 47545),
                discoveryEnabled = json.aBool("discoveryEnabled", true),
                relayEnabled = json.aBool("relayEnabled", true),
                autoAcceptFiles = json.aBool("autoAcceptFiles", true),
                firebaseClientJson = json.str("firebaseClientJson"),
                serviceAccountJson = json.str("serviceAccountJson"),
                rendezvousEnabled = json.aBool("rendezvousEnabled", true),
                brokers = json.str("brokers"),
                stunServers = json.str("stunServers")
            )
        } catch (e: Exception) {
            AppSettings()
        }
    }

    fun saveSettings(settings: AppSettings) {
        val json = Json.write(
            mapOf(
                "displayName" to settings.displayName,
                "tcpPort" to settings.tcpPort,
                "udpPort" to settings.udpPort,
                "discoveryEnabled" to settings.discoveryEnabled,
                "relayEnabled" to settings.relayEnabled,
                "autoAcceptFiles" to settings.autoAcceptFiles,
                "firebaseClientJson" to settings.firebaseClientJson,
                "serviceAccountJson" to settings.serviceAccountJson,
                "rendezvousEnabled" to settings.rendezvousEnabled,
                "brokers" to settings.brokers,
                "stunServers" to settings.stunServers
            )
        )
        settingsFile.writeText(json)
    }

    // ---- контакты ------------------------------------------------------------

    fun contacts(): List<Contact> {
        if (!contactsFile.exists()) return emptyList()
        return try {
            val arr = Json.parse(contactsFile.readText()) as? List<*> ?: return emptyList()
            arr.mapNotNull { item ->
                val json = item.asObj()
                val number = json.str("number")
                if (number.isEmpty()) null else Contact(
                    number = number,
                    publicKeyHex = json.str("publicKeyHex"),
                    name = json.str("name"),
                    fcmToken = json.str("fcmToken"),
                    endpoints = json.strList("endpoints").toMutableList(),
                    addedAt = json.aLong("addedAt"),
                    lastSeen = json.aLong("lastSeen"),
                    verified = json.aBool("verified")
                )
            }
        } catch (e: Exception) {
            emptyList()
        }
    }

    fun saveContacts(contacts: List<Contact>) {
        val arr = contacts.map { c ->
            mapOf(
                "number" to c.number,
                "publicKeyHex" to c.publicKeyHex,
                "name" to c.name,
                "fcmToken" to c.fcmToken,
                "endpoints" to c.endpoints,
                "addedAt" to c.addedAt,
                "lastSeen" to c.lastSeen,
                "verified" to c.verified
            )
        }
        contactsFile.writeText(Json.write(arr))
    }

    fun contact(number: String): Contact? = contacts().firstOrNull { it.number == number }

    fun upsertContact(contact: Contact) {
        val list = contacts().toMutableList()
        val index = list.indexOfFirst { it.number == contact.number }
        if (index >= 0) list[index] = contact else list.add(contact)
        saveContacts(list)
    }

    fun rememberEndpoint(number: String, endpoint: String) {
        if (endpoint.isBlank()) return
        val contact = contact(number) ?: return
        if (!contact.endpoints.contains(endpoint)) {
            contact.endpoints.add(endpoint)
            if (contact.endpoints.size > 6) contact.endpoints = contact.endpoints.takeLast(6).toMutableList()
            upsertContact(contact)
        }
        contact.lastSeen = System.currentTimeMillis()
        upsertContact(contact)
    }

    // ---- сообщения -----------------------------------------------------------

    private fun messagesFile(peer: String): File =
        File(messagesDir, "m_" + peer.replace(Regex("[^A-Za-z0-9]"), "_") + ".jsonl")

    fun appendMessage(message: StoredMessage) {
        val line = Json.write(
            linkedMapOf(
                "id" to message.id,
                "peer" to message.peer,
                "ts" to message.ts,
                "outgoing" to message.outgoing,
                "kind" to message.kind,
                "body" to message.body,
                "status" to message.status,
                "filePath" to message.filePath,
                "fileName" to message.fileName,
                "fileSize" to message.fileSize
            )
        )
        messagesFile(message.peer).appendText(line + "\n")
    }

    fun messages(peer: String, limit: Int = 500): List<StoredMessage> {
        val file = messagesFile(peer)
        if (!file.exists()) return emptyList()
        val out = mutableListOf<StoredMessage>()
        try {
            file.forEachLine { line ->
                if (line.isBlank()) return@forEachLine
                val json = Json.parse(line).asObj()
                out.add(
                    StoredMessage(
                        id = json.str("id"),
                        peer = json.str("peer"),
                        ts = json.aLong("ts"),
                        outgoing = json.aBool("outgoing"),
                        kind = json.str("kind", "text"),
                        body = json.str("body"),
                        status = json.str("status"),
                        filePath = json.optStr("filePath"),
                        fileName = json.optStr("fileName"),
                        fileSize = json.aLong("fileSize")
                    )
                )
            }
        } catch (e: Exception) {
            Logx.i("store", "messages($peer): ${e.message}")
        }
        return out.takeLast(limit)
    }

    /** Обновляет статус сообщения в файле истории (перезапись строки). */
    fun updateMessage(peer: String, id: String, update: (StoredMessage) -> Unit) {
        val all = messages(peer, Int.MAX_VALUE).toMutableList()
        val index = all.indexOfFirst { it.id == id }
        if (index < 0) return
        update(all[index])
        rewriteMessages(peer, all)
    }

    private fun rewriteMessages(peer: String, messages: List<StoredMessage>) {
        val text = StringBuilder()
        for (m in messages) {
            text.append(
                Json.write(
                    linkedMapOf(
                        "id" to m.id,
                        "peer" to m.peer,
                        "ts" to m.ts,
                        "outgoing" to m.outgoing,
                        "kind" to m.kind,
                        "body" to m.body,
                        "status" to m.status,
                        "filePath" to m.filePath,
                        "fileName" to m.fileName,
                        "fileSize" to m.fileSize
                    )
                )
            ).append("\n")
        }
        messagesFile(peer).writeText(text.toString())
    }

    fun lastMessage(peer: String): StoredMessage? = messages(peer, 1).lastOrNull()

    // ---- outbox --------------------------------------------------------------

    fun outbox(): MutableList<OutboxItem> {
        if (!outboxFile.exists()) return mutableListOf()
        val out = mutableListOf<OutboxItem>()
        try {
            outboxFile.forEachLine { line ->
                if (line.isBlank()) return@forEachLine
                val json = Json.parse(line).asObj()
                out.add(
                    OutboxItem(
                        id = json.str("id"),
                        peer = json.str("peer"),
                        envelopeJson = json.str("envelope"),
                        createdAt = json.aLong("createdAt"),
                        attempts = json.anInt("attempts"),
                        nextAttemptAt = json.aLong("nextAttemptAt")
                    )
                )
            }
        } catch (e: Exception) {
            Logx.i("store", "outbox: ${e.message}")
        }
        return out
    }

    fun saveOutbox(items: List<OutboxItem>) {
        val text = StringBuilder()
        for (i in items) {
            text.append(
                Json.write(
                    linkedMapOf(
                        "id" to i.id,
                        "peer" to i.peer,
                        "envelope" to i.envelopeJson,
                        "createdAt" to i.createdAt,
                        "attempts" to i.attempts,
                        "nextAttemptAt" to i.nextAttemptAt
                    )
                )
            ).append("\n")
        }
        outboxFile.writeText(text.toString())
    }

    // ---- диагностика ---------------------------------------------------------

    fun log(line: String) {
        try {
            if (logFile.exists() && logFile.length() > 256 * 1024) {
                logFile.writeText("")
            }
            logFile.appendText(line + "\n")
        } catch (e: Exception) {
            // лог не должен ломать приложение
        }
    }
}
