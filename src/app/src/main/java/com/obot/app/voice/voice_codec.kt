package com.obot.app.voice

internal data class AudioFrame(val seq: Int, val payload: ByteArray)

internal data class VoiceCapture(
    val pcm16le: ByteArray,
    val sampleRate: Int = 16_000,
    val channelCount: Int = 1,
    val bitsPerSample: Int = 16
) {
    /** 检测外设麦克风硬件未接通、静音或全零采样导致的近似无声帧。 */
    fun isEffectivelySilent(
        peakAbsThreshold: Int = 64,
        dynamicRangeThreshold: Int = 32,
    ): Boolean {
        if (pcm16le.size < 2) return true
        var maxSample = Int.MIN_VALUE
        var minSample = Int.MAX_VALUE
        var maxAbs = 0
        var i = 0
        while (i + 1 < pcm16le.size) {
            val lo = pcm16le[i].toInt() and 0xFF
            val hi = pcm16le[i + 1].toInt()
            val sample = (hi shl 8) or lo
            if (sample > maxSample) maxSample = sample
            if (sample < minSample) minSample = sample
            val absVal = if (sample == Int.MIN_VALUE) Int.MAX_VALUE else kotlin.math.abs(sample)
            if (absVal > maxAbs) maxAbs = absVal
            if (maxAbs >= peakAbsThreshold && maxSample - minSample >= dynamicRangeThreshold) {
                return false
            }
            i += 2
        }
        return true
    }
}

internal enum class FrameAcceptance {
    ACCEPTED,
    DROPPED_EMPTY,
    DROPPED_OUT_OF_ORDER,
    DROPPED_OVERFLOW
}

private val IMA_STEP_TABLE = intArrayOf(
    7, 8, 9, 10, 11, 12, 13, 14, 16, 17, 19, 21, 23, 25, 28, 31,
    34, 37, 41, 45, 50, 55, 60, 66, 73, 80, 88, 97, 107, 118, 130, 143,
    157, 173, 190, 209, 230, 253, 279, 307, 337, 371, 408, 449, 494, 544, 598, 658,
    724, 796, 876, 963, 1060, 1166, 1282, 1411, 1552, 1707, 1878, 2066, 2272, 2499, 2749, 3024,
    3327, 3660, 4026, 4428, 4871, 5358, 5894, 6484, 7132, 7845, 8630, 9493, 10442, 11487, 12635, 13899,
    15289, 16818, 18500, 20350, 22385, 24623, 27086, 29794, 32767
)
private val IMA_INDEX_TABLE = intArrayOf(-1, -1, -1, -1, 2, 4, 6, 8)

internal object AdpcmDecoder {
    fun decode(frame: ByteArray): ShortArray {
        if (frame.size < 4) return ShortArray(0)
        var predictor = (frame[0].toInt() and 0xFF) or (frame[1].toInt() shl 8)
        var stepIndex = (frame[2].toInt() and 0xFF).coerceIn(0, IMA_STEP_TABLE.lastIndex)
        val samples = ShortArray((frame.size - 4) * 2)
        var written = 0
        for (i in 4 until frame.size) {
            val packed = frame[i].toInt() and 0xFF
            for (nibble in intArrayOf(packed shr 4, packed and 0x0F)) {
                val step = IMA_STEP_TABLE[stepIndex]
                var diff = step shr 3
                if (nibble and 1 != 0) diff += step shr 2
                if (nibble and 2 != 0) diff += step shr 1
                if (nibble and 4 != 0) diff += step
                if (nibble and 8 != 0) diff = -diff
                predictor = (predictor + diff).coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                stepIndex = (stepIndex + IMA_INDEX_TABLE[nibble and 7]).coerceIn(0, IMA_STEP_TABLE.lastIndex)
                samples[written++] = predictor.toShort()
            }
        }
        return samples
    }
}

internal class VoiceStreamAssembler(private val maxSamples: Int = 16_000 * 15) {
    private val samples = mutableListOf<Short>()
    private var expectedSeq: Int? = null
    private var started = false
    private var overflowed = false

    fun start() {
        reset()
        started = true
    }

    fun onFrame(frame: AudioFrame): FrameAcceptance {
        if (!started) return FrameAcceptance.DROPPED_OUT_OF_ORDER
        if (frame.payload.isEmpty()) return FrameAcceptance.DROPPED_EMPTY
        val expected = expectedSeq
        if (expected != null && frame.seq != expected) return FrameAcceptance.DROPPED_OUT_OF_ORDER
        val decoded = AdpcmDecoder.decode(frame.payload)
        if (decoded.isEmpty()) return FrameAcceptance.DROPPED_EMPTY
        if (samples.size + decoded.size > maxSamples) {
            overflowed = true
            return FrameAcceptance.DROPPED_OVERFLOW
        }
        samples.addAll(decoded.asList())
        expectedSeq = frame.seq + 1
        return FrameAcceptance.ACCEPTED
    }

    fun finish(): VoiceCapture? {
        if (!started || overflowed || samples.isEmpty()) {
            reset()
            return null
        }
        val pcm = ByteArray(samples.size * 2)
        samples.forEachIndexed { index, sample ->
            pcm[index * 2] = (sample.toInt() and 0xFF).toByte()
            pcm[index * 2 + 1] = ((sample.toInt() shr 8) and 0xFF).toByte()
        }
        reset()
        return VoiceCapture(pcm)
    }

    fun discard() = reset()

    private fun reset() {
        started = false
        expectedSeq = null
        overflowed = false
        samples.clear()
    }
}
