package com.example.voicefloat

import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.math.sqrt

class WhisperAudioProcessorTest {

    private fun encodePcm16(samples: FloatArray): ByteArray {
        val out = ByteArray(samples.size * 2)
        for (i in samples.indices) {
            val v = (samples[i] * 32767.0f).toInt().coerceIn(-32768, 32767)
            out[i * 2] = (v and 0xFF).toByte()
            out[i * 2 + 1] = ((v ushr 8) and 0xFF).toByte()
        }
        return out
    }

    private fun decodeRmsAndPeak(pcm: ByteArray): Pair<Float, Float> {
        val n = pcm.size / 2
        var sumSq = 0.0
        var peak = 0f
        for (i in 0 until n) {
            val lo = pcm[i * 2].toInt() and 0xFF
            val hi = pcm[i * 2 + 1].toInt()
            val s = ((hi shl 8) or lo) / 32768.0f
            sumSq += s * s
            val a = abs(s)
            if (a > peak) peak = a
        }
        return sqrt(sumSq / n).toFloat() to peak
    }

    @Test
    fun boostsQuietWhisperSpeechWithoutHardClipping() {
        val processor = WhisperAudioProcessor(boostLevel = WhisperAudioProcessor.BOOST_STRONG)
        val sr = 16000
        val chunkSamples = 800 // 50ms

        // Feed 1 quiet noise chunk then 4 whispered 1kHz speech chunks (amplitude 0.015)
        val noise = encodePcm16(FloatArray(chunkSamples) { 0.0005f * sin(2.0 * PI * 300.0 * it / sr).toFloat() })
        processor.processPcm16InPlace(noise)

        var lastRms = 0f
        var lastPeak = 0f
        repeat(4) { c ->
            val speech = FloatArray(chunkSamples) { i ->
                (0.015 * sin(2.0 * PI * 1000.0 * (c * chunkSamples + i) / sr)).toFloat()
            }
            val pcm = encodePcm16(speech)
            processor.processPcm16InPlace(pcm)
            val (r, p) = decodeRmsAndPeak(pcm)
            lastRms = r
            lastPeak = p
        }
        // Original RMS is ~0.0106; boosted RMS should be > 0.045 (~4x+ gain) and safely below clipping
        assertTrue("Expected boosted RMS > 0.045, got $lastRms", lastRms > 0.045f)
        assertTrue("Expected peak < 0.99, got $lastPeak", lastPeak < 0.99f)
    }

    @Test
    fun attenuatesLowFrequencyBreathPopAndSoftLimitsLoudSpeech() {
        val processor = WhisperAudioProcessor(boostLevel = WhisperAudioProcessor.BOOST_MAX)
        val sr = 16000
        val chunkSamples = 800

        // Pure 40Hz breath rumble should be attenuated relative to 1kHz speech
        val lowFreq = FloatArray(chunkSamples) { i -> (0.2 * sin(2.0 * PI * 40.0 * i / sr)).toFloat() }
        val highFreq = FloatArray(chunkSamples) { i -> (0.2 * sin(2.0 * PI * 1000.0 * i / sr)).toFloat() }
        val p1 = WhisperAudioProcessor(boostLevel = WhisperAudioProcessor.BOOST_NORMAL)
        val p2 = WhisperAudioProcessor(boostLevel = WhisperAudioProcessor.BOOST_NORMAL)
        val lowPcm = encodePcm16(lowFreq)
        val highPcm = encodePcm16(highFreq)
        p1.processPcm16InPlace(lowPcm)
        p2.processPcm16InPlace(highPcm)
        val (lowRms, _) = decodeRmsAndPeak(lowPcm)
        val (highRms, _) = decodeRmsAndPeak(highPcm)
        assertTrue("Expected 40Hz rumble ($lowRms) attenuated below 1kHz ($highRms)", lowRms < highRms * 0.65f)

        // Sudden loud speech (amplitude 0.95) must stay soft-limited cleanly below 1.0
        val loud = encodePcm16(FloatArray(chunkSamples) { i -> (0.95 * sin(2.0 * PI * 600.0 * i / sr)).toFloat() })
        processor.processPcm16InPlace(loud)
        val (_, loudPeak) = decodeRmsAndPeak(loud)
        assertTrue("Expected soft-limited peak < 0.995, got $loudPeak", loudPeak < 0.995f)

        // Pure silence on a fresh/reset processor remains exact zero
        processor.reset()
        val zero = ByteArray(chunkSamples * 2)
        processor.processPcm16InPlace(zero)
        val (zeroRms, _) = decodeRmsAndPeak(zero)
        assertTrue("Expected silence RMS == 0, got $zeroRms", zeroRms == 0f)
    }
}
