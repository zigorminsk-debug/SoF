namespace SoF.Core;

/// <summary>
/// IMA ADPCM (4 бита на сэмпл, сжатие 4:1): PCM 16 кГц моно, 20 мс = 320 сэмплов = 160 байт.
/// Бит в бит совпадает с Kotlin-версией (golden-вектор в shared/vectors.json).
/// Состояние (predictor, stepIndex) живёт между пакетами — передавайте один и тот же int[].
/// </summary>
public static class Adpcm
{
    public const int SamplesPerFrame = 320;
    public const int EncodedBytes = 160;

    private static readonly int[] StepTable =
    {
        7, 8, 9, 10, 11, 12, 13, 14, 16, 17, 19, 21, 23, 25, 28, 31, 34, 37, 41, 45, 50,
        55, 60, 66, 73, 80, 88, 97, 107, 118, 130, 143, 157, 173, 190, 209, 230, 253, 279,
        307, 337, 371, 408, 449, 494, 544, 598, 658, 724, 796, 876, 963, 1060, 1166, 1282,
        1411, 1552, 1707, 1878, 2066, 2272, 2499, 2749, 3024, 3327, 3660, 4026, 4428, 4871,
        5358, 5894, 6484, 7132, 7845, 8630, 9493, 10442, 11487, 12635, 13899, 15289, 16818,
        18500, 20350, 22385, 24623, 27086, 29794, 32767
    };

    private static readonly int[] IndexTable = { -1, -1, -1, -1, 2, 4, 6, 8, -1, -1, -1, -1, 2, 4, 6, 8 };

    public static int[] NewState() => new int[2];

    public static byte[] Encode(short[] pcm, int count, int[] state)
    {
        var predictor = state[0];
        var index = state[1];
        var samples = Math.Min(count, pcm.Length);
        var output = new byte[(samples + 1) / 2];
        var byteIndex = 0;
        var i = 0;
        while (i < samples)
        {
            var packed = 0;
            for (var k = 0; k < 2; k++)
            {
                var code = 0;
                if (i + k < samples)
                {
                    var step = StepTable[index];
                    var diff = pcm[i + k] - predictor;
                    if (diff < 0)
                    {
                        code = 8;
                        diff = -diff;
                    }
                    var delta = step >> 3;
                    if (diff >= step)
                    {
                        code |= 4;
                        diff -= step;
                        delta += step;
                    }
                    if (diff >= (step >> 1))
                    {
                        code |= 2;
                        diff -= step >> 1;
                        delta += step >> 1;
                    }
                    if (diff >= (step >> 2))
                    {
                        code |= 1;
                        delta += step >> 2;
                    }
                    predictor = (code & 8) != 0 ? predictor - delta : predictor + delta;
                    if (predictor > 32767) predictor = 32767;
                    if (predictor < -32768) predictor = -32768;
                    index += IndexTable[code & 0x0F];
                    if (index < 0) index = 0;
                    if (index > 88) index = 88;
                }
                packed |= (code & 0x0F) << (4 * k);
            }
            output[byteIndex++] = (byte)packed;
            i += 2;
        }
        state[0] = predictor;
        state[1] = index;
        return output;
    }

    public static int Decode(byte[] data, short[] output, int[] state)
    {
        var predictor = state[0];
        var index = state[1];
        var produced = 0;
        foreach (var b in data)
        {
            var packed = b & 0xFF;
            for (var k = 0; k < 2; k++)
            {
                if (produced >= output.Length)
                {
                    state[0] = predictor;
                    state[1] = index;
                    return produced;
                }
                var code = (packed >> (4 * k)) & 0x0F;
                var step = StepTable[index];
                var delta = step >> 3;
                if ((code & 4) != 0) delta += step;
                if ((code & 2) != 0) delta += step >> 1;
                if ((code & 1) != 0) delta += step >> 2;
                predictor = (code & 8) != 0 ? predictor - delta : predictor + delta;
                if (predictor > 32767) predictor = 32767;
                if (predictor < -32768) predictor = -32768;
                index += IndexTable[code];
                if (index < 0) index = 0;
                if (index > 88) index = 88;
                output[produced++] = (short)predictor;
            }
        }
        state[0] = predictor;
        state[1] = index;
        return produced;
    }
}
