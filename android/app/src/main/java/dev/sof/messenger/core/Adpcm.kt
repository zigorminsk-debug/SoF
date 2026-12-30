package dev.sof.messenger.core

/**
 * IMA ADPCM (4 бита на сэмпл, 4:1) для голоса: PCM 16 кГц моно, 20 мс = 320 сэмплов = 160 байт.
 * Реализация обязана совпадать с C#-версией бит в бит (проверяется golden-вектором shared/vectors.json).
 * Состояние кодировщика/декодера живёт между пакетами — передавайте один и тот же массив state.
 */
object Adpcm {

    private val STEP_TABLE = intArrayOf(
        7, 8, 9, 10, 11, 12, 13, 14, 16, 17, 19, 21, 23, 25, 28, 31, 34, 37, 41, 45, 50,
        55, 60, 66, 73, 80, 88, 97, 107, 118, 130, 143, 157, 173, 190, 209, 230, 253, 279,
        307, 337, 371, 408, 449, 494, 544, 598, 658, 724, 796, 876, 963, 1060, 1166, 1282,
        1411, 1552, 1707, 1878, 2066, 2272, 2499, 2749, 3024, 3327, 3660, 4026, 4428, 4871,
        5358, 5894, 6484, 7132, 7845, 8630, 9493, 10442, 11487, 12635, 13899, 15289, 16818,
        18500, 20350, 22385, 24623, 27086, 29794, 32767
    )

    private val INDEX_TABLE = intArrayOf(-1, -1, -1, -1, 2, 4, 6, 8, -1, -1, -1, -1, 2, 4, 6, 8)

    const val SAMPLES_PER_FRAME = 320
    const val ENCODED_BYTES = 160

    fun newState(): IntArray = intArrayOf(0, 0) // [predictor, stepIndex]

    /** @param pcm отсчёты, @param count сколько отсчётов кодировать, @param state [predictor, stepIndex] */
    fun encode(pcm: ShortArray, count: Int, state: IntArray): ByteArray {
        var predictor = state[0]
        var index = state[1]
        val samples = minOf(count, pcm.size)
        val out = ByteArray((samples + 1) / 2)
        var byteIndex = 0
        var i = 0
        while (i < samples) {
            var packed = 0
            var k = 0
            while (k < 2) {
                var code = 0
                if (i + k < samples) {
                    val step = STEP_TABLE[index]
                    var diff = pcm[i + k].toInt() - predictor
                    if (diff < 0) {
                        code = 8
                        diff = -diff
                    }
                    var delta = step shr 3
                    if (diff >= step) {
                        code = code or 4
                        diff -= step
                        delta += step
                    }
                    if (diff >= (step shr 1)) {
                        code = code or 2
                        diff -= step shr 1
                        delta += step shr 1
                    }
                    if (diff >= (step shr 2)) {
                        code = code or 1
                        delta += step shr 2
                    }
                    predictor = if (code and 8 != 0) predictor - delta else predictor + delta
                    if (predictor > 32767) predictor = 32767
                    if (predictor < -32768) predictor = -32768
                    index += INDEX_TABLE[code and 0x0F]
                    if (index < 0) index = 0
                    if (index > 88) index = 88
                }
                packed = packed or ((code and 0x0F) shl (4 * k))
                k++
            }
            out[byteIndex++] = packed.toByte()
            i += 2
        }
        state[0] = predictor
        state[1] = index
        return out
    }

    /** @return число декодированных отсчётов */
    fun decode(data: ByteArray, out: ShortArray, state: IntArray): Int {
        var predictor = state[0]
        var index = state[1]
        var produced = 0
        for (b in data) {
            val packed = b.toInt() and 0xFF
            var k = 0
            while (k < 2) {
                if (produced >= out.size) {
                    state[0] = predictor
                    state[1] = index
                    return produced
                }
                val code = (packed ushr (4 * k)) and 0x0F
                val step = STEP_TABLE[index]
                var delta = step shr 3
                if (code and 4 != 0) delta += step
                if (code and 2 != 0) delta += step shr 1
                if (code and 1 != 0) delta += step shr 2
                predictor = if (code and 8 != 0) predictor - delta else predictor + delta
                if (predictor > 32767) predictor = 32767
                if (predictor < -32768) predictor = -32768
                index += INDEX_TABLE[code]
                if (index < 0) index = 0
                if (index > 88) index = 88
                out[produced++] = predictor.toShort()
                k++
            }
        }
        state[0] = predictor
        state[1] = index
        return produced
    }
}
