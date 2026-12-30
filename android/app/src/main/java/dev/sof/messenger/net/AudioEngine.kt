package dev.sof.messenger.net

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import dev.sof.messenger.core.Adpcm
import dev.sof.messenger.core.Crypto
import dev.sof.messenger.core.Logx
import dev.sof.messenger.core.Stun
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress

/**
 * Голосовой канал: PCM 16 кГц моно -> ADPCM (4:1) -> AES-256-GCM -> UDP.
 * 20 мс на пакет, ~72 кбит/с с учётом заголовков. Jitter-buffer — очередь воспроизведения AudioTrack.
 */
class AudioEngine {

    companion object {
        const val SAMPLE_RATE = 16000
        const val FRAME_SAMPLES = 320 // 20 мс
    }

    private var socket: DatagramSocket? = null
    private var record: AudioRecord? = null
    private var track: AudioTrack? = null

    @Volatile
    private var running = false

    @Volatile
    private var remoteAddress: InetAddress? = null

    @Volatile
    private var remotePort = 0

    /** Все известные адреса собеседника: если по первому ничего не приходит — пробуем следующий. */
    @Volatile
    private var destinations: List<Pair<String, Int>> = emptyList()

    private var destIndex = 0
    private var lastSwitchAt = 0L

    @Volatile
    private var receivedAny = false

    private var external: Stun.Endpoint? = null

    private var sendKey: ByteArray = ByteArray(32)
    private var recvKey: ByteArray = ByteArray(32)
    private var ivPrefix: ByteArray = ByteArray(8)
    private var sendSequence = 0L
    private var captureThread: Thread? = null
    private var receiveThread: Thread? = null

    var localPort: Int = 0
        private set

    val isRunning: Boolean get() = running

    /** Занимает UDP-порт и готовит микрофон/динамик. Возвращает фактический локальный порт. */
    @SuppressLint("MissingPermission")
    fun open(
        preferredPort: Int,
        mediaSend: ByteArray,
        mediaRecv: ByteArray,
        ivPrefix: ByteArray,
        stunServers: List<String> = emptyList()
    ): Int {
        close()
        this.sendKey = mediaSend
        this.recvKey = mediaRecv
        this.ivPrefix = ivPrefix
        val ds = try {
            DatagramSocket(null as InetSocketAddress?).apply {
                reuseAddress = true
                bind(InetSocketAddress(preferredPort))
                soTimeout = 500
            }
        } catch (e: Exception) {
            Logx.i("audio", "не удалось занять UDP $preferredPort: ${e.message}")
            DatagramSocket().apply { soTimeout = 500 }
        }
        socket = ds
        localPort = ds.localPort
        // Внешний адрес узнаём ИМЕННО этим сокетом: NAT может дать другой порт, и тогда
        // собеседник слал бы медиа «в никуда» (звонок слышно только в одну сторону).
        if (stunServers.isNotEmpty()) external = Stun.discoverWith(ds, stunServers)
        running = true

        try {
            val minIn = AudioRecord.getMinBufferSize(
                SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
            )
            val rec = AudioRecord(
                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                maxOf(minIn, FRAME_SAMPLES * 2 * 8)
            )
            if (rec.state == AudioRecord.STATE_INITIALIZED) {
                rec.startRecording()
                record = rec
            } else {
                Logx.i("audio", "микрофон недоступен (state=${rec.state})")
                rec.release()
            }
        } catch (e: Exception) {
            Logx.i("audio", "микрофон: ${e.message}")
        }

        try {
            val minOut = AudioTrack.getMinBufferSize(
                SAMPLE_RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT
            )
            val tr = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(SAMPLE_RATE)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                .setBufferSizeInBytes(maxOf(minOut, FRAME_SAMPLES * 2 * 16))
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
            tr.play()
            track = tr
        } catch (e: Exception) {
            Logx.i("audio", "динамик: ${e.message}")
        }

        captureThread = Thread({ captureLoop() }, "sof-audio-capture").apply { isDaemon = true; start() }
        receiveThread = Thread({ receiveLoop() }, "sof-audio-receive").apply { isDaemon = true; start() }
        Logx.i("audio", "медиа-канал открыт на UDP $localPort")
        return localPort
    }

    fun connect(host: String, port: Int) = connect(listOf(host to port))

    /** Список адресов собеседника по приоритету: первый — основной, остальные — резерв. */
    fun connect(hosts: List<Pair<String, Int>>) {
        val usable = hosts.filter { it.first.isNotBlank() && it.second > 0 }
        if (usable.isEmpty()) {
            Logx.i("audio", "connect: нет пригодных адресов")
            return
        }
        destinations = usable
        destIndex = 0
        lastSwitchAt = System.currentTimeMillis()
        applyDestination(usable[0])
        Logx.i("audio", "медиа -> ${usable.joinToString { "${it.first}:${it.second}" }}")
    }

    /** Внешний адрес медиа-сокета (STUN), если удалось узнать. */
    fun externalEndpoint(): Stun.Endpoint? = external

    private fun applyDestination(destination: Pair<String, Int>) {
        try {
            remoteAddress = InetAddress.getByName(destination.first)
            remotePort = destination.second
        } catch (e: Exception) {
            Logx.i("audio", "адрес ${destination.first}: ${e.message}")
        }
    }

    /** Пока не получили ни одного пакета — каждые 2.5 с пробуем следующий адрес. */
    private fun rotateDestinationIfSilent() {
        if (receivedAny) return
        val list = destinations
        if (list.size < 2) return
        if (System.currentTimeMillis() - lastSwitchAt < 2500) return
        destIndex = (destIndex + 1) % list.size
        lastSwitchAt = System.currentTimeMillis()
        val next = list[destIndex]
        applyDestination(next)
        Logx.i("audio", "медиа -> резервный адрес ${next.first}:${next.second}")
    }

    fun close() {
        running = false
        try {
            record?.let {
                it.stop()
                it.release()
            }
        } catch (e: Exception) {
            // игнорируем
        }
        record = null
        try {
            track?.let {
                it.stop()
                it.release()
            }
        } catch (e: Exception) {
            // игнорируем
        }
        track = null
        try {
            socket?.close()
        } catch (e: Exception) {
            // игнорируем
        }
        socket = null
        remoteAddress = null
        remotePort = 0
        destinations = emptyList()
        receivedAny = false
        external = null
        captureThread = null
        receiveThread = null
    }

    private fun captureLoop() {
        val rec = record ?: return
        val pcm = ShortArray(FRAME_SAMPLES)
        val state = Adpcm.newState()
        while (running) {
            val read = try {
                rec.read(pcm, 0, pcm.size)
            } catch (e: Exception) {
                -1
            }
            if (read <= 0) continue
            rotateDestinationIfSilent()
            val target = remoteAddress
            val port = remotePort
            if (target == null || port == 0) continue
            val encoded = Adpcm.encode(pcm, read, state)
            val sequence = sendSequence++
            val sealed = seal(sequence, encoded)
            val packet = ByteArray(4 + sealed.size)
            writeUInt(packet, 0, sequence)
            System.arraycopy(sealed, 0, packet, 4, sealed.size)
            try {
                socket?.send(DatagramPacket(packet, packet.size, target, port))
            } catch (e: Exception) {
                if (running) Logx.i("audio", "send: ${e.message}")
            }
        }
    }

    private fun receiveLoop() {
        val ds = socket ?: return
        val buffer = ByteArray(1500)
        val pcm = ShortArray(FRAME_SAMPLES)
        val state = Adpcm.newState()
        while (running) {
            try {
                val packet = DatagramPacket(buffer, buffer.size)
                ds.receive(packet)
                if (packet.length <= 4) continue
                val sequence = readUInt(buffer, 0)
                val sealed = buffer.copyOfRange(4, packet.length)
                if (sequence <= lastReceived && lastReceived - sequence < 128) continue // простой антиреплей
                lastReceived = sequence
                val plain = open(sequence, sealed) ?: continue
                receivedAny = true
                val samples = Adpcm.decode(plain, pcm, state)
                if (samples > 0) track?.write(pcm, 0, samples)
            } catch (e: Exception) {
                if (!running) break
            }
        }
    }

    @Volatile
    private var lastReceived = -1L

    private fun seal(sequence: Long, payload: ByteArray): ByteArray {
        val nonce = nonceFor(sequence)
        return Crypto.aesEncrypt(sendKey, nonce, payload, byteArrayOf(0x4D))
    }

    private fun open(sequence: Long, payload: ByteArray): ByteArray? = try {
        Crypto.aesDecrypt(recvKey, nonceFor(sequence), payload, byteArrayOf(0x4D))
    } catch (e: Exception) {
        null
    }

    private fun nonceFor(sequence: Long): ByteArray {
        val nonce = ByteArray(12)
        System.arraycopy(ivPrefix, 0, nonce, 0, 8)
        nonce[8] = (sequence ushr 24).toByte()
        nonce[9] = (sequence ushr 16).toByte()
        nonce[10] = (sequence ushr 8).toByte()
        nonce[11] = sequence.toByte()
        return nonce
    }

    private fun writeUInt(target: ByteArray, offset: Int, value: Long) {
        target[offset] = (value ushr 24).toByte()
        target[offset + 1] = (value ushr 16).toByte()
        target[offset + 2] = (value ushr 8).toByte()
        target[offset + 3] = value.toByte()
    }

    private fun readUInt(source: ByteArray, offset: Int): Long =
        ((source[offset].toLong() and 0xFF) shl 24) or
            ((source[offset + 1].toLong() and 0xFF) shl 16) or
            ((source[offset + 2].toLong() and 0xFF) shl 8) or
            (source[offset + 3].toLong() and 0xFF)
}
