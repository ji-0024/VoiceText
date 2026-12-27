package com.example.voicefloat

import kotlin.math.PI
import kotlin.math.sqrt
import kotlin.math.tanh

/**
 * Real-time low-latency DSP chain designed for quiet / whispered Japanese speech
 * (16kHz / 16-bit mono PCM):
 *
 * 1. 1st-order high-pass filter (~120Hz) to remove breath pops, DC bias, and low rumble.
 * 2. Adaptive noise-floor tracker + speech-aware soft AGC:
 *    - Keeps gain modest on pure background noise to prevent ASR hallucinations.
 *    - Smoothly boosts quiet speech toward target RMS with fast attack & gentle release.
 * 3. Per-sample gain interpolation (zero chunk-boundary clicks) + `tanh` soft limiter
 *    so sudden normal/loud speech never hard-clips.
 */
class WhisperAudioProcessor(
    boostLevel: Int = BOOST_STRONG,
    sampleRate: Int = 16000
) {
    private val maxGain: Float = when (boostLevel.coerceIn(BOOST_NORMAL, BOOST_MAX)) {
        BOOST_NORMAL -> 3.16f  // ~+10 dB
        BOOST_MAX -> 12.59f    // ~+22 dB
        else -> 6.31f          // ~+16 dB (default / recommended)
    }

    // 1st-order high-pass RC coefficient for fc = 120 Hz at 16 kHz
    private val hpAlpha: Float = run {
        val dt = 1.0 / sampleRate
        val rc = 1.0 / (2.0 * PI * HIGH_PASS_CUTOFF_HZ)
        (rc / (rc + dt)).toFloat()
    }

    // Filter & AGC state persisted across consecutive 50ms chunks
    private var prevRawIn: Float = 0f
    private var prevHpOut: Float = 0f
    private var currentGain: Float = 1.0f
    private var noiseFloorRms: Float = INITIAL_NOISE_FLOOR
    private var chunkCount: Int = 0

    fun reset() {
        prevRawIn = 0f
        prevHpOut = 0f
        currentGain = 1.0f
        noiseFloorRms = INITIAL_NOISE_FLOOR
        chunkCount = 0
    }

    /**
     * Processes a little-endian 16-bit mono PCM chunk in place.
     */
    fun processPcm16InPlace(pcmBytes: ByteArray) {
        val sampleCount = pcmBytes.size / 2
        if (sampleCount <= 0) return

        val filtered = FloatArray(sampleCount)
        var sumSq = 0.0

        // 1. Decode PCM16 -> [-1, 1] and apply 120Hz high-pass filter
        var i = 0
        var b = 0
        while (i < sampleCount) {
            val lo = pcmBytes[b].toInt() and 0xFF
            val hi = pcmBytes[b + 1].toInt()
            val raw = ((hi shl 8) or lo) * PCM16_INV_SCALE
            val hp = hpAlpha * (prevHpOut + raw - prevRawIn)
            prevRawIn = raw
            prevHpOut = hp
            filtered[i] = hp
            sumSq += (hp * hp).toDouble()
            i++
            b += 2
        }

        val rms = sqrt(sumSq / sampleCount).toFloat()

        // 2. Update adaptive background noise floor slowly on quiet frames
        if (chunkCount == 0) {
            noiseFloorRms = rms.coerceIn(MIN_NOISE_FLOOR, MAX_NOISE_FLOOR)
        } else if (rms < noiseFloorRms) {
            noiseFloorRms = (noiseFloorRms * 0.85f + rms * 0.15f).coerceAtLeast(MIN_NOISE_FLOOR)
        } else if (rms < noiseFloorRms * 2.0f) {
            noiseFloorRms = (noiseFloorRms * 0.97f + rms * 0.03f).coerceAtMost(MAX_NOISE_FLOOR)
        }
        chunkCount++

        // 3. Compute speech-aware target gain
        val speechThreshold = maxOf(noiseFloorRms * SPEECH_TO_NOISE_RATIO, ABS_MIN_SPEECH_RMS)
        val targetGain = when {
            rms < 1e-6f -> 1.0f
            rms < speechThreshold -> {
                // Keep pure background noise calm to avoid ASR hallucinations during pauses
                val ratio = (rms / speechThreshold).coerceIn(0f, 1f)
                1.0f + ratio * (NOISE_MAX_GAIN - 1.0f)
            }
            else -> {
                (TARGET_SPEECH_RMS / rms).coerceIn(1.0f, maxGain)
            }
        }

        // Fast attack so the first whispered syllable is boosted immediately; gentle release
        val smoothing = if (targetGain > currentGain) ATTACK_ALPHA else RELEASE_ALPHA
        val endGain = currentGain + (targetGain - currentGain) * smoothing
        val startGain = currentGain
        val gainStep = (endGain - startGain) / sampleCount.toFloat()
        currentGain = endGain

        // 4. Apply smoothly interpolated gain + soft limiter and re-encode PCM16
        var g = startGain
        i = 0
        b = 0
        while (i < sampleCount) {
            val boosted = filtered[i] * g
            val limited = softLimit(boosted)
            val pcmInt = (limited * 32767.0f).toInt().coerceIn(-32768, 32767)
            pcmBytes[b] = (pcmInt and 0xFF).toByte()
            pcmBytes[b + 1] = ((pcmInt ushr 8) and 0xFF).toByte()
            g += gainStep
            i++
            b += 2
        }
    }

    private fun softLimit(x: Float): Float {
        val absX = if (x < 0f) -x else x
        if (absX <= LIMITER_KNEE) return x
        // Smooth tanh saturation above 0.80 so peaks smoothly approach +/-0.98 without hard clipping
        val sign = if (x < 0f) -1.0 else 1.0
        val excess = (absX - LIMITER_KNEE) / (1.0 - LIMITER_KNEE)
        val compressed = LIMITER_KNEE + (1.0 - LIMITER_KNEE) * tanh(excess)
        return (sign * compressed).toFloat().coerceIn(-0.99f, 0.99f)
    }

    companion object {
        const val BOOST_NORMAL = 1
        const val BOOST_STRONG = 2
        const val BOOST_MAX = 3

        private const val PCM16_INV_SCALE = 1.0f / 32768.0f
        private const val HIGH_PASS_CUTOFF_HZ = 120.0
        private const val TARGET_SPEECH_RMS = 0.13f
        private const val INITIAL_NOISE_FLOOR = 0.002f
        private const val MIN_NOISE_FLOOR = 0.0004f
        private const val MAX_NOISE_FLOOR = 0.015f
        private const val SPEECH_TO_NOISE_RATIO = 1.55f
        private const val ABS_MIN_SPEECH_RMS = 0.0012f
        private const val NOISE_MAX_GAIN = 1.6f
        private const val ATTACK_ALPHA = 0.65f
        private const val RELEASE_ALPHA = 0.22f
        private const val LIMITER_KNEE = 0.80f
    }
}
