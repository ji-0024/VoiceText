package com.example.voicefloat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

class HaasComponentsTest {

    @Test
    fun tokenizerDecodesSentencePieceWordMarksByteTokensAndPunctuation() {
        val vocab = listOf(
            "<s>",
            "▁おはよう",
            "ございます",
            "▁",
            "。",
            "<0xE7>",
            "<0x94>",
            "<0xB0>",
            "<0xE4>",
            "<0xB8>",
            "<0xAD>",
            "さん",
            "</s>"
        )
        val tokenizer = HaasTokenizer(
            pieces = vocab,
            punctuation = setOf('。', '、', '?', '!'),
            controlPieces = setOf("<s>", "</s>", "<pad>")
        )
        val decoded = tokenizer.decode(listOf(0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12))
        // Space before Japanese period is stripped per NeMo/Haas detokenize rules,
        // UTF-8 byte sequence <0xE7><0x94><0xB0><0xE4><0xB8><0xAD> decodes to "田中".
        assertEquals("おはようございます。田中さん", decoded)
    }

    @Test
    fun melFrontendComputesNormalizedLogMelWithExpectedDimensions() {
        val nFft = 512
        val hop = 160
        val nMels = 128
        val nBins = nFft / 2 + 1
        val config = HaasMelFrontend.MelConfig(
            nFft = nFft,
            hop = hop,
            preemph = 0.97f,
            logGuard = 5.9604645e-8f,
            stdEps = 1e-5f,
            nMels = nMels
        )
        val window = FloatArray(400) { i ->
            (0.5 - 0.5 * kotlin.math.cos(2.0 * PI * i / 399.0)).toFloat()
        }
        val filterbank = FloatArray(nMels * nBins)
        for (m in 0 until nMels) {
            val bin = (m * 2).coerceAtMost(nBins - 1)
            filterbank[m * nBins + bin] = 1.0f
        }
        val frontend = HaasMelFrontend(config, window, filterbank)

        // 0.5 seconds of 440Hz sine wave at 16kHz -> 8000 samples -> 50 frames
        val audio = FloatArray(8000) { i ->
            (0.4 * sin(2.0 * PI * 440.0 * i / 16000.0)).toFloat()
        }
        val mel = frontend.compute(audio)
        assertEquals(nMels, mel.nMels)
        assertEquals(50, mel.frames)
        assertEquals(nMels * 50, mel.data.size)

        // Verify zero NaN/Inf and near-zero mean per feature after normalization
        for (v in mel.data) {
            assertTrue("Expected finite mel value, got $v", v.isFinite())
        }
        var rowMean = 0.0
        for (f in 0 until mel.frames) {
            rowMean += mel.data[7 * mel.frames + f]
        }
        rowMean /= mel.frames
        assertTrue("Expected normalized row mean near 0, got $rowMean", abs(rowMean) < 1e-4)
    }

    @Test
    fun streamingMasksUseFastPathForDefaultLowLatency056sAndBuildConvMaskWhenRightSmall() {
        // Default 0.56s: chunk=1, right=6, convRightPad=4 -> right >= convRightPad -> convMask is null (fast path)
        val fastMasks = HaasOnnxEngine.buildStreamingMasks(
            tEnc = 10,
            left = 70,
            chunk = 1,
            right = 6,
            offset = 3,
            convRightPad = 4
        )
        assertEquals(10 * 10, fastMasks.attnMask.size)
        assertNull(fastMasks.convMask)
        // Frame 0 can attend up to cStart(0) + 1 - 1 + 6 = 6, blocked at 7
        assertEquals(0.0f, fastMasks.attnMask[0 * 10 + 6], 0.0f)
        assertEquals(-1e9f, fastMasks.attnMask[0 * 10 + 7], 0.0f)

        // Ultra-low right=1 < convRightPad=4 -> convMask must be populated
        val fullMasks = HaasOnnxEngine.buildStreamingMasks(
            tEnc = 8,
            left = 70,
            chunk = 2,
            right = 1,
            offset = 1,
            convRightPad = 4
        )
        assertNotNull(fullMasks.convMask)
        assertEquals(4 * 8, fullMasks.convMask!!.size)
        // For t=0, rem=1, floorDiv(0 - 1, 2) = -1 -> cStart = -1, end = -1 + 2 - 1 + 1 = 1
        // Therefore frame 0 can attend to j=0,1 and is blocked at j=2
        assertEquals(0.0f, fullMasks.attnMask[0 * 8 + 1], 0.0f)
        assertEquals(-1e9f, fullMasks.attnMask[0 * 8 + 2], 0.0f)
    }

    @Test
    fun trimOuterSilenceShrinksDeadMarginsWhilePreservingSpeechPadding() {
        val sr = 16000
        // 1.0s silence + 0.5s speech + 1.0s silence = 2.5s (40000 samples)
        val audio = FloatArray(sr * 5 / 2)
        for (i in sr until (sr * 3 / 2)) {
            audio[i] = (0.3 * sin(2.0 * PI * 440.0 * i / sr)).toFloat()
        }
        val trimmed = HaasOnnxEngine.trimOuterSilence(audio, sr)
        // Speech is 0.5s + 0.18s lead + 0.22s trail pad = ~0.90s (~14400 samples), well below original 40000
        assertTrue("Expected trimmed length < 20000, got ${trimmed.size}", trimmed.size < 20000)
        assertTrue("Expected trimmed length >= 8000, got ${trimmed.size}", trimmed.size >= 8000)

        // Realistic room ambient hum (0.008 RMS) + isolated 20ms finger-tap click at t=0 + 0.6s speech (0.14 RMS)
        val noisy = FloatArray(sr * 4) { i ->
            (0.011 * sin(2.0 * PI * 120.0 * i / sr)).toFloat()
        }
        // Single 20ms tap click at start
        for (i in 0 until (sr * 20 / 1000)) {
            noisy[i] = (0.025 * sin(2.0 * PI * 500.0 * i / sr)).toFloat()
        }
        // Real speech from 1.8s to 2.4s
        for (i in (sr * 18 / 10) until (sr * 24 / 10)) {
            noisy[i] = (0.20 * sin(2.0 * PI * 440.0 * i / sr)).toFloat()
        }
        val trimmedNoisy = HaasOnnxEngine.trimOuterSilence(noisy, sr, whisperMode = false)
        assertTrue("Expected noisy 4s clip trimmed below 2.2s, got ${trimmedNoisy.size}", trimmedNoisy.size < sr * 22 / 10)
        assertTrue("Expected speech preserved (>= 0.6s), got ${trimmedNoisy.size}", trimmedNoisy.size >= sr * 6 / 10)

        // Regression: loud first half (0.55 amplitude) + quieter second half (0.04 amplitude = ~0.028 RMS)
        // must NEVER clip the quieter second half!
        val loudThenQuiet = FloatArray(sr * 6) { i ->
            (0.005 * sin(2.0 * PI * 120.0 * i / sr)).toFloat()
        }
        // Loud speech 0.5s..1.5s
        for (i in (sr * 5 / 10) until (sr * 15 / 10)) {
            loudThenQuiet[i] = (0.55 * sin(2.0 * PI * 440.0 * i / sr)).toFloat()
        }
        // Quieter conversational speech 3.5s..5.5s (amplitude 0.04 -> RMS 0.028)
        for (i in (sr * 35 / 10) until (sr * 55 / 10)) {
            loudThenQuiet[i] = (0.04 * sin(2.0 * PI * 440.0 * i / sr)).toFloat()
        }
        val preserved = HaasOnnxEngine.trimOuterSilence(loudThenQuiet, sr, whisperMode = false)
        // Must keep from ~0.3s through ~5.85s (>= 5.0s = 80000 samples)!
        assertTrue(
            "Quieter second half was clipped! Expected >= 80000 samples, got ${preserved.size}",
            preserved.size >= sr * 5
        )
    }

    @Test
    fun appContextClassifierAndPostFormatPayloadMatchSpec() {
        assertEquals(
            AppContextClassifier.Category.MAIL,
            AppContextClassifier.classify("com.google.android.gm").category
        )
        assertEquals(
            AppContextClassifier.Category.MESSAGE,
            AppContextClassifier.classify("jp.naver.line.android").category
        )
        assertEquals(
            AppContextClassifier.Category.AI_NOTE_SEARCH,
            AppContextClassifier.classify("com.openai.chatgpt").category
        )

        val editCtx = LiveTranscribeClient.FormatContext(
            appCategoryLabel = "メール（Gmail）",
            textBeforeCursor = "お世話になっております。",
            selectedText = "明日行きます"
        )
        val payload = LiveTranscribeClient.buildPostFormatUserInput(
            customDictionary = listOf("山田", "田中"),
            rawText = "もっと丁寧に",
            formatContext = editCtx
        )
        assertTrue(payload.contains("[対象アプリ]\nメール（Gmail）"))
        assertTrue(payload.contains("[ユーザー辞書]\n山田, 田中"))
        assertTrue(payload.contains("[直前のテキスト]\nお世話になっております。"))
        assertTrue(payload.contains("[選択テキスト]\n明日行きます"))
        assertTrue(payload.contains("[書き換え指示]\nもっと丁寧に"))
    }

    @Test
    fun voiceprintNormalizationEnforcesUnitNormAndRejectsInvalidVectors() {
        val raw = FloatArray(HaasVoiceprintManager.EMBEDDING_DIM) { i -> ((i % 7) - 3).toFloat() }
        val normalized = HaasVoiceprintManager.normalizeUnitVector(raw)
        assertNotNull(normalized)
        var sumSq = 0.0
        for (v in normalized!!) sumSq += v.toDouble() * v.toDouble()
        assertTrue("Expected unit norm ~1.0, got ${kotlin.math.sqrt(sumSq)}", abs(kotlin.math.sqrt(sumSq) - 1.0) < 1e-4)

        // Wrong length or zero/NaN vector must return null
        assertNull(HaasVoiceprintManager.normalizeUnitVector(FloatArray(10) { 1f }))
        assertNull(HaasVoiceprintManager.normalizeUnitVector(FloatArray(HaasVoiceprintManager.EMBEDDING_DIM)))
        val withNaN = raw.copyOf().also { it[0] = Float.NaN }
        assertNull(HaasVoiceprintManager.normalizeUnitVector(withNaN))
    }

    @Test
    fun pauseVadDetectsNaturalBreathPauseInNoisyRoomWithInhaleGlitch() {
        val chunkSamples = 1600 // 100ms at 16kHz
        val session = HaasOnnxEngine.ActiveStreamSession(
            gen = 1L,
            batchMode = true,
            enablePauseChunking = true,
            requestedChunk = 1,
            requestedRight = 6,
            requestedMode = "punctuated",
            speakerEmbedding = null,
            speakerWeight = 0f,
            onPartial = {},
            onFinal = {},
            onError = {}
        )

        // 2.2s of speech (RMS ~0.16) in a noisy room (ambient pause RMS ~0.024, above old 0.014 fixed threshold)
        repeat(22) {
            val flushed = session.updatePauseVadAndShouldFlush(chunkSamples, 0.16f, 0.012f)
            assertEquals(false, flushed)
        }
        // Natural 0.60s breath pause (0.024 ambient) WITH a single 100ms breath inhale (0.050) in the middle
        val pausePattern = floatArrayOf(0.024f, 0.023f, 0.050f, 0.024f, 0.022f, 0.023f)
        var triggered = false
        for (rms in pausePattern) {
            if (session.updatePauseVadAndShouldFlush(chunkSamples, rms, 0.012f)) {
                triggered = true
            }
        }
        assertTrue("Expected adaptive breath-pause VAD to flush during 0.6s noisy pause", triggered)
    }

    @Test
    fun voiceprintCosineSimilarityAndSpeakerGateWindowSelectionWorkAccurately() {
        val v1 = HaasVoiceprintManager.normalizeUnitVector(
            FloatArray(HaasVoiceprintManager.EMBEDDING_DIM) { i -> if (i % 2 == 0) 1f else 0f }
        )!!
        val vOrth = HaasVoiceprintManager.normalizeUnitVector(
            FloatArray(HaasVoiceprintManager.EMBEDDING_DIM) { i -> if (i % 2 == 1) 1f else 0f }
        )!!
        val vOpp = FloatArray(v1.size) { i -> -v1[i] }

        assertTrue(abs(HaasVoiceprintManager.cosineSimilarity(v1, v1) - 1.0f) < 1e-4f)
        assertTrue(abs(HaasVoiceprintManager.cosineSimilarity(v1, vOrth)) < 1e-4f)
        assertTrue(abs(HaasVoiceprintManager.cosineSimilarity(v1, vOpp) + 1.0f) < 1e-4f)

        // Short audio (<= 2.4s) -> single window covering entire clip
        val shortClip = FloatArray(16_000 * 2) { 0.1f }
        val shortWins = HaasOnnxEngine.selectSpeakerGateWindows(shortClip, 16_000)
        assertEquals(1, shortWins.size)
        assertEquals(shortClip.size, shortWins[0].size)

        // Longer audio (8s) -> two non-overlapping 1.6s windows (start & end)
        val longClip = FloatArray(16_000 * 8) { i -> if (i < 16_000 * 4) 0.1f else 0.2f }
        val longWins = HaasOnnxEngine.selectSpeakerGateWindows(longClip, 16_000)
        assertEquals(2, longWins.size)
        assertEquals(16_000 * 16 / 10, longWins[0].size)
        assertEquals(16_000 * 16 / 10, longWins[1].size)
        assertEquals(0.1f, longWins[0][0], 1e-5f)
        assertEquals(0.2f, longWins[1][0], 1e-5f)
    }
}
