package dev.sof.messenger

import dev.sof.messenger.core.Crypto
import dev.sof.messenger.core.Identity
import dev.sof.messenger.core.Protocol
import dev.sof.messenger.core.anInt
import dev.sof.messenger.core.str
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Звонки в обе стороны: набор по номеру, «знакомство» через free-сервер и адреса медиа-канала.
 * Это те части, которые легко сломать незаметно: номер ↔ ключ, порт/хост в приглашении.
 */
class CallSignalingTest {

    @Test
    fun normalizeNumberAcceptsHumanInput() {
        assertEquals("SOF-F9PP-CA6Q-789Q-JSXB", Identity.normalizeNumber("SOF-F9PP-CA6Q-789Q-JSXB"))
        assertEquals("SOF-F9PP-CA6Q-789Q-JSXB", Identity.normalizeNumber("sof f9pp ca6q 789q jsxb"))
        assertEquals("SOF-F9PP-CA6Q-789Q-JSXB", Identity.normalizeNumber("F9PPCA6Q789QJSXB"))
        // «похожие» буквы, которые люди путают с цифрами
        assertEquals("SOF-0000-0000-0000-0000", Identity.normalizeNumber("SOF-OOOO-OOOO-OOOO-OOOO"))
        assertEquals("SOF-1111-1111-1111-1111", Identity.normalizeNumber("SOF-IIII-LLLL-IIII-LLLL"))
    }

    @Test
    fun normalizeNumberRejectsGarbage() {
        assertNull(Identity.normalizeNumber(""))
        assertNull(Identity.normalizeNumber("+375291234567"))
        assertNull(Identity.normalizeNumber("SOF-1234-5678-9012"))          // мало символов
        assertNull(Identity.normalizeNumber("SOF-1234-5678-9012-3456-78"))  // много символов
        assertNull(Identity.normalizeNumber("SOF-1234-5678-9012-345*"))     // «*» нет в Crockford-алфавите
    }

    @Test
    fun ownNumberSurvivesNormalization() {
        val identity = Identity.generate()
        // номер, который показывает приложение, должен проходить нормализацию без изменений
        assertEquals(identity.number, Identity.normalizeNumber(identity.number))
    }

    @Test
    fun probeKeyCheckIsDerivation() {
        // «Знакомство» без карточки: получатель верит только тому, что номер выводится из ключа.
        val caller = Identity.generate()
        val probe = linkedMapOf(
            "t" to "probe",
            "n" to caller.number,
            "pub" to Crypto.hex(caller.publicBytes),
            "callId" to "abc"
        )
        val publicBytes = Crypto.unhex(probe.str("pub"))
        assertEquals(caller.number, Identity.numberFor(publicBytes))
        // подмена ключа на чужой ломает проверку — такой probe отбрасывается
        val other = Identity.generate()
        assertTrue(Identity.numberFor(other.publicBytes) != probe.str("n"))
    }

    @Test
    fun callInviteCarriesMediaAddress() {
        val payload = Protocol.callInvite("call-1", 51234, "203.0.113.7", "192.168.1.5")
        val json = Protocol.parseJson(payload)
        assertEquals("call-1", json.str("callId"))
        assertEquals(51234, json.anInt("mediaPort"))
        assertEquals("203.0.113.7", json.str("mh"))
        assertEquals("192.168.1.5", json.str("mh2"))
    }

    @Test
    fun callInviteWithoutStunFallsBackToChannelAddress() {
        // без STUN хост пустой — собеседник возьмёт адрес из своего канала (LAN/прямой)
        val json = Protocol.parseJson(Protocol.callInvite("call-2", 47545))
        assertEquals("", json.str("mh"))
        assertEquals(0, json.anInt("mh2"))
        assertEquals(47545, json.anInt("mediaPort"))
    }

    @Test
    fun callAcceptCarriesAnswererMediaAddress() {
        val json = Protocol.parseJson(Protocol.callAccept("call-3", 40000, "198.51.100.9", "10.0.0.7"))
        assertEquals("call-3", json.str("callId"))
        assertEquals(40000, json.anInt("mediaPort"))
        assertEquals("198.51.100.9", json.str("mh"))
        assertEquals("10.0.0.7", json.str("mh2"))
    }

    @Test
    fun callSignalsStayWireCompatible() {
        // старый участник без mh/mh2 должен понимать приглашение: callId + mediaPort на месте
        val json = Protocol.parseJson(Protocol.callInvite("x", 1234, "", ""))
        assertEquals("x", json.str("callId"))
        assertEquals(1234, json.anInt("mediaPort"))
        assertNotNull(json["mh"])
        // отказ и завершение не изменились
        assertEquals("busy", Protocol.parseJson(Protocol.callReject("x", "busy")).str("reason"))
        assertEquals("x", Protocol.parseJson(Protocol.callHangup("x")).str("callId"))
        assertArrayEquals(
            Protocol.callHangup("x"),
            Protocol.callHangup("x")
        )
    }
}
