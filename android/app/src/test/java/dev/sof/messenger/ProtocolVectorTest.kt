package dev.sof.messenger

import dev.sof.messenger.core.Adpcm
import dev.sof.messenger.core.ContactCard
import dev.sof.messenger.core.Crypto
import dev.sof.messenger.core.FrameCodec
import dev.sof.messenger.core.FrameType
import dev.sof.messenger.core.Identity
import dev.sof.messenger.core.Json
import dev.sof.messenger.core.Mailbox
import dev.sof.messenger.core.Protocol
import dev.sof.messenger.core.SecureSession
import dev.sof.messenger.core.SessionKdf
import dev.sof.messenger.core.asObj
import dev.sof.messenger.core.str
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File

/**
 * Проверка протокола SoF/1 на golden-векторах shared/vectors.json.
 * Точно такие же проверки выполняет C#-набор (windows/SoF.Core.Tests) — это и есть гарантия
 * совместимости Android <-> Windows на уровне провода.
 */
class ProtocolVectorTest {

    private fun vectors(): Map<String, Any?> {
        val candidates = listOf(
            File("../../shared/vectors.json"),
            File("../shared/vectors.json"),
            File("shared/vectors.json")
        )
        val file = candidates.firstOrNull { it.exists() }
            ?: error("shared/vectors.json не найден, cwd=${File(".").absolutePath}")
        return Json.parse(file.readText()).asObj()
    }

    @Test
    fun numberIsDerivedFromPublicKey() {
        val v = vectors()["number"].asObj()
        assertEquals(v.str("expected"), Identity.numberFor(Crypto.unhex(v.str("pubkeyHex"))))
        assertEquals(v.str("secondExpected"), Identity.numberFor(Crypto.unhex(v.str("secondPubkeyHex"))))
        assertTrue(vectors()["number"].asObj().str("expected").startsWith("SOF-"))
    }

    @Test
    fun crockfordBase32Vectors() {
        val v = vectors()["crockford"].asObj()
        assertEquals(v.str("expected"), Crypto.crockford(Crypto.unhex(v.str("inputHex")), 16))
        assertEquals(v.str("allZero10Expected"), Crypto.crockford(ByteArray(10), 16))
        assertEquals(v.str("allFF10Expected"), Crypto.crockford(ByteArray(10) { 0xFF.toByte() }, 16))
    }

    @Test
    fun hkdfRfc5869() {
        val v = vectors()["hkdf"].asObj()
        val okm = Crypto.hkdf(
            Crypto.unhex(v.str("ikmHex")),
            Crypto.unhex(v.str("saltHex")),
            Crypto.unhex(v.str("infoHex")),
            (v["length"] as Number).toInt()
        )
        assertEquals(v.str("okmHex"), Crypto.hex(okm))
    }

    @Test
    fun safetyCodeVector() {
        val v = vectors()["safetyCode"].asObj()
        val code = Identity.safetyCode(
            Crypto.unhex(v.str("aPubkeyHex")),
            Crypto.unhex(v.str("bPubkeyHex"))
        )
        assertEquals(v.str("expected"), code)
    }

    @Test
    fun sessionKdfMaterial() {
        val v = vectors()["sessionKdf"].asObj()
        val ikm = Crypto.sha256(Crypto.unhex(v.str("sharedSecretHex")))
        val salt = Crypto.sha256(
            Crypto.unhex(v.str("nonceClientHex")),
            Crypto.unhex(v.str("nonceServerHex"))
        )
        val material = Crypto.hkdf(ikm, salt, "SoF/v1/session".toByteArray(Charsets.UTF_8), 72)
        assertEquals(v.str("materialHex"), Crypto.hex(material))
    }

    @Test
    fun adpcmGoldenVector() {
        val v = vectors()["adpcm"].asObj()
        val pcmBytes = Crypto.unhex(v.str("pcmHex"))
        val pcm = ShortArray(pcmBytes.size / 2)
        for (i in pcm.indices) {
            val lo = pcmBytes[i * 2].toInt() and 0xFF
            val hi = pcmBytes[i * 2 + 1].toInt()
            pcm[i] = (((hi shl 8) or lo).toShort())
        }
        val encoded = Adpcm.encode(pcm, pcm.size, Adpcm.newState())
        assertEquals(v.str("encodedHex"), Crypto.hex(encoded))

        val decoded = ShortArray(pcm.size)
        val produced = Adpcm.decode(encoded, decoded, Adpcm.newState())
        assertEquals(pcm.size, produced)
        // ADPCM — кодек с потерями: проверяем, что сигнал «узнаваем» (нет постоянного нуля)
        assertTrue(decoded.any { it.toInt() != 0 })
    }

    @Test
    fun frameCodecRoundTrip() {
        val payload = byteArrayOf(1, 2, 3, 4, 5)
        val bytes = FrameCodec.encode(FrameType.TEXT, payload, FrameCodec.FLAG_ENCRYPTED)
        val frame = FrameCodec.read(ByteArrayInputStream(bytes))
        assertEquals(FrameType.TEXT, frame.type)
        assertTrue(frame.encrypted)
        assertArrayEquals(payload, frame.payload)
    }

    @Test
    fun secureSessionBothDirections() {
        val alice = Crypto.generateEcKeyPair()
        val bob = Crypto.generateEcKeyPair()
        val nonceA = Crypto.randomBytes(16)
        val nonceB = Crypto.randomBytes(16)
        val aKeys = SessionKdf.derive(alice.private, bob.public, nonceA, nonceB, isClient = true)
        val bKeys = SessionKdf.derive(bob.private, alice.public, nonceA, nonceB, isClient = false)
        val client = SecureSession(
            aKeys.sendKey, aKeys.recvKey, aKeys.ivPrefix,
            aKeys.mediaSendKey, aKeys.mediaRecvKey, aKeys.mediaIvPrefix
        )
        val server = SecureSession(
            bKeys.sendKey, bKeys.recvKey, bKeys.ivPrefix,
            bKeys.mediaSendKey, bKeys.mediaRecvKey, bKeys.mediaIvPrefix
        )

        val hello = "привет, SoF".toByteArray(Charsets.UTF_8)
        val frame = FrameCodec.read(ByteArrayInputStream(client.seal(FrameType.TEXT, hello)))
        assertArrayEquals(hello, server.open(frame))

        val back = byteArrayOf(9, 8, 7)
        val frame2 = FrameCodec.read(ByteArrayInputStream(server.seal(FrameType.PONG, back)))
        assertArrayEquals(back, client.open(frame2))

        // подмена байта должна ломать аутентификацию
        val tampered = FrameCodec.read(ByteArrayInputStream(client.seal(FrameType.TEXT, hello)))
        tampered.payload[0] = (tampered.payload[0].toInt() xor 0x01).toByte()
        try {
            server.open(tampered)
            fail("повреждённый кадр не должен расшифровываться")
        } catch (e: Exception) {
            // ожидаемо
        }
    }

    @Test
    fun sessionMediaKeysAreDirectional() {
        val alice = Crypto.generateEcKeyPair()
        val bob = Crypto.generateEcKeyPair()
        val nonceA = Crypto.randomBytes(16)
        val nonceB = Crypto.randomBytes(16)
        val aKeys = SessionKdf.derive(alice.private, bob.public, nonceA, nonceB, isClient = true)
        val bKeys = SessionKdf.derive(bob.private, alice.public, nonceA, nonceB, isClient = false)
        val client = SecureSession(
            aKeys.sendKey, aKeys.recvKey, aKeys.ivPrefix,
            aKeys.mediaSendKey, aKeys.mediaRecvKey, aKeys.mediaIvPrefix
        )
        val server = SecureSession(
            bKeys.sendKey, bKeys.recvKey, bKeys.ivPrefix,
            bKeys.mediaSendKey, bKeys.mediaRecvKey, bKeys.mediaIvPrefix
        )
        val packet = client.sealMedia(7, byteArrayOf(1, 2, 3))
        assertArrayEquals(byteArrayOf(1, 2, 3), server.openMedia(7, packet))
        val back = server.sealMedia(7, byteArrayOf(4, 5, 6))
        assertArrayEquals(byteArrayOf(4, 5, 6), client.openMedia(7, back))
        // направления не пересекаются: свой же пакет не расшифровывается встречным ключом
        assertNull(client.openMedia(7, packet))
        // медиа-ключи не совпадают с ключами кадра
        assertFalse(aKeys.mediaSendKey.contentEquals(aKeys.sendKey))
        assertFalse(aKeys.mediaIvPrefix.contentEquals(aKeys.ivPrefix))
    }

    @Test
    fun sessionMediaMaterialVector() {
        val v = vectors()["sessionKdf"].asObj()
        val ikm = Crypto.sha256(Crypto.unhex(v.str("sharedSecretHex")))
        val salt = Crypto.sha256(
            Crypto.unhex(v.str("nonceClientHex")),
            Crypto.unhex(v.str("nonceServerHex"))
        )
        val media = Crypto.hkdf(ikm, salt, "SoF/v1/media".toByteArray(Charsets.UTF_8), 72)
        assertEquals(v.str("mediaMaterialHex"), Crypto.hex(media))
    }

    @Test
    fun mailboxMediaKeysMatchForBothSides() {
        val alice = Identity.generate()
        val bob = Identity.generate()
        val a = Mailbox.mediaKeys(alice, bob.publicBytes, alice.number, bob.number)
        val b = Mailbox.mediaKeys(bob, alice.publicBytes, bob.number, alice.number)
        assertArrayEquals(a.sendKey, b.recvKey)
        assertArrayEquals(a.recvKey, b.sendKey)
        assertArrayEquals(a.ivPrefix, b.ivPrefix)
        // медиа-ключи звонка отличаются от ключей mailbox
        val mailbox = Mailbox.keys(alice, bob.publicBytes, alice.number, bob.number)
        assertFalse(a.sendKey.contentEquals(mailbox.sendKey))
    }

    @Test
    fun mailboxEndToEnd() {
        val alice = Identity.generate()
        val bob = Identity.generate()
        val cipher = Identity.generate()

        val message = Protocol.text("id-1", 1234567890L, "секретное сообщение")
        val keysA = Mailbox.keys(alice, bob.publicBytes, alice.number, bob.number)
        val envelope = Mailbox.seal(keysA, alice, message)

        val opened = Mailbox.open(bob, envelope)
        assertNotNull(opened)
        assertEquals(alice.number, opened!!.first)
        assertArrayEquals(message, opened.second)

        // посторонний не может открыть конверт
        assertNull(Mailbox.open(cipher, envelope))
    }

    @Test
    fun contactCardRoundTrip() {
        val alice = Identity.generate()
        val card = ContactCard.of(alice, "Алиса", "fcm-token", listOf("10.0.0.5:47544"))
        val decoded = ContactCard.decode(card.encode())
        assertNotNull(decoded)
        assertEquals(alice.number, decoded!!.number)
        assertArrayEquals(alice.publicBytes, decoded.publicKey)
        assertEquals("Алиса", decoded.name)

        // карточка с подменённым номером отклоняется
        val json = String(Crypto.unb64Url(card.encode().removePrefix("SOF1:")), Charsets.UTF_8)
        val tampered = json.replace(alice.number, "SOF-0000-0000-0000-0000")
        assertNull(ContactCard.decode("SOF1:" + Crypto.b64Url(tampered.toByteArray(Charsets.UTF_8))))
        assertNull(ContactCard.decode("мусор"))
    }

    @Test
    fun identityExportImportKeepsNumber() {
        val identity = Identity.generate()
        val restored = Identity.import(identity.export())
        assertEquals(identity.number, restored.number)
        assertArrayEquals(identity.publicBytes, restored.publicBytes)
    }

    @Test
    fun helloSignatureIsVerified() {
        val alice = Identity.generate()
        val eph = Crypto.generateEcKeyPair()
        val nonce = Crypto.randomBytes(16)
        val payload = Protocol.encodeHello(
            alice, Crypto.publicBytes(eph.public), nonce, "Алиса", 47544, 47545, "token"
        )
        val hello = Protocol.parseHello(payload)
        assertEquals(alice.number, hello.number)
        assertTrue(Protocol.verifyHello(hello))

        val bad = Protocol.parseHello(
            Protocol.encodeHello(alice, Crypto.publicBytes(eph.public), nonce, "Алиса", 47544, 47545, "token")
        )
        bad.idPub[5] = (bad.idPub[5].toInt() xor 0x01).toByte()
        assertFalse(Protocol.verifyHello(bad))
    }

    @Test
    fun fileChunkRoundTrip() {
        val data = ByteArray(1000) { (it % 251).toByte() }
        val payload = Protocol.fileChunk("abc123", 65536L, data)
        val chunk = Protocol.parseFileChunk(payload)
        assertEquals("abc123", chunk.id)
        assertEquals(65536L, chunk.offset)
        assertArrayEquals(data, chunk.data)
    }

    @Test
    fun jsonEscapesAndUnicode() {
        val original = mapOf(
            "text" to "кавычки \" и \\ и \n перевод",
            "n" to 42L,
            "flag" to true,
            "list" to listOf("a", "б", 1L)
        )
        val restored = Json.parse(Json.write(original)).asObj()
        assertEquals(original["text"], restored.str("text"))
        assertEquals(42L, restored["n"])
        assertEquals(true, restored["flag"])
    }
}
