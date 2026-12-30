package dev.sof.messenger.core

/**
 * Карточка контакта — единственный способ передать другому абоненту свой номер, ключ,
 * push-токен и известные точки входа. Содержит только публичные данные.
 */
data class ContactCard(
    val number: String,
    val publicKey: ByteArray,
    val name: String,
    val fcmToken: String,
    val endpoints: List<String>
) {

    fun encode(): String {
        val json = Json.write(
            mapOf(
                "v" to 1,
                "number" to number,
                "idPub" to Crypto.hex(publicKey),
                "name" to name,
                "fcm" to fcmToken,
                "ep" to endpoints
            )
        )
        return "SOF1:" + Crypto.b64Url(json.toByteArray(Charsets.UTF_8))
    }

    companion object {
        fun of(identity: Identity, name: String, fcmToken: String, endpoints: List<String>): ContactCard =
            ContactCard(identity.number, identity.publicBytes, name, fcmToken, endpoints)

        /** Разбирает карточку и проверяет, что номер действительно выведен из ключа. */
        fun decode(text: String): ContactCard? {
            val trimmed = text.trim().replace("\n", "").replace(" ", "")
            if (!trimmed.startsWith("SOF1:")) return null
            return try {
                val raw = Crypto.unb64Url(trimmed.removePrefix("SOF1:"))
                val json = Json.parse(String(raw, Charsets.UTF_8)).asObj()
                val pub = Crypto.unhex(json.str("idPub"))
                if (pub.size != 65) return null
                val derived = Identity.numberFor(pub)
                val declared = json.str("number")
                if (declared.isNotEmpty() && declared != derived) return null
                ContactCard(
                    number = derived,
                    publicKey = pub,
                    name = json.str("name").ifEmpty { derived },
                    fcmToken = json.str("fcm"),
                    endpoints = json.strList("ep").filter { it.isNotBlank() }
                )
            } catch (e: Exception) {
                null
            }
        }
    }
}
