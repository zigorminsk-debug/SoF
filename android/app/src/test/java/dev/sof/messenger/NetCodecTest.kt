package dev.sof.messenger

import dev.sof.messenger.core.Crypto
import dev.sof.messenger.core.MqttCodec
import dev.sof.messenger.core.Stun
import dev.sof.messenger.net.Rendezvous
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

/**
 * Кодек бесплатных серверов: STUN (RFC 5389) и MQTT 3.1.1.
 * Без этого «пара» двух устройств за NAT не поднимается, поэтому проверяем разбор байтов.
 */
class NetCodecTest {

    private fun hex(text: String): ByteArray = Crypto.unhex(text)

    @Test
    fun stunBindingRequestHasMagicCookie() {
        val tx = ByteArray(12) { it.toByte() }
        val packet = Stun.buildBindingRequest(tx)
        assertEquals(20, packet.size)
        assertEquals(0x00, packet[0].toInt() and 0xFF)
        assertEquals(0x01, packet[1].toInt() and 0xFF)
        assertEquals(0x21, packet[4].toInt() and 0xFF)
        assertEquals(0x12, packet[5].toInt() and 0xFF)
        assertEquals(0xA4, packet[6].toInt() and 0xFF)
        assertEquals(0x42, packet[7].toInt() and 0xFF)
        assertArrayEquals(tx, packet.copyOfRange(8, 20))
    }

    @Test
    fun stunXorMappedAddressIsParsed() {
        // Binding Success, атрибут 0x0020 (XOR-MAPPED-ADDRESS) для 203.0.113.7:51234
        val packet = hex("0101000c2112a442010101010101010101010101002000080001e930ea12d545")
        val endpoint = Stun.parseBindingResponse(packet, localPort = 41000)
        assertEquals("203.0.113.7", endpoint?.host)
        assertEquals(51234, endpoint?.port)
        assertEquals(41000, endpoint?.localPort)
    }

    @Test
    fun stunMappedAddressFallback() {
        val packet = hex("0101000c2112a442020202020202020202020202000100080001c822cb007107")
        val endpoint = Stun.parseBindingResponse(packet)
        assertEquals("203.0.113.7", endpoint?.host)
        assertEquals(51234, endpoint?.port)
    }

    @Test
    fun stunRejectsGarbage() {
        assertNull(Stun.parseBindingResponse(ByteArray(4)))
        assertNull(Stun.parseBindingResponse(hex("0100000c2112a442" + "00".repeat(12))))
    }

    @Test
    fun mqttRemainingLengthRoundTrip() {
        for (value in intArrayOf(0, 1, 127, 128, 16383, 16384, 2097151)) {
            val encoded = MqttCodec.encodeRemainingLength(value)
            val decoded = MqttCodec.readRemainingLength(ByteArrayInputStream(encoded))
            assertEquals("length $value", value, decoded)
        }
        assertEquals(2, MqttCodec.encodeRemainingLength(128).size)
    }

    @Test
    fun mqttConnectAndPublishFraming() {
        val connect = MqttCodec.encodeConnect("sof-test", 60)
        val connectPacket = MqttCodec.readPacket(ByteArrayInputStream(connect))
        assertEquals(MqttCodec.CONNECT, connectPacket.type)
        // variable header: 0x00 0x04 "MQTT" 4 (level) 0x02 (clean session) keepalive
        assertEquals("MQTT", String(connectPacket.body, 2, 4, Charsets.US_ASCII))
        assertEquals(4, connectPacket.body[6].toInt() and 0xFF)
        assertTrue(String(connectPacket.body, Charsets.US_ASCII).contains("sof-test"))

        val topic = "sof/v1/r/abcdef0123456789abcdef01"
        val payload = ByteArray(500) { (it % 97).toByte() }
        val publish = MqttCodec.encodePublish(topic, payload, qos = 1, packetId = 7)
        val stream = ByteArrayInputStream(publish)
        val packet = MqttCodec.readPacket(stream)
        assertEquals(MqttCodec.PUBLISH, packet.type)
        val (parsedTopic, packetId, parsedPayload) = MqttCodec.parsePublish(packet)
        assertEquals(topic, parsedTopic)
        assertEquals(7, packetId)
        assertArrayEquals(payload, parsedPayload)
    }

    @Test
    fun mqttSubscribeAndPing() {
        val subscribe = MqttCodec.encodeSubscribe(3, "sof/v1/r/test")
        assertEquals(MqttCodec.SUBSCRIBE, (subscribe[0].toInt() and 0xFF) shr 4)
        assertEquals(0x02, subscribe[0].toInt() and 0x0F) // QoS 1 в заголовке SUBSCRIBE
        val packet = MqttCodec.readPacket(ByteArrayInputStream(subscribe))
        assertEquals(MqttCodec.SUBSCRIBE, packet.type)
        assertEquals(2, MqttCodec.encodePingreq().size)
    }

    @Test
    fun rendezvousTopicHidesNumber() {
        val number = "SOF-ABCD-EFGH-JKMN-PQRS"
        val topic = Rendezvous.topicFor(number)
        assertTrue(topic.startsWith("sof/v1/r/"))
        val digest = Crypto.hex(Crypto.sha256(number.toByteArray(Charsets.UTF_8)))
        assertEquals("sof/v1/r/" + digest.substring(0, 24), topic)
        assertFalse(topic.contains("ABCD"))
        assertEquals(topic, Rendezvous.topicFor(number))
    }

    @Test
    fun mailboxEnvelopeJsonIsStable() {
        // конверт публикуется в MQTT как есть — проверяем, что он сериализуется в валидный JSON
        val identity = dev.sof.messenger.core.Identity.generate()
        val peer = dev.sof.messenger.core.Identity.generate()
        val keys = dev.sof.messenger.core.Mailbox.keys(identity, peer.publicBytes, identity.number, peer.number)
        val envelope = dev.sof.messenger.core.Mailbox.seal(
            keys, identity, dev.sof.messenger.core.Protocol.text("id", 1L, "привет")
        )
        val out = ByteArrayOutputStream()
        val text = dev.sof.messenger.core.Json.write(envelope)
        out.write(text.toByteArray(Charsets.UTF_8))
        assertEquals(text, String(out.toByteArray(), Charsets.UTF_8))
        assertTrue(text.contains("\"ct\""))
        assertTrue(text.contains("\"from\""))
    }
}
