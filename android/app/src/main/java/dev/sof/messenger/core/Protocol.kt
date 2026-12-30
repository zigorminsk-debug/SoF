package dev.sof.messenger.core

/** Разобранный HELLO / HELLO_ACK. */
class HelloInfo(
    val number: String,
    val idPub: ByteArray,
    val ephPub: ByteArray,
    val nonce: ByteArray,
    val signature: ByteArray,
    val name: String,
    val tcpPort: Int,
    val udpPort: Int,
    val fcmToken: String,
    val ts: Long
)

/** Построение и разбор payload'ов SoF/1 (docs/PROTOCOL.md §2-§4). */
object Protocol {

    const val VERSION = 1

    fun jsonOf(vararg pairs: Pair<String, Any?>): ByteArray =
        Json.write(linkedMapOf(*pairs)).toByteArray(Charsets.UTF_8)

    fun parseJson(payload: ByteArray): Map<String, Any?> =
        Json.parse(String(payload, Charsets.UTF_8)).asObj()

    // ---- рукопожатие ---------------------------------------------------------

    fun encodeHello(
        identity: Identity,
        ephPub: ByteArray,
        nonce: ByteArray,
        name: String,
        tcpPort: Int,
        udpPort: Int,
        fcmToken: String
    ): ByteArray {
        val ephHex = Crypto.hex(ephPub)
        val nonceHex = Crypto.hex(nonce)
        val signature = identity.sign(Identity.helloSignatureData(identity.number, ephHex, nonceHex))
        return jsonOf(
            "v" to VERSION,
            "number" to identity.number,
            "idPub" to Crypto.hex(identity.publicBytes),
            "ephPub" to ephHex,
            "nonce" to nonceHex,
            "sig" to Crypto.hex(signature),
            "name" to name,
            "tcpPort" to tcpPort,
            "udpPort" to udpPort,
            "fcm" to fcmToken,
            "ts" to System.currentTimeMillis()
        )
    }

    fun parseHello(payload: ByteArray): HelloInfo {
        val json = parseJson(payload)
        val info = HelloInfo(
            number = json.str("number"),
            idPub = Crypto.unhex(json.str("idPub")),
            ephPub = Crypto.unhex(json.str("ephPub")),
            nonce = Crypto.unhex(json.str("nonce")),
            signature = Crypto.unhex(json.str("sig")),
            name = json.str("name"),
            tcpPort = json.anInt("tcpPort"),
            udpPort = json.anInt("udpPort"),
            fcmToken = json.str("fcm"),
            ts = json.aLong("ts")
        )
        require(info.idPub.size == 65) { "bad idPub" }
        require(info.ephPub.size == 65) { "bad ephPub" }
        require(info.nonce.size == 16) { "bad nonce" }
        return info
    }

    /** Проверяет подпись и соответствие номера публичному ключу. */
    fun verifyHello(info: HelloInfo): Boolean {
        if (Identity.numberFor(info.idPub) != info.number) return false
        val data = Identity.helloSignatureData(info.number, Crypto.hex(info.ephPub), Crypto.hex(info.nonce))
        return Crypto.verify(Crypto.publicFromBytes(info.idPub), data, info.signature)
    }

    // ---- сообщения -----------------------------------------------------------

    fun text(id: String, ts: Long, body: String): ByteArray =
        jsonOf("id" to id, "ts" to ts, "body" to body)

    fun delivered(id: String): ByteArray = jsonOf("id" to id)

    fun typing(on: Boolean): ByteArray = jsonOf("on" to on)

    fun ping(ts: Long): ByteArray = jsonOf("t" to ts)

    // ---- файлы ---------------------------------------------------------------

    fun fileOffer(id: String, name: String, size: Long, sha256: String, mime: String): ByteArray =
        jsonOf("id" to id, "name" to name, "size" to size, "sha256" to sha256, "mime" to mime)

    fun fileChunk(id: String, offset: Long, data: ByteArray, length: Int = data.size): ByteArray {
        val idBytes = id.toByteArray(Charsets.UTF_8)
        require(idBytes.size <= 255) { "file id too long" }
        val out = ByteArray(1 + idBytes.size + 8 + length)
        out[0] = idBytes.size.toByte()
        System.arraycopy(idBytes, 0, out, 1, idBytes.size)
        var o = 1 + idBytes.size
        out[o++] = (offset ushr 56).toByte()
        out[o++] = (offset ushr 48).toByte()
        out[o++] = (offset ushr 40).toByte()
        out[o++] = (offset ushr 32).toByte()
        out[o++] = (offset ushr 24).toByte()
        out[o++] = (offset ushr 16).toByte()
        out[o++] = (offset ushr 8).toByte()
        out[o++] = offset.toByte()
        System.arraycopy(data, 0, out, o, length)
        return out
    }

    class FileChunk(val id: String, val offset: Long, val data: ByteArray)

    fun parseFileChunk(payload: ByteArray): FileChunk {
        val idLen = payload[0].toInt() and 0xFF
        val id = String(payload, 1, idLen, Charsets.UTF_8)
        var offset = 0L
        for (i in 0 until 8) {
            offset = (offset shl 8) or (payload[1 + idLen + i].toLong() and 0xFF)
        }
        val dataStart = 1 + idLen + 8
        return FileChunk(id, offset, payload.copyOfRange(dataStart, payload.size))
    }

    fun fileResult(id: String, status: String, offset: Long): ByteArray =
        jsonOf("id" to id, "status" to status, "offset" to offset)

    fun fileDone(id: String, sha256: String): ByteArray = jsonOf("id" to id, "sha256" to sha256)

    // ---- звонки --------------------------------------------------------------

    /**
     * Приглашение в звонок. `mh` — адрес, по которому нам присылать медиа (внешний из STUN,
     * если он есть), `mh2` — запасной (локальный адрес в сети). Без этих полей звонок работал
     * только внутри LAN: за NAT внешний порт не совпадает с локальным.
     */
    fun callInvite(callId: String, mediaPort: Int, mediaHost: String = "", altHost: String = ""): ByteArray =
        jsonOf("callId" to callId, "mediaPort" to mediaPort, "mh" to mediaHost, "mh2" to altHost)

    fun callAccept(callId: String, mediaPort: Int, mediaHost: String = "", altHost: String = ""): ByteArray =
        jsonOf("callId" to callId, "mediaPort" to mediaPort, "mh" to mediaHost, "mh2" to altHost)

    fun callReject(callId: String, reason: String): ByteArray =
        jsonOf("callId" to callId, "reason" to reason)

    fun callHangup(callId: String): ByteArray = jsonOf("callId" to callId)

    // ---- релей ---------------------------------------------------------------

    fun relayMsg(to: String, id: String, envelope: Map<String, Any?>, ttlSeconds: Int): ByteArray =
        jsonOf("to" to to, "id" to id, "blob" to Json.write(envelope), "ttl" to ttlSeconds)

    fun relayResult(id: String, status: String): ByteArray = jsonOf("id" to id, "status" to status)

    fun relayPresence(number: String, fcmAvailable: Boolean): ByteArray =
        jsonOf("number" to number, "fcm" to fcmAvailable)

    // ---- mailbox-«стук» через push -------------------------------------------

    fun knockData(from: String, fromName: String, envelope: Map<String, Any?>?, endpoints: List<String>): Map<String, String> {
        val data = linkedMapOf(
            "sof" to "knock",
            "v" to VERSION.toString(),
            "from" to from,
            "name" to fromName,
            "ep" to Json.write(endpoints),
            "ts" to System.currentTimeMillis().toString()
        )
        if (envelope != null) data["blob"] = Json.write(envelope)
        return data
    }
}
