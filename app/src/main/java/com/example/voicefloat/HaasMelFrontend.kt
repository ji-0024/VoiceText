package com.example.voicefloat

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Exact log-mel spectrogram frontend matching `Haas-ASR/ondevice/common/runtime.py`
 * (`MelFrontend` / NeMo `AudioToMelSpectrogramPreprocessor` at inference without dither):
 *
 * 1. Pre-emphasis: `y[0] = x[0]`, `y[n] = x[n] - preemph * x[n - 1]`
 * 2. Center-padded STFT (`pad = nFft / 2` zeros on both sides) with centered `mel_window.f32`
 * 3. Power spectrum `|X|^2` multiplied by `mel_filterbank.f32`, then `ln(mel + logGuard)`
 * 4. Per-feature normalization in float64 over valid frames (`samples / hop`) using `N - 1`
 *    unbiased standard deviation plus `stdEps`.
 */
class HaasMelFrontend(
    val config: MelConfig,
    modelWindow: FloatArray,
    filterbank: FloatArray
) {
    data class MelConfig(
        val nFft: Int,
        val hop: Int,
        val preemph: Float,
        val logGuard: Float,
        val stdEps: Float,
        val nMels: Int
    )

    data class MelOutput(
        val data: FloatArray, // Row-major [nMels, frames]
        val nMels: Int,
        val frames: Int
    )

    private val nFft = config.nFft
    private val halfFft = nFft / 2
    private val nBins = halfFft + 1
    private val nMels = config.nMels

    private val centeredWindow = FloatArray(nFft)
    private val filterbankFlat: FloatArray = filterbank.copyOf()
    private val filterMinBin = IntArray(nMels)
    private val filterMaxBin = IntArray(nMels)

    // Precomputed radix-2 FFT tables
    private val fftBits: Int
    private val bitRev: IntArray
    private val cosTable: FloatArray
    private val sinTable: FloatArray

    init {
        require(nFft > 0 && (nFft and (nFft - 1)) == 0) { "nFft must be a power of 2, got $nFft" }
        require(filterbankFlat.size == nMels * nBins) {
            "Expected filterbank size ${nMels * nBins}, got ${filterbankFlat.size}"
        }
        val left = (nFft - modelWindow.size) / 2
        for (i in modelWindow.indices) {
            val dst = left + i
            if (dst in 0 until nFft) {
                centeredWindow[dst] = modelWindow[i]
            }
        }

        // Precompute non-zero frequency bin bounds for each triangular mel filter (~15-20x fewer ops)
        for (m in 0 until nMels) {
            val rowOff = m * nBins
            var minB = nBins
            var maxB = -1
            for (b in 0 until nBins) {
                if (filterbankFlat[rowOff + b] != 0f) {
                    if (minB == nBins) minB = b
                    maxB = b
                }
            }
            filterMinBin[m] = minB
            filterMaxBin[m] = maxB
        }

        fftBits = Integer.numberOfTrailingZeros(nFft)
        bitRev = IntArray(nFft) { idx ->
            var x = idx
            var r = 0
            for (bit in 0 until fftBits) {
                r = (r shl 1) or (x and 1)
                x = x ushr 1
            }
            r
        }
        cosTable = FloatArray(halfFft)
        sinTable = FloatArray(halfFft)
        for (i in 0 until halfFft) {
            val angle = -2.0 * PI * i / nFft
            cosTable[i] = cos(angle).toFloat()
            sinTable[i] = sin(angle).toFloat()
        }
    }

    fun validFrames(sampleCount: Int): Int = sampleCount / config.hop

    /**
     * Computes normalized log-mel features `[nMels, frames]` (row-major) from mono float32 audio
     * in range `[-1, 1]` over `[offset, offset + length)`.
     */
    fun compute(audio: FloatArray, offset: Int = 0, length: Int = audio.size - offset): MelOutput {
        val frames = validFrames(length)
        if (frames <= 0) {
            return MelOutput(FloatArray(0), nMels, 0)
        }

        val hop = config.hop
        val preemph = config.preemph
        val logGuard = config.logGuard
        val stdEps = config.stdEps.toDouble()

        // 1. Center-padded pre-emphasized signal
        val sig = FloatArray(length + nFft)
        sig[halfFft] = audio[offset]
        for (i in 1 until length) {
            sig[halfFft + i] = audio[offset + i] - preemph * audio[offset + i - 1]
        }

        // Reusable per-frame buffers
        val re = FloatArray(nFft)
        val im = FloatArray(nFft)
        val power = FloatArray(nBins)
        val melLog = DoubleArray(nMels * frames)

        // 2 & 3. Windowed STFT -> power spectrum -> mel filterbank -> log
        for (f in 0 until frames) {
            val base = f * hop
            for (k in 0 until nFft) {
                val rev = bitRev[k]
                re[rev] = sig[base + k] * centeredWindow[k]
                im[rev] = 0f
            }

            fftInPlaceBitReversed(re, im)

            for (b in 0 until nBins) {
                val rr = re[b]
                val ii = im[b]
                power[b] = rr * rr + ii * ii
            }

            for (m in 0 until nMels) {
                var sum = 0f
                val minB = filterMinBin[m]
                val maxB = filterMaxBin[m]
                if (minB <= maxB) {
                    val rowOff = m * nBins
                    var b = minB
                    while (b <= maxB) {
                        sum += filterbankFlat[rowOff + b] * power[b]
                        b++
                    }
                }
                melLog[m * frames + f] = ln((sum + logGuard).toDouble())
            }
        }

        // 4. Per-feature normalization in float64 (matching NeMo / runtime.py)
        val out = FloatArray(nMels * frames)
        for (m in 0 until nMels) {
            val rowOff = m * frames
            var mean = 0.0
            for (f in 0 until frames) {
                mean += melLog[rowOff + f]
            }
            mean /= frames

            val std = if (frames > 1) {
                var varSum = 0.0
                for (f in 0 until frames) {
                    val d = melLog[rowOff + f] - mean
                    varSum += d * d
                }
                sqrt(varSum / (frames - 1))
            } else {
                0.0
            }

            val invDenom = 1.0 / (std + stdEps)
            for (f in 0 until frames) {
                out[rowOff + f] = ((melLog[rowOff + f] - mean) * invDenom).toFloat()
            }
        }

        return MelOutput(out, nMels, frames)
    }

    private fun fftInPlaceBitReversed(re: FloatArray, im: FloatArray) {
        var size = 2
        while (size <= nFft) {
            val halfSize = size ushr 1
            val tableStep = nFft / size
            var i = 0
            while (i < nFft) {
                var k = 0
                var j = i
                val end = i + halfSize
                while (j < end) {
                    val l = j + halfSize
                    val c = cosTable[k]
                    val s = sinTable[k]
                    val tRe = re[l] * c - im[l] * s
                    val tIm = re[l] * s + im[l] * c
                    re[l] = re[j] - tRe
                    im[l] = im[j] - tIm
                    re[j] = re[j] + tRe
                    im[j] = im[j] + tIm
                    j++
                    k += tableStep
                }
                i += size
            }
            size = size shl 1
        }
    }

    companion object {
        fun fromDirectory(directory: File, config: MelConfig): HaasMelFrontend {
            val window = readLittleEndianFloats(File(directory, "mel_window.f32"))
            val bank = readLittleEndianFloats(File(directory, "mel_filterbank.f32"))
            return HaasMelFrontend(config, window, bank)
        }

        fun readLittleEndianFloats(file: File): FloatArray {
            val bytes = file.readBytes()
            require(bytes.size % 4 == 0) {
                "Float32 binary file size is not a multiple of 4: ${file.name} (${bytes.size})"
            }
            val count = bytes.size / 4
            val out = FloatArray(count)
            val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            buf.asFloatBuffer().get(out)
            return out
        }
    }
}
