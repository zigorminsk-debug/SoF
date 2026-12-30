package dev.sof.messenger.core

/**
 * Бесплатные публичные серверы, которые SoF использует для «создания пары» (рандеву)
 * и определения внешнего адреса. Своего сервера у приложения нет.
 *
 * * STUN — только узнаём свой внешний адрес:порт (RFC 5389, без регистрации).
 * * MQTT — публичные брокеры без авторизации: обмен офферами и зашифрованными кадрами.
 *   Топики — хеши номеров, содержимое — mailbox-конверт (E2E), брокер читать не может.
 */
object FreeServers {

    val STUN: List<String> = listOf(
        "stun.l.google.com:19302",
        "stun1.l.google.com:19302",
        "stun.cloudflare.com:3478",
        "stun.nextcloud.com:3478"
    )

    val BROKERS: List<String> = listOf(
        "broker.hivemq.com:1883",
        "test.mosquitto.org:1883",
        "broker.emqx.io:1883"
    )

    fun parseList(value: String, fallback: List<String>): List<String> {
        val items = value.split(',', '\n', ' ').map { it.trim() }.filter { it.isNotEmpty() }
        return if (items.isEmpty()) fallback else items
    }
}
