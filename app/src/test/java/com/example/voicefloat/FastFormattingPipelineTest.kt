package com.example.voicefloat

import com.example.voicefloat.format.AppTone
import com.example.voicefloat.format.CollectedTextContext
import com.example.voicefloat.format.FormatStreamHandle
import com.example.voicefloat.format.GeminiPostFormatter
import com.example.voicefloat.format.LocalTextPreprocessor
import com.example.voicefloat.format.PromptMode
import com.example.voicefloat.format.PromptTemplates
import com.example.voicefloat.format.ReplacementPreset
import com.example.voicefloat.format.SentencePrefetchPipeline
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class FastFormattingPipelineTest {

    @Test
    fun localPreprocessorStripsObviousFillersPreservesMeaningAndAppliesFixedRules() {
        assertEquals(
            "明日の会議は10時からです。",
            LocalTextPreprocessor.stripObviousFillers("えーと、あのー、明日の会議は10時からです。")
        )
        assertEquals(
            "あの人の件ですが、しかし、まあまあ大丈夫です。",
            LocalTextPreprocessor.stripObviousFillers("えっと、あの人の件ですが、しかし、まあまあ大丈夫です。")
        )
        assertEquals(
            "でも、その件は確認します。",
            LocalTextPreprocessor.stripObviousFillers("えー、でも、その件は確認します。")
        )

        val preprocessed = LocalTextPreprocessor.preprocessForLlm(
            rawText = "えーと、ぎじろくをぴーでぃーえふで送ります。",
            enableFixedReplacements = true,
            fixedReplacementRules = ReplacementPreset.BUSINESS.rulesText
        )
        assertEquals("議事録をPDFで送ります。", preprocessed)
    }

    @Test
    fun sentenceBoundaryExtractionHandlesPunctuationAndLongClauses() {
        // Trigger 1: Sentence punctuation (including closing brackets)
        val punct = SentencePrefetchPipeline.extractImmediateBoundaries(
            "おはようございます。来週の予定は「大丈夫です。」と連絡がありました！続きの途中"
        )
        assertEquals(
            listOf(
                "おはようございます。",
                "来週の予定は「大丈夫です。」",
                "と連絡がありました！"
            ),
            punct
        )

        // Trigger 3: Long clause (45+ chars without period, split after last comma in range)
        val longClause =
            "明日の午前中に取引先へ訪問する予定なのですが、資料の準備がまだ完了しておらず午後に変更するかもしれません"
        val clauseSplit = SentencePrefetchPipeline.extractImmediateBoundaries(longClause)
        assertEquals(1, clauseSplit.size)
        assertTrue(clauseSplit[0].endsWith("、"))
        assertTrue(clauseSplit[0].length in 18..60)
    }

    @Test
    fun sentencePipelineSilenceTriggerAndOrderedPrefetchWithConcurrencyLimit() {
        val ctx = CollectedTextContext(
            appTone = AppTone.BUSINESS,
            precedingText = "お世話になっております。",
            customDictionary = listOf("議事録")
        )
        val receivedContexts = mutableListOf<String>()
        val pendingCompleters = mutableListOf<Pair<String, (String) -> Unit>>()
        val currentInFlight = AtomicInteger(0)
        val maxObservedInFlight = AtomicInteger(0)

        val pipeline = SentencePrefetchPipeline(
            context = ctx,
            enableFixedReplacements = true,
            fixedReplacementRules = ReplacementPreset.BUSINESS.rulesText,
            maxConcurrentRequests = 2,
            formatter = SentencePrefetchPipeline.ChunkFormatter { chunk, trailingCtx, onComplete, _ ->
                val active = currentInFlight.incrementAndGet()
                maxObservedInFlight.accumulateAndGet(active, ::maxOf)
                receivedContexts.add(trailingCtx)
                pendingCompleters.add(chunk to { result ->
                    currentInFlight.decrementAndGet()
                    onComplete(result)
                })
                FormatStreamHandle()
            }
        )

        // Feed 3 punctuated sentences in one go — concurrency must stay capped at 2!
        pipeline.onPartialTranscript(
            "えーと、おはようございます。ぎじろくを送ります。確認お願いします。最後の一文",
            nowMs = 1_000L
        )
        assertEquals(3, pipeline.dispatchedChunkCount())
        assertEquals(2, maxObservedInFlight.get())
        assertEquals(2, pendingCompleters.size)
        assertEquals("お世話になっております。", receivedContexts[0])
        assertTrue(receivedContexts[1].length <= 20)
        assertTrue(receivedContexts[1].contains("おはようございます"))

        // Complete chunk #0 -> chunk #2 should dispatch immediately
        pendingCompleters[0].second("おはようございます。")
        assertEquals(3, pendingCompleters.size)
        assertTrue(maxObservedInFlight.get() <= 2)

        // Silence trigger before 700ms should NOT flush
        assertFalse(pipeline.onSilenceCheck(nowMs = 1_500L))

        // Voice energy resets silence wait
        pipeline.onAudioEnergy(rms = 0.05f, nowMs = 1_600L)
        assertFalse(pipeline.onSilenceCheck(nowMs = 2_000L))

        // After 700ms of true silence, pending tail is flushed if >= 6 chars (here "最後の一文" is 5 chars -> stays as tail!)
        assertFalse(pipeline.onSilenceCheck(nowMs = 2_500L))

        // Finalize while chunk #1 and #2 are still in flight -> callback waits only for matched prefix
        var planResult: SentencePrefetchPipeline.FinalizePlan? = null
        pipeline.finalizeWithFinalTranscript(
            "えーと、おはようございます。ぎじろくを送ります。確認お願いします。最後の一文です"
        ) { plan ->
            planResult = plan
        }
        assertNull(planResult)

        // Complete remaining chunks out of order (#2 before #1) — final list must stay ordered!
        pendingCompleters[2].second("確認をお願いいたします。")
        assertNull(planResult)
        pendingCompleters[1].second("議事録をお送りします。")

        assertEquals(
            listOf("おはようございます。", "議事録をお送りします。", "確認をお願いいたします。"),
            planResult?.prefetchedFormattedChunks
        )
        assertEquals("最後の一文です", planResult?.remainingTailRaw)
        assertEquals("確認をお願いいたします。", planResult?.trailingContextForTail)
    }

    @Test
    fun sentencePipelineSilenceFlushesLongPendingAndErrorsFallbackSafely() {
        val pipeline = SentencePrefetchPipeline(
            context = CollectedTextContext.EMPTY,
            enableFixedReplacements = false,
            fixedReplacementRules = "",
            formatter = SentencePrefetchPipeline.ChunkFormatter { _, _, _, onError ->
                onError("network offline")
                FormatStreamHandle()
            }
        )

        pipeline.onPartialTranscript("明日の打ち合わせの件ですが", nowMs = 1_000L)
        assertEquals(0, pipeline.dispatchedChunkCount())
        assertTrue(pipeline.onSilenceCheck(nowMs = 1_750L))
        assertEquals(1, pipeline.dispatchedChunkCount())

        var planResult: SentencePrefetchPipeline.FinalizePlan? = null
        pipeline.finalizeWithFinalTranscript("明日の打ち合わせの件ですが午後からにします") { plan ->
            planResult = plan
        }
        // On error, chunk safely falls back to preprocessed raw text instead of dropping text
        assertEquals(listOf("明日の打ち合わせの件ですが"), planResult?.prefetchedFormattedChunks)
        assertEquals("午後からにします", planResult?.remainingTailRaw)
    }

    @Test
    fun sentencePipelineAlignmentHandlesDivergentAsrAndCancellation() {
        val aligned = SentencePrefetchPipeline.alignPrefetchedPrefix(
            rawSegments = listOf("おはようございます。"),
            finalRawText = "まったく別の認識結果に変わりました"
        )
        assertEquals(0, aligned.matchedChunkCount)
        assertEquals("まったく別の認識結果に変わりました", aligned.remainingTail)

        // Cancellation cancels all active handles and prevents callback invocation
        val handles = mutableListOf<FormatStreamHandle>()
        val pipeline = SentencePrefetchPipeline(
            context = CollectedTextContext.EMPTY,
            enableFixedReplacements = false,
            fixedReplacementRules = "",
            formatter = SentencePrefetchPipeline.ChunkFormatter { _, _, _, _ ->
                FormatStreamHandle().also { handles.add(it) }
            }
        )
        pipeline.onPartialTranscript("テストの文章です。", nowMs = 100L)
        assertEquals(1, handles.size)
        pipeline.cancel()
        assertTrue(handles[0].isCanceled())
    }

    @Test
    fun promptChunkInstructionClipsContextAndThinkingConfigMatchesModels() {
        val longPrev = "あいうえおかきくけこさしすせそたちつてとなにぬねのはひふへほ"
        val instruction = PromptTemplates.buildSentenceChunkInstruction(
            context = CollectedTextContext(appTone = AppTone.CHAT),
            trailingContext = longPrev
        )
        assertTrue(instruction.contains("トーン=CHAT"))
        assertTrue(instruction.contains(longPrev.takeLast(20)))
        assertFalse(instruction.contains(longPrev))

        assertEquals("thinkingBudget" to 0, GeminiPostFormatter.resolveThinkingConfigEntry("gemini-2.5-flash"))
        assertEquals("thinkingBudget" to 0, GeminiPostFormatter.resolveThinkingConfigEntry("gemini-2.5-flash-lite"))
        assertEquals("thinkingLevel" to "MINIMAL", GeminiPostFormatter.resolveThinkingConfigEntry("gemini-3.5-flash-lite"))
        assertNull(GeminiPostFormatter.resolveThinkingConfigEntry("gemini-1.5-flash"))
        assertTrue(Prefs.DEFAULT_ENABLE_FAST_STREAMING_FORMAT)
        assertFalse(Prefs.DEFAULT_ENABLE_REALTIME_LIVE_COMMIT)
    }

    @Test
    fun liveOrderedCommitEmitsInStrictOrderAndAvoidsDuplicationOnFinalize() {
        val liveEmitted = mutableListOf<Pair<Int, String>>()
        val completers = mutableListOf<(String) -> Unit>()

        val pipeline = SentencePrefetchPipeline(
            context = CollectedTextContext.EMPTY,
            enableFixedReplacements = false,
            fixedReplacementRules = "",
            maxConcurrentRequests = 2,
            formatter = SentencePrefetchPipeline.ChunkFormatter { _, _, onComplete, _ ->
                completers.add(onComplete)
                FormatStreamHandle()
            },
            onOrderedChunkReady = { idx, text ->
                liveEmitted.add(idx to text)
            }
        )

        // Haas breath-pause path: forceFlushBoundary=true dispatches immediately even without period
        pipeline.onPartialTranscript("一文目の発話です", nowMs = 1_000L, forceFlushBoundary = true)
        pipeline.onPartialTranscript("一文目の発話です二文目の発話です", nowMs = 3_000L, forceFlushBoundary = true)
        assertEquals(2, completers.size)
        assertTrue(liveEmitted.isEmpty())

        // Chunk #1 completes BEFORE chunk #0 -> must NOT emit out of order!
        completers[1]("二文目の発話です。")
        assertTrue(liveEmitted.isEmpty())

        // Once chunk #0 completes -> BOTH #0 and #1 emit in strict order (0, then 1)!
        completers[0]("一文目の発話です。")
        assertEquals(
            listOf(0 to "一文目の発話です。", 1 to "二文目の発話です。"),
            liveEmitted
        )

        // Finalize with full transcript -> prefetchedFormattedChunks MUST be empty (zero duplication!)
        var planResult: SentencePrefetchPipeline.FinalizePlan? = null
        pipeline.finalizeWithFinalTranscript("一文目の発話です二文目の発話です最後の三文目") { plan ->
            planResult = plan
        }
        assertTrue(planResult!!.prefetchedFormattedChunks.isEmpty())
        assertEquals("最後の三文目", planResult!!.remainingTailRaw)
        assertEquals("二文目の発話です。", planResult!!.trailingContextForTail)
    }

    @Test
    fun smartBypassSkipsLlmOnlyForAlreadyCleanShortUtterances() {
        val chatCtx = CollectedTextContext(appTone = AppTone.CHAT)
        val bizCtx = CollectedTextContext(appTone = AppTone.BUSINESS)
        val editCtx = CollectedTextContext(selectedText = "明日行きます")

        // Clean short/medium chat utterances bypass LLM (0ms local commit!)
        assertFalse(
            LocalTextPreprocessor.needsLlmFormattingAfterPreprocess(
                preprocessedText = "明日は大丈夫ですか？",
                rawText = "えーと、明日は大丈夫ですか。",
                context = chatCtx
            )
        )
        assertFalse(
            LocalTextPreprocessor.needsLlmFormattingAfterPreprocess(
                preprocessedText = "それ楽しいよね（笑）",
                rawText = "それ楽しいよね。かっこわらい",
                context = chatCtx
            )
        )
        // Spoken 「スペース」 resolved locally to full-width space 「　」 + everyday words 「まず」「思いやり」「駐車スペース」 bypass LLM (0ms!)
        assertFalse(
            LocalTextPreprocessor.needsLlmFormattingAfterPreprocess(
                preprocessedText = LocalTextPreprocessor.preprocessForLlm(
                    rawText = "田中太郎スペース自宅訪問。",
                    enableFixedReplacements = false,
                    fixedReplacementRules = ""
                ),
                rawText = "田中太郎スペース自宅訪問。",
                context = chatCtx
            )
        )
        assertFalse(
            LocalTextPreprocessor.needsLlmFormattingAfterPreprocess(
                preprocessedText = "まず確認します。",
                rawText = "まず確認します。",
                context = chatCtx
            )
        )
        assertFalse(
            LocalTextPreprocessor.needsLlmFormattingAfterPreprocess(
                preprocessedText = "思いやりが大切です。",
                rawText = "思いやりが大切です。",
                context = chatCtx
            )
        )
        assertFalse(
            LocalTextPreprocessor.needsLlmFormattingAfterPreprocess(
                preprocessedText = "駐車スペースが空いています。",
                rawText = "駐車スペースが空いています。",
                context = chatCtx
            )
        )

        // Self-correction, lists, business email, long text, and edit mode MUST still invoke Gemini
        assertTrue(
            LocalTextPreprocessor.needsLlmFormattingAfterPreprocess(
                preprocessedText = "明日の14時、いや15時に行きます",
                rawText = "明日の14時、あ、いや15時に行きます",
                context = chatCtx
            )
        )
        assertTrue(
            LocalTextPreprocessor.needsLlmFormattingAfterPreprocess(
                preprocessedText = "1つ目は資料、2つ目は日程です。",
                rawText = "1つ目は資料、2つ目は日程です。",
                context = chatCtx
            )
        )
        assertTrue(
            LocalTextPreprocessor.needsLlmFormattingAfterPreprocess(
                preprocessedText = "了解しました。",
                rawText = "了解しました。",
                context = bizCtx
            )
        )
        assertTrue(
            LocalTextPreprocessor.needsLlmFormattingAfterPreprocess(
                preprocessedText = "もっと丁寧に",
                rawText = "もっと丁寧に",
                context = editCtx
            )
        )
        // Cleanly punctuated medium-long chat utterance (<=90 chars, no unpunctuated run >40) bypasses LLM!
        assertFalse(
            LocalTextPreprocessor.needsLlmFormattingAfterPreprocess(
                preprocessedText = "明日の会議の資料について確認したいのですが、午前中に共有していただけますでしょうか？",
                rawText = "明日の会議の資料について確認したいのですが、午前中に共有していただけますでしょうか？",
                context = chatCtx
            )
        )
        // Unpunctuated wall of text (>35 chars without punctuation) MUST still invoke Gemini
        assertTrue(
            LocalTextPreprocessor.needsLlmFormattingAfterPreprocess(
                preprocessedText = "明日の会議の資料について確認したいのですが午前中に共有していただけますでしょうかよろしくお願いします",
                rawText = "明日の会議の資料について確認したいのですが午前中に共有していただけますでしょうかよろしくお願いします",
                context = chatCtx
            )
        )
        // Very long monologue (>90 chars even with punctuation) MUST still invoke Gemini
        assertTrue(
            LocalTextPreprocessor.needsLlmFormattingAfterPreprocess(
                preprocessedText = "おはようございます。明日の会議の資料について確認したいのですが、午前中に共有していただけますでしょうか？午後は別の打ち合わせがあるため、早めに見られると助かります。よろしくお願いいたします。",
                rawText = "おはようございます。明日の会議の資料について確認したいのですが、午前中に共有していただけますでしょうか？午後は別の打ち合わせがあるため、早めに見られると助かります。よろしくお願いいたします。",
                context = chatCtx
            )
        )
    }

    @Test
    fun restoreIntentionalFullWidthSpacesPreventsLlmCommaReplacement() {
        // LLM normalized intentional full-width space 「　」 to 「、」, half-width space, or deleted it
        assertEquals(
            "山田花子　自宅訪問。",
            LocalTextPreprocessor.restoreIntentionalFullWidthSpaces(
                preprocessedInput = "山田花子　自宅訪問",
                formattedOutput = "山田花子、自宅訪問。"
            )
        )
        assertEquals(
            "山田花子　自宅訪問",
            LocalTextPreprocessor.restoreIntentionalFullWidthSpaces(
                preprocessedInput = "山田花子　自宅訪問",
                formattedOutput = "山田花子 自宅訪問"
            )
        )
        assertEquals(
            "山田花子　自宅訪問",
            LocalTextPreprocessor.restoreIntentionalFullWidthSpaces(
                preprocessedInput = "山田花子　自宅訪問",
                formattedOutput = "山田花子自宅訪問"
            )
        )
        // Multiple chained full-width spaces
        assertEquals(
            "A　B　C",
            LocalTextPreprocessor.restoreIntentionalFullWidthSpaces(
                preprocessedInput = "A　B　C",
                formattedOutput = "A、B、C"
            )
        )
        // Already-preserved full-width space and normal commas without input 「　」 stay untouched
        assertEquals(
            "山田花子　自宅訪問。",
            LocalTextPreprocessor.restoreIntentionalFullWidthSpaces(
                preprocessedInput = "山田花子　自宅訪問",
                formattedOutput = "山田花子　自宅訪問。"
            )
        )
        assertEquals(
            "明日の午後、自宅訪問します。",
            LocalTextPreprocessor.restoreIntentionalFullWidthSpaces(
                preprocessedInput = "明日の午後自宅訪問します",
                formattedOutput = "明日の午後、自宅訪問します。"
            )
        )
        // Prompt templates explicitly instruct Gemini to preserve 「　」
        val stdPrompt = PromptTemplates.buildSystemInstruction(PromptMode.STANDARD, CollectedTextContext.EMPTY)
        val lightPrompt = PromptTemplates.buildSystemInstruction(PromptMode.LIGHT, CollectedTextContext.EMPTY)
        assertTrue(stdPrompt.contains("全角スペース"))
        assertTrue(lightPrompt.contains("全角スペース"))
    }

    @Test
    fun finalizeDispatchesTailInParallelWhenPrefixChunkStillInFlight() {
        val dispatchedInputs = mutableListOf<String>()
        val completers = mutableListOf<(String) -> Unit>()

        val pipeline = SentencePrefetchPipeline(
            context = CollectedTextContext.EMPTY,
            enableFixedReplacements = false,
            fixedReplacementRules = "",
            maxConcurrentRequests = 2,
            formatter = SentencePrefetchPipeline.ChunkFormatter { chunk, _, onComplete, _ ->
                dispatchedInputs.add(chunk)
                completers.add(onComplete)
                FormatStreamHandle()
            }
        )

        // Mid-speech pause dispatches chunk #0 (still in-flight when user stops shortly after!)
        pipeline.onPartialTranscript("前半の長い文章です。", nowMs = 1_000L, forceFlushBoundary = true)
        assertEquals(listOf("前半の長い文章です。"), dispatchedInputs)

        // User stops while chunk #0 is still in-flight -> tail MUST dispatch immediately in parallel!
        var planResult: SentencePrefetchPipeline.FinalizePlan? = null
        pipeline.finalizeWithFinalTranscript(
            finalRawText = "前半の長い文章です。よろしく",
            prefetchTailInParallel = true
        ) { plan ->
            planResult = plan
        }
        assertEquals(listOf("前半の長い文章です。", "よろしく"), dispatchedInputs)
        assertNull(planResult)

        // Tail (#1) finishes BEFORE slower prefix (#0) -> must still wait for #0 to preserve order
        completers[1]("よろしくお願いします。")
        assertNull(planResult)

        // Prefix (#0) finishes -> both chunks delivered in strict order with zero extra tail wait!
        completers[0]("前半の長い文章です。")
        assertEquals(
            listOf("前半の長い文章です。", "よろしくお願いします。"),
            planResult!!.prefetchedFormattedChunks
        )
        assertEquals("", planResult!!.remainingTailRaw)
    }

    @Test
    fun preservesConversationalInterjectionsAndEmpatheticRepetitions() {
        assertEquals(
            "ああ、ああ、なるほど。",
            LocalTextPreprocessor.stripObviousFillers("ああ、ああ、なるほど。")
        )
        assertEquals(
            "あー、なるほど。",
            LocalTextPreprocessor.stripObviousFillers("あー、なるほど。")
        )
        assertEquals(
            "うん、うん、わかったよ。",
            LocalTextPreprocessor.stripObviousFillers("うん、うん、わかったよ。")
        )
        assertEquals(
            "えっ、本当？",
            LocalTextPreprocessor.stripObviousFillers("えっ、本当？")
        )
        val stdPrompt = PromptTemplates.buildSystemInstruction(PromptMode.STANDARD, CollectedTextContext.EMPTY)
        val lightPrompt = PromptTemplates.buildSystemInstruction(PromptMode.LIGHT, CollectedTextContext.EMPTY)
        assertTrue(stdPrompt.contains("うん、うん"))
        assertTrue(stdPrompt.contains("絶対に削除・省略しない"))
        assertTrue(lightPrompt.contains("絶対に削除・省略しない"))
    }
}
