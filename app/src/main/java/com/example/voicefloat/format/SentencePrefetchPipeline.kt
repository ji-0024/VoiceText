package com.example.voicefloat.format

import java.util.concurrent.atomic.AtomicBoolean

/**
 * Mid-speech sentence-boundary prefetch formatting pipeline.
 *
 * While the user is speaking a long utterance (100-300+ chars), detects natural sentence
 * boundaries and prefetches Layer 2 AI formatting in an ordered queue (concurrency <= 2),
 * passing ONLY the last 10-20 chars of the previous sentence as read-only tone context.
 *
 * When recording ends, already-formatted prefix sentences are ready immediately (0ms wait)
 * and only the final remaining sentence is streamed via SSE + `setComposingText`.
 */
class SentencePrefetchPipeline(
    private val context: CollectedTextContext,
    private val enableFixedReplacements: Boolean,
    private val fixedReplacementRules: String,
    private val formatter: ChunkFormatter,
    private val maxConcurrentRequests: Int = DEFAULT_MAX_CONCURRENT,
    private val onOrderedChunkReady: ((chunkIndex: Int, formattedChunk: String) -> Unit)? = null
) {

    fun interface ChunkFormatter {
        fun formatChunk(
            preprocessedChunk: String,
            trailingContext: String,
            onComplete: (String) -> Unit,
            onError: (String) -> Unit
        ): FormatStreamHandle
    }

    data class FinalizePlan(
        val prefetchedFormattedChunks: List<String>,
        val remainingTailRaw: String,
        val trailingContextForTail: String
    )

    internal data class PrefixAlignment(
        val matchedChunkCount: Int,
        val remainingTail: String
    )

    private enum class ChunkState {
        QUEUED,
        IN_FLIGHT,
        DONE
    }

    private class ChunkEntry(
        val index: Int,
        val rawSegment: String,
        val preprocessedSegment: String,
        var state: ChunkState = ChunkState.QUEUED,
        var formattedText: String? = null,
        var handle: FormatStreamHandle? = null
    )

    private val lock = Any()
    private val canceled = AtomicBoolean(false)
    private val chunks = mutableListOf<ChunkEntry>()

    private var dispatchedRawLength: Int = 0
    private var latestPartialText: String = ""
    private var lastPartialChangedMs: Long = 0L
    private var lastVoiceActivityMs: Long = 0L
    private var inFlightCount: Int = 0
    private var nextEmitIndex: Int = 0
    private var finalized = false

    private var waitingMatchedCount: Int = 0
    private var waitingRemainingTail: String = ""
    private var waitingCallback: ((FinalizePlan) -> Unit)? = null

    /**
     * Records microphone voice activity (PCM RMS above speech floor) to prevent
     * premature silence splitting while the user is actively speaking.
     */
    fun onAudioEnergy(rms: Float, nowMs: Long) {
        if (canceled.get()) return
        if (rms >= VOICE_ACTIVITY_RMS_THRESHOLD) {
            synchronized(lock) {
                lastVoiceActivityMs = nowMs
            }
        }
    }

    /**
     * Feeds cumulative partial ASR transcript during recording.
     * Extracts any newly completed sentence boundaries (punctuation or long clause)
     * and immediately dispatches them to the background prefetch queue.
     *
     * When `forceFlushBoundary == true` (e.g. Haas silence-pause chunking already cut
     * at a 0.65s breath pause), the entire new pending segment is immediately dispatched
     * without waiting for another punctuation or silence timer.
     */
    fun onPartialTranscript(
        partialRaw: String,
        nowMs: Long,
        forceFlushBoundary: Boolean = false
    ) {
        if (canceled.get()) return
        val toDispatch: List<Pair<ChunkEntry, String>>
        val toEmitNow: List<Pair<Int, String>>
        synchronized(lock) {
            if (canceled.get() || finalized) return
            val trimmed = partialRaw.trimStart()
            if (trimmed == latestPartialText) return

            // If ASR completely replaced earlier text so our dispatched prefix no longer matches,
            // leave existing chunks intact and wait for final alignment without dispatching bogus slices.
            if (dispatchedRawLength > 0 && trimmed.length < dispatchedRawLength) {
                latestPartialText = trimmed
                lastPartialChangedMs = nowMs
                return
            }

            latestPartialText = trimmed
            lastPartialChangedMs = nowMs

            val pending = trimmed.substring(dispatchedRawLength.coerceAtMost(trimmed.length))
            val extracted = if (forceFlushBoundary && pending.trim().isNotEmpty()) {
                listOf(pending)
            } else {
                extractImmediateBoundaries(pending)
            }
            if (extracted.isEmpty()) return

            var consumed = 0
            for (seg in extracted) {
                consumed += seg.length
                enqueueSegmentLocked(seg)
            }
            dispatchedRawLength = (dispatchedRawLength + consumed).coerceAtMost(trimmed.length)
            toEmitNow = drainOrderedReadyLocked()
            toDispatch = collectDispatchableLocked()
        }
        emitOrderedChunks(toEmitNow)
        startDispatches(toDispatch)
    }

    /**
     * Checks Trigger #2 (silence >= 700ms): if the user paused for >= 0.7s with an
     * undispatched pending phrase, flushes it as a prefetch chunk.
     */
    fun onSilenceCheck(nowMs: Long): Boolean {
        if (canceled.get()) return false
        val toDispatch: List<Pair<ChunkEntry, String>>
        val toEmitNow: List<Pair<Int, String>>
        synchronized(lock) {
            if (canceled.get() || finalized) return false
            if (latestPartialText.isEmpty() || lastPartialChangedMs <= 0L) return false
            if (nowMs - lastPartialChangedMs < SILENCE_FLUSH_MS) return false
            if (lastVoiceActivityMs > 0L && nowMs - lastVoiceActivityMs < SILENCE_FLUSH_MS) return false

            val pending = latestPartialText.substring(
                dispatchedRawLength.coerceAtMost(latestPartialText.length)
            )
            if (pending.trim().length < MIN_SILENCE_CHUNK_CHARS) return false

            enqueueSegmentLocked(pending)
            dispatchedRawLength = latestPartialText.length
            toEmitNow = drainOrderedReadyLocked()
            toDispatch = collectDispatchableLocked()
        }
        emitOrderedChunks(toEmitNow)
        startDispatches(toDispatch)
        return true
    }

    /**
     * Called once recording ends with the final ASR transcript.
     * Aligns prefetched prefix chunks against `finalRawText`, cancels any unused chunks,
     * waits only for still-in-flight matched prefix chunks (0ms if already done), and returns
     * a `FinalizePlan` containing only the NOT-YET-LIVE-EMITTED formatted prefix chunks plus
     * the final remaining tail to be streamed via SSE + `setComposingText`.
     */
    fun finalizeWithFinalTranscript(
        finalRawText: String,
        prefetchTailInParallel: Boolean = false,
        onReady: (FinalizePlan) -> Unit
    ) {
        if (canceled.get()) return
        val immediatePlan: FinalizePlan?
        val handlesToCancel = mutableListOf<FormatStreamHandle>()
        val toDispatch: List<Pair<ChunkEntry, String>>

        synchronized(lock) {
            if (canceled.get() || finalized) return
            finalized = true

            val alignment = alignPrefetchedPrefix(chunks.map { it.rawSegment }, finalRawText.trim())
            // Never discard or re-emit chunks that were already live-committed to the field
            val matchedCount = maxOf(alignment.matchedChunkCount, nextEmitIndex).coerceAtMost(chunks.size)

            // Cancel any excess/unmatched chunks so we never waste network calls
            for (i in matchedCount until chunks.size) {
                chunks[i].handle?.let { handlesToCancel.add(it) }
                chunks[i].handle = null
            }
            if (matchedCount < chunks.size) {
                chunks.subList(matchedCount, chunks.size).clear()
            }

            waitingMatchedCount = matchedCount
            waitingRemainingTail = alignment.remainingTail
            waitingCallback = onReady

            if (areMatchedChunksDoneLocked()) {
                immediatePlan = buildPlanLocked()
                waitingCallback = null
                toDispatch = emptyList()
            } else {
                // Prefix chunk(s) are still in-flight on the network: dispatch the final tail
                // immediately in parallel (strictly preserving output order in buildPlanLocked)
                // to eliminate serial prefix + tail double-waiting.
                if (prefetchTailInParallel && alignment.remainingTail.trim().isNotEmpty()) {
                    enqueueSegmentLocked(alignment.remainingTail)
                    waitingMatchedCount = chunks.size
                    waitingRemainingTail = ""
                }
                immediatePlan = null
                toDispatch = collectDispatchableLocked()
            }
        }

        for (h in handlesToCancel) h.cancel()
        startDispatches(toDispatch)
        if (immediatePlan != null && !canceled.get()) {
            onReady(immediatePlan)
        }
    }

    fun cancel() {
        if (!canceled.compareAndSet(false, true)) return
        val handlesToCancel = mutableListOf<FormatStreamHandle>()
        synchronized(lock) {
            waitingCallback = null
            for (c in chunks) {
                c.handle?.let { handlesToCancel.add(it) }
                c.handle = null
            }
            chunks.clear()
            inFlightCount = 0
        }
        for (h in handlesToCancel) {
            h.cancel()
        }
    }

    internal fun isCanceled(): Boolean = canceled.get()

    internal fun dispatchedChunkCount(): Int = synchronized(lock) { chunks.size }

    private fun enqueueSegmentLocked(rawSegment: String) {
        val cleanedRaw = rawSegment.trim()
        if (cleanedRaw.isEmpty()) return
        val preprocessed = LocalTextPreprocessor.preprocessForLlm(
            rawText = cleanedRaw,
            enableFixedReplacements = enableFixedReplacements,
            fixedReplacementRules = fixedReplacementRules
        )
        val entry = ChunkEntry(
            index = chunks.size,
            rawSegment = rawSegment,
            preprocessedSegment = preprocessed
        )
        // If filler removal left nothing, mark immediately done with empty output (0ms, no API call!)
        if (preprocessed.isEmpty()) {
            entry.state = ChunkState.DONE
            entry.formattedText = ""
        }
        chunks.add(entry)
    }

    private fun collectDispatchableLocked(): List<Pair<ChunkEntry, String>> {
        if (canceled.get()) return emptyList()
        val result = mutableListOf<Pair<ChunkEntry, String>>()
        for (entry in chunks) {
            if (inFlightCount >= maxConcurrentRequests) break
            if (entry.state == ChunkState.QUEUED) {
                entry.state = ChunkState.IN_FLIGHT
                inFlightCount++
                val trailingCtx = computeTrailingContextLocked(entry.index)
                result.add(entry to trailingCtx)
            }
        }
        return result
    }

    private fun computeTrailingContextLocked(beforeIndex: Int): String {
        for (i in (beforeIndex - 1) downTo 0) {
            val prev = chunks[i]
            val candidate = (prev.formattedText ?: prev.preprocessedSegment).trim()
            if (candidate.isNotEmpty()) {
                return candidate.takeLast(TRAILING_CONTEXT_CHARS)
            }
        }
        return context.precedingText.trim().takeLast(TRAILING_CONTEXT_CHARS)
    }

    private fun startDispatches(items: List<Pair<ChunkEntry, String>>) {
        for ((entry, trailingCtx) in items) {
            if (canceled.get()) return
            val handle = formatter.formatChunk(
                preprocessedChunk = entry.preprocessedSegment,
                trailingContext = trailingCtx,
                onComplete = { formatted ->
                    onChunkFinished(entry, formatted.trim().ifEmpty { entry.preprocessedSegment })
                },
                onError = {
                    // Safe fallback: preserve preprocessed raw text so nothing is ever lost
                    onChunkFinished(entry, entry.preprocessedSegment)
                }
            )
            synchronized(lock) {
                if (canceled.get() || entry.state == ChunkState.DONE) {
                    handle.cancel()
                } else {
                    entry.handle = handle
                }
            }
        }
    }

    private fun onChunkFinished(entry: ChunkEntry, resultText: String) {
        val nextDispatches: List<Pair<ChunkEntry, String>>
        val toEmitNow: List<Pair<Int, String>>
        var readyPlan: FinalizePlan? = null
        var readyCb: ((FinalizePlan) -> Unit)? = null

        synchronized(lock) {
            if (canceled.get()) return
            if (entry.state == ChunkState.DONE) return
            entry.state = ChunkState.DONE
            entry.formattedText = resultText
            entry.handle = null
            if (inFlightCount > 0) inFlightCount--

            toEmitNow = if (!finalized) drainOrderedReadyLocked() else emptyList()

            if (finalized && waitingCallback != null && areMatchedChunksDoneLocked()) {
                readyPlan = buildPlanLocked()
                readyCb = waitingCallback
                waitingCallback = null
                nextDispatches = emptyList()
            } else {
                nextDispatches = collectDispatchableLocked()
            }
        }

        emitOrderedChunks(toEmitNow)
        startDispatches(nextDispatches)
        if (readyPlan != null && readyCb != null && !canceled.get()) {
            readyCb?.invoke(readyPlan!!)
        }
    }

    private fun drainOrderedReadyLocked(): List<Pair<Int, String>> {
        if (onOrderedChunkReady == null) return emptyList()
        val emitted = mutableListOf<Pair<Int, String>>()
        while (nextEmitIndex < chunks.size && chunks[nextEmitIndex].state == ChunkState.DONE) {
            val c = chunks[nextEmitIndex]
            val text = (c.formattedText ?: c.preprocessedSegment).trim()
            if (text.isNotEmpty()) {
                emitted.add(c.index to text)
            }
            nextEmitIndex++
        }
        return emitted
    }

    private fun emitOrderedChunks(items: List<Pair<Int, String>>) {
        val cb = onOrderedChunkReady ?: return
        for ((idx, text) in items) {
            if (canceled.get()) return
            cb(idx, text)
        }
    }

    private fun areMatchedChunksDoneLocked(): Boolean {
        val count = waitingMatchedCount.coerceAtMost(chunks.size)
        for (i in 0 until count) {
            if (chunks[i].state != ChunkState.DONE) return false
        }
        return true
    }

    private fun buildPlanLocked(): FinalizePlan {
        val count = waitingMatchedCount.coerceAtMost(chunks.size)
        val startIdx = nextEmitIndex.coerceAtMost(count)
        val formattedList = mutableListOf<String>()
        for (i in startIdx until count) {
            val text = (chunks[i].formattedText ?: chunks[i].preprocessedSegment).trim()
            if (text.isNotEmpty()) {
                formattedList.add(text)
            }
        }
        var trailingForTail = context.precedingText.trim().takeLast(TRAILING_CONTEXT_CHARS)
        for (i in (count - 1) downTo 0) {
            val text = (chunks[i].formattedText ?: chunks[i].preprocessedSegment).trim()
            if (text.isNotEmpty()) {
                trailingForTail = text.takeLast(TRAILING_CONTEXT_CHARS)
                break
            }
        }
        return FinalizePlan(
            prefetchedFormattedChunks = formattedList,
            remainingTailRaw = waitingRemainingTail,
            trailingContextForTail = trailingForTail
        )
    }

    companion object {
        const val DEFAULT_MAX_CONCURRENT = 2
        const val SILENCE_FLUSH_MS = 700L
        const val LONG_CLAUSE_MIN_CHARS = 45
        const val LONG_CLAUSE_MIN_SPLIT_POS = 18
        const val MIN_SILENCE_CHUNK_CHARS = 6
        const val TRAILING_CONTEXT_CHARS = 18
        private const val VOICE_ACTIVITY_RMS_THRESHOLD = 0.012f

        private val SENTENCE_END_CHARS = setOf('。', '？', '！', '?', '!')
        private val CLOSING_BRACKET_CHARS = setOf('」', '』', '）', ')', '》', '】')
        private val CLAUSE_BREAK_CHARS = setOf('、', '，', ',', '\n')

        /**
         * Extracts zero or more immediately complete chunks from `pending` using:
         * 1. Sentence-ending punctuation (`。`, `？`, `！`, `?`, `!`, keeping trailing closing brackets)
         * 2. Long clause (>= 45 chars containing `、`/`，`/`\n` at index >= 18)
         */
        internal fun extractImmediateBoundaries(pending: String): List<String> {
            if (pending.isEmpty()) return emptyList()
            val extracted = mutableListOf<String>()
            var remaining = pending

            while (remaining.isNotEmpty()) {
                val sentenceEnd = findFirstSentenceEndExclusive(remaining)
                if (sentenceEnd > 0) {
                    extracted.add(remaining.substring(0, sentenceEnd))
                    remaining = remaining.substring(sentenceEnd)
                    continue
                }

                if (remaining.length >= LONG_CLAUSE_MIN_CHARS) {
                    val clauseEnd = findBestClauseBreakExclusive(remaining)
                    if (clauseEnd > 0) {
                        extracted.add(remaining.substring(0, clauseEnd))
                        remaining = remaining.substring(clauseEnd)
                        continue
                    }
                }
                break
            }
            return extracted
        }

        private fun findFirstSentenceEndExclusive(text: String): Int {
            for (i in text.indices) {
                if (text[i] in SENTENCE_END_CHARS) {
                    var end = i + 1
                    while (end < text.length && text[end] in CLOSING_BRACKET_CHARS) {
                        end++
                    }
                    while (end < text.length && (text[end] == ' ' || text[end] == '\t' || text[end] == '　')) {
                        end++
                    }
                    return end
                }
            }
            return -1
        }

        private fun findBestClauseBreakExclusive(text: String): Int {
            // Search up to index 60 (or text length) for the latest comma/newline >= min split pos
            val upper = minOf(text.length, 60)
            for (i in (upper - 1) downTo LONG_CLAUSE_MIN_SPLIT_POS) {
                if (text[i] in CLAUSE_BREAK_CHARS) {
                    var end = i + 1
                    while (end < text.length && (text[end] == ' ' || text[end] == '\t' || text[end] == '　')) {
                        end++
                    }
                    return end
                }
            }
            return -1
        }

        /**
         * Aligns prefetched raw chunk segments against the final ASR transcript.
         * Tolerates minor whitespace or punctuation differences between partial and final text,
         * and safely falls back to 0 matched chunks if ASR substantially revised earlier speech.
         */
        internal fun alignPrefetchedPrefix(
            rawSegments: List<String>,
            finalRawText: String
        ): PrefixAlignment {
            if (rawSegments.isEmpty() || finalRawText.isEmpty()) {
                return PrefixAlignment(0, finalRawText)
            }
            var finalCursor = 0
            var matchedCount = 0

            for (segment in rawSegments) {
                val segNorm = stripIgnorableChars(segment)
                if (segNorm.isEmpty()) {
                    matchedCount++
                    continue
                }
                val nextCursor = matchNormalizedPrefix(finalRawText, finalCursor, segNorm)
                if (nextCursor < 0) {
                    break
                }
                finalCursor = nextCursor
                // Advance past any trailing punctuation/spaces that belong to the matched segment
                while (finalCursor < finalRawText.length && isIgnorableForAlignment(finalRawText[finalCursor])) {
                    finalCursor++
                }
                matchedCount++
            }

            val tail = finalRawText.substring(finalCursor.coerceAtMost(finalRawText.length)).trim()
            return PrefixAlignment(matchedCount, tail)
        }

        private fun matchNormalizedPrefix(
            fullText: String,
            startOffset: Int,
            targetNormalized: String
        ): Int {
            var fullIdx = startOffset
            var targetIdx = 0
            while (targetIdx < targetNormalized.length && fullIdx < fullText.length) {
                val c = fullText[fullIdx]
                if (isIgnorableForAlignment(c)) {
                    fullIdx++
                    continue
                }
                if (c != targetNormalized[targetIdx]) {
                    return -1
                }
                fullIdx++
                targetIdx++
            }
            return if (targetIdx == targetNormalized.length) fullIdx else -1
        }

        private fun stripIgnorableChars(text: String): String {
            val sb = StringBuilder(text.length)
            for (c in text) {
                if (!isIgnorableForAlignment(c)) sb.append(c)
            }
            return sb.toString()
        }

        private fun isIgnorableForAlignment(c: Char): Boolean {
            return c.isWhitespace() ||
                c == '。' || c == '、' || c == '，' || c == ',' ||
                c == '？' || c == '！' || c == '?' || c == '!'
        }
    }
}
