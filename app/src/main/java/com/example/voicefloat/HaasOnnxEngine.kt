package com.example.voicefloat

import ai.onnxruntime.OnnxJavaType
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import org.json.JSONObject
import java.io.File
import java.nio.FloatBuffer
import java.nio.IntBuffer
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.sqrt

/**
 * Offline Japanese ASR engine powered by Haas-ja-v1.5 ONNX INT8.
 *
 * High-speed / 16GB RAM architecture:
 * 1. **Process-wide singleton `OrtSession` cache (`HaasRuntimePool`)**: prevents duplicate
 *    655MB reloads when Android rebinds `InputMethodService`; keeps model resident in RAM
 *    when `haas_idle_release_sec == 0` (default).
 * 2. **Fast batch-first inference (default)**: captures PCM in memory with 0% CPU during
 *    recording and runs ONE single full-context Conformer pass on stop (~150-350ms for
 *    typical utterances instead of queuing 12.5 full passes per second).
 * 3. **ONNX Runtime optimization**: `OptLevel.ALL_OPT`, XNNPACK EP (toggleable, with CPU
 *    MLAS fallback), configurable intra-op threads (default 4), reusable decoder buffers,
 *    and mild leading/trailing silence trimming.
 */
class HaasOnnxEngine(
    context: Context,
    private val prefs: Prefs
) : AsrEngine {

    override val engineId: String = AsrEngine.ENGINE_HAAS_ONNX
    override val displayName: String = "Haas"
    override val isOffline: Boolean = true
    override val isReady: Boolean
        get() = HaasModelManager.isModelReady(appContext)

    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())

    private val idleReleaseRunnable = Runnable {
        if (prefs.haasIdleReleaseSec > 0 && activeSession == null) {
            release()
        }
    }

    private val sessionGen = AtomicLong(0L)
    private val stepScheduled = AtomicBoolean(false)
    private val audioLock = Any()

    @Volatile
    private var activeSession: ActiveStreamSession? = null

    @Volatile
    var lastSessionRejectedBySpeakerGate: Boolean = false
        private set

    fun isLoadedInMemory(): Boolean = HaasRuntimePool.isLoaded()

    fun getActiveProviderLabel(): String = HaasRuntimePool.getActiveProviderLabel()

    /**
     * Called when the keyboard hides. When `haasIdleReleaseSec == 0` (default),
     * keeps the singleton `OrtSession` resident in RAM for 0ms startup on next dictation.
     */
    fun scheduleIdleReleaseIfConfigured() {
        mainHandler.removeCallbacks(idleReleaseRunnable)
        val idleSec = prefs.haasIdleReleaseSec
        if (idleSec > 0) {
            mainHandler.postDelayed(idleReleaseRunnable, idleSec * 1000L)
        }
    }

    override fun prepare(onReady: () -> Unit, onError: (String) -> Unit) {
        mainHandler.removeCallbacks(idleReleaseRunnable)
        if (!HaasModelManager.isModelReady(appContext)) {
            onError("Haasモデルが未ダウンロードです（設定画面からダウンロードしてください）")
            return
        }

        val desiredThreads = prefs.haasNumThreads
        val desiredRight = prefs.haasStreamRight
        val wantXnnpack = prefs.haasUseXnnpack
        val wantBatch = prefs.haasInferenceMode == Prefs.HAAS_INFERENCE_BATCH

        HaasRuntimePool.worker.execute {
            try {
                HaasRuntimePool.ensureLoadedLocked(
                    dir = HaasModelManager.getModelDir(appContext),
                    threads = desiredThreads,
                    useFast = wantBatch || desiredRight >= DEFAULT_CONV_RIGHT_PAD,
                    enableXnnpack = wantXnnpack
                )
                onReady()
            } catch (e: Throwable) {
                Log.e(TAG, "Failed to prepare Haas ONNX engine", e)
                onError("Haasモデル読み込み失敗: ${e.message ?: "初期化エラー"}")
            }
        }
    }

    override fun startSession(
        customTerms: List<String>,
        contextAppPackage: String?,
        onPartial: (String) -> Unit,
        onFinal: (String) -> Unit,
        onError: (String) -> Unit
    ) {
        mainHandler.removeCallbacks(idleReleaseRunnable)
        if (!HaasModelManager.isModelReady(appContext)) {
            onError("Haasモデルが未ダウンロードです（設定画面からダウンロードしてください）")
            return
        }

        val gen = sessionGen.incrementAndGet()
        stepScheduled.set(false)
        lastSessionRejectedBySpeakerGate = false
        val desiredThreads = prefs.haasNumThreads
        val desiredChunk = prefs.haasStreamChunk
        val desiredRight = prefs.haasStreamRight
        val desiredMode = prefs.haasOutputMode
        val wantBatch = prefs.haasInferenceMode == Prefs.HAAS_INFERENCE_BATCH
        val wantXnnpack = prefs.haasUseXnnpack
        val speakerVp = if (prefs.enableMyVoiceFocus) {
            HaasVoiceprintManager.loadVoiceprint(appContext)
        } else {
            null
        }
        val speakerWeight = if (speakerVp != null) prefs.myVoiceFocusStrength else 0f
        val speakerGateThreshold = if (speakerVp != null &&
            prefs.enableMyVoiceGate &&
            HaasModelManager.isSpeakerModelReady(appContext)
        ) {
            prefs.myVoiceGateThreshold
        } else {
            0f
        }

        val wantLiveCommit = prefs.enableRealtimeLiveCommit
        val wantBackgroundPrefetch = prefs.enableFastStreamingFormat
        val newSession = ActiveStreamSession(
            gen = gen,
            batchMode = wantBatch,
            // Split on natural breath pauses for both live-commit AND invisible background prefetching
            // (so long 15-60s utterances pre-decode Haas + pre-format Gemini while still speaking,
            // without committing partial chunks mid-speech when live-commit is off).
            enablePauseChunking = wantBatch && (wantLiveCommit || wantBackgroundPrefetch),
            pauseMinSpeechSamples = if (wantLiveCommit) PAUSE_MIN_SPEECH_SAMPLES else PREFETCH_PAUSE_MIN_SPEECH_SAMPLES,
            pauseSilenceSamples = if (wantLiveCommit) PAUSE_SILENCE_SAMPLES else PREFETCH_PAUSE_SILENCE_SAMPLES,
            requestedChunk = desiredChunk,
            requestedRight = desiredRight,
            requestedMode = desiredMode,
            speakerEmbedding = speakerVp,
            speakerWeight = speakerWeight,
            speakerGateThreshold = speakerGateThreshold,
            onPartial = onPartial,
            onFinal = onFinal,
            onError = onError
        )
        synchronized(audioLock) {
            activeSession = newSession
        }

        HaasRuntimePool.worker.execute {
            if (sessionGen.get() != gen) return@execute
            try {
                HaasRuntimePool.ensureLoadedLocked(
                    dir = HaasModelManager.getModelDir(appContext),
                    threads = desiredThreads,
                    useFast = wantBatch || desiredRight >= DEFAULT_CONV_RIGHT_PAD,
                    enableXnnpack = wantXnnpack
                )
                val cfg = HaasRuntimePool.config ?: throw IllegalStateException("Haas config missing")
                newSession.bindConfig(cfg)
                if (!wantBatch && !newSession.finishing) {
                    drainAvailableStepsLocked(newSession, final = false)
                }
            } catch (e: Throwable) {
                Log.e(TAG, "Failed to start Haas session", e)
                if (sessionGen.get() == gen) {
                    synchronized(audioLock) {
                        if (activeSession === newSession) activeSession = null
                    }
                    onError("Haas起動エラー: ${e.message ?: "推論初期化失敗"}")
                }
            }
        }
    }

    override fun pushAudioChunk(pcm16kMono: ByteArray) {
        if (pcm16kMono.size < 2) return
        val session = activeSession ?: return
        if (session.gen != sessionGen.get()) return

        val sampleCount = pcm16kMono.size / 2
        val floats = FloatArray(sampleCount)
        var sumSq = 0.0
        var i = 0
        var b = 0
        while (i < sampleCount) {
            val lo = pcm16kMono[b].toInt() and 0xFF
            val hi = pcm16kMono[b + 1].toInt()
            val sample = (hi shl 8) or lo
            val f = sample * PCM16_INV_SCALE
            floats[i] = f
            sumSq += (f * f).toDouble()
            i++
            b += 2
        }
        val chunkRms = sqrt(sumSq / sampleCount.coerceAtLeast(1)).toFloat()
        val whisperMode = prefs.enableWhisperMode

        val shouldRunStreamStep: Boolean
        var pauseAudioSlice: FloatArray? = null
        synchronized(audioLock) {
            if (activeSession !== session || session.finished) return
            session.appendAudio(floats)
            if (session.batchMode) {
                shouldRunStreamStep = false
                // Aqua Voice-style silence-pause mid-speech recognition:
                // Only run a fast ~150ms slice when the user pauses >= 0.65s after >= 1.1s of speech.
                if (session.enablePauseChunking &&
                    !session.finishing &&
                    session.isConfigBound &&
                    HaasRuntimePool.isLoaded()
                ) {
                    val threshold = if (whisperMode) PAUSE_WHISPER_RMS_THRESHOLD else PAUSE_NORMAL_RMS_THRESHOLD
                    if (session.updatePauseVadAndShouldFlush(sampleCount, chunkRms, threshold)) {
                        val slice = session.copyRange(session.batchCommittedOffset, session.received)
                        if (slice.size >= session.minSamples) {
                            session.batchCommittedOffset = session.received
                            session.trimBefore(session.batchCommittedOffset)
                            pauseAudioSlice = slice
                        }
                    }
                }
            } else {
                shouldRunStreamStep = !session.finishing && session.isReadyForStep()
            }
        }

        val pendingPauseSlice = pauseAudioSlice
        if (pendingPauseSlice != null) {
            HaasRuntimePool.worker.execute {
                if (sessionGen.get() != session.gen || session.finished) return@execute
                try {
                    val cfg = HaasRuntimePool.config ?: return@execute
                    if (!session.isConfigBound) session.bindConfig(cfg)
                    val segText = runBatchAudioSliceLocked(session, cfg, pendingPauseSlice, label = "pause")
                    if (segText.isNotEmpty() && sessionGen.get() == session.gen && !session.finished) {
                        session.batchCommittedParts.add(segText)
                        val cumulative = session.batchCommittedParts.joinToString("")
                        session.lastEmittedText = cumulative
                        if (!session.finishing) {
                            session.onPartial(cumulative)
                        }
                    }
                } catch (e: Throwable) {
                    Log.w(TAG, "Haas pause-chunk error (non-fatal): ${e.message}")
                }
            }
        }

        if (shouldRunStreamStep && stepScheduled.compareAndSet(false, true)) {
            HaasRuntimePool.worker.execute {
                stepScheduled.set(false)
                if (sessionGen.get() != session.gen || session.finishing) return@execute
                try {
                    if (HaasRuntimePool.isLoaded() && session.isConfigBound) {
                        drainAvailableStepsLocked(session, final = false)
                    }
                } catch (e: Throwable) {
                    Log.e(TAG, "Haas streaming step error", e)
                    if (sessionGen.get() == session.gen) {
                        session.onError("Haas認識エラー: ${e.message ?: "推論エラー"}")
                    }
                }
            }
        }
    }

    override fun finishSession() {
        val session = activeSession ?: return
        val gen = session.gen
        // Signal any queued intermediate streaming steps to yield immediately!
        session.finishing = true
        val desiredThreads = prefs.haasNumThreads
        val wantXnnpack = prefs.haasUseXnnpack

        HaasRuntimePool.worker.execute {
            if (sessionGen.get() != gen) return@execute
            try {
                if (!HaasRuntimePool.isLoaded()) {
                    HaasRuntimePool.ensureLoadedLocked(
                        dir = HaasModelManager.getModelDir(appContext),
                        threads = desiredThreads,
                        useFast = session.batchMode || session.requestedRight >= DEFAULT_CONV_RIGHT_PAD,
                        enableXnnpack = wantXnnpack
                    )
                }
                val cfg = HaasRuntimePool.config ?: throw IllegalStateException("Haas config missing")
                if (!session.isConfigBound) {
                    session.bindConfig(cfg)
                }

                val finalText = if (session.batchMode) {
                    runBatchInferenceLocked(session, cfg)
                } else {
                    val t0 = SystemClock.uptimeMillis()
                    drainAvailableStepsLocked(session, final = true)
                    val txt = HaasRuntimePool.tokenizer?.decode(session.labels).orEmpty()
                    Log.i(
                        TAG,
                        "Haas stream flush in ${SystemClock.uptimeMillis() - t0}ms (EP=${HaasRuntimePool.getActiveProviderLabel()}, len=${txt.length})"
                    )
                    txt
                }

                synchronized(audioLock) {
                    session.finished = true
                    if (activeSession === session) activeSession = null
                }
                if (sessionGen.get() == gen) {
                    lastSessionRejectedBySpeakerGate = finalText.isEmpty() && session.speakerGateRejectedAny
                    session.onFinal(finalText)
                }
            } catch (e: Throwable) {
                Log.e(TAG, "Haas finishSession error", e)
                synchronized(audioLock) {
                    session.finished = true
                    if (activeSession === session) activeSession = null
                }
                if (sessionGen.get() == gen) {
                    val fallback = HaasRuntimePool.tokenizer?.decode(session.labels).orEmpty()
                    if (fallback.isNotEmpty()) {
                        session.onFinal(fallback)
                    } else {
                        session.onError("Haas確定エラー: ${e.message ?: "推論エラー"}")
                    }
                }
            }
        }
    }

    override fun cancelSession() {
        sessionGen.incrementAndGet()
        stepScheduled.set(false)
        synchronized(audioLock) {
            activeSession?.finishing = true
            activeSession?.finished = true
            activeSession = null
        }
    }

    override fun release() {
        mainHandler.removeCallbacks(idleReleaseRunnable)
        cancelSession()
        // Only release the process-wide singleton when idle release is explicitly configured (> 0).
        if (prefs.haasIdleReleaseSec > 0) {
            HaasRuntimePool.worker.execute {
                HaasRuntimePool.closeSessionsLocked()
            }
        }
    }

    /**
     * Immediately frees resident ONNX Runtime sessions under severe OS memory pressure
     * (`onTrimMemory`). The next `prepare()` or `startSession()` reloads transparently.
     */
    fun forceReleaseMemory() {
        mainHandler.removeCallbacks(idleReleaseRunnable)
        cancelSession()
        HaasRuntimePool.worker.execute {
            if (HaasRuntimePool.isLoaded()) {
                Log.i(TAG, "Releasing Haas OrtSession due to onTrimMemory pressure")
                HaasRuntimePool.closeSessionsLocked()
            }
        }
    }

    // -------------------------------------------------------------------------
    // Fast Batch-First Inference (1 single full-context encoder pass per utterance!)
    // -------------------------------------------------------------------------

    private fun runBatchInferenceLocked(session: ActiveStreamSession, cfg: HaasConfig): String {
        val remainingAudio = synchronized(audioLock) {
            session.copyRange(session.batchCommittedOffset, session.received)
        }
        val tailText = if (remainingAudio.size >= session.minSamples) {
            runBatchAudioSliceLocked(session, cfg, remainingAudio, label = "batch")
        } else {
            ""
        }
        if (tailText.isNotEmpty()) {
            session.batchCommittedParts.add(tailText)
        }
        return session.batchCommittedParts.joinToString("")
    }

    private fun runBatchAudioSliceLocked(
        session: ActiveStreamSession,
        cfg: HaasConfig,
        audioSlice: FloatArray,
        label: String
    ): String {
        val fe = HaasRuntimePool.frontend ?: return ""
        val tok = HaasRuntimePool.tokenizer ?: return ""
        val env = HaasRuntimePool.ortEnv ?: return ""

        if (audioSlice.size < session.minSamples) {
            return ""
        }

        val tStart = SystemClock.uptimeMillis()
        val trimmed = trimOuterSilence(
            audio = audioSlice,
            sampleRate = cfg.sampleRate,
            whisperMode = prefs.enableWhisperMode
        )
        if (trimmed.size < session.minSamples) {
            return ""
        }

        // On-device ReDimNet2 Speaker Verification Gate:
        // Reject non-target audio (e.g. TV / other people speaking when user is silent) BEFORE
        // running the ASR encoder or Gemini post-formatting!
        var spkDiag = ""
        val targetVp = session.speakerEmbedding
        if (targetVp != null &&
            session.speakerGateThreshold > 0f &&
            trimmed.size >= SPEAKER_GATE_MIN_SAMPLES
        ) {
            val spkSess = HaasRuntimePool.getOrLoadSpeakerSessionLocked(
                dir = HaasModelManager.getModelDir(appContext),
                env = env,
                threads = HaasRuntimePool.loadedThreads.coerceIn(1, 4)
            )
            if (spkSess != null) {
                val tSpk0 = SystemClock.uptimeMillis()
                val effectiveThreshold = if (prefs.enableWhisperMode) {
                    (session.speakerGateThreshold - WHISPER_GATE_RELAX).coerceAtLeast(0.38f)
                } else {
                    session.speakerGateThreshold
                }
                val windows = selectSpeakerGateWindows(trimmed, cfg.sampleRate)
                var bestSim = Float.NEGATIVE_INFINITY
                var evalCount = 0
                for (win in windows) {
                    if (sessionGen.get() != session.gen) return ""
                    val emb = runCatching {
                        HaasVoiceprintManager.extractEmbeddingWithSession(env, spkSess, win)
                    }.getOrNull()
                    if (emb != null) {
                        evalCount++
                        val sim = HaasVoiceprintManager.cosineSimilarity(emb, targetVp)
                        if (sim > bestSim) bestSim = sim
                        if (bestSim >= effectiveThreshold) break
                    }
                }
                val spkMs = SystemClock.uptimeMillis() - tSpk0
                if (evalCount > 0 && bestSim < effectiveThreshold) {
                    session.speakerGateRejectedAny = true
                    Log.i(
                        TAG,
                        String.format(
                            Locale.US,
                            "Haas speakerGate REJECTED (%s, audio=%.2fs): sim=%.2f < thr=%.2f (spk=%dms, win=%d)",
                            label,
                            trimmed.size.toFloat() / cfg.sampleRate.toFloat(),
                            bestSim,
                            effectiveThreshold,
                            spkMs,
                            evalCount
                        )
                    )
                    return ""
                }
                if (evalCount > 0) {
                    spkDiag = String.format(Locale.US, ", spkSim=%.2f(%dms)", bestSim, spkMs)
                }
            }
        }

        val encSess = HaasRuntimePool.getOrLoadEncoderLocked(
            dir = HaasModelManager.getModelDir(appContext),
            env = env,
            useFast = true,
            threads = HaasRuntimePool.loadedThreads.coerceAtLeast(1),
            enableXnnpack = HaasRuntimePool.loadedUseXnnpack
        )

        var totalMelMs = 0L
        var totalEncMs = 0L
        var totalDecMs = 0L
        val allTextParts = ArrayList<String>(2)

        // Single pass for utterances <= 25s (99% of keyboard inputs); chunk safely if longer
        val maxSingleSamples = BATCH_MAX_SINGLE_SEC * cfg.sampleRate
        val chunkStepSamples = BATCH_CHUNK_SEC * cfg.sampleRate
        var offset = 0
        while (offset < trimmed.size && sessionGen.get() == session.gen) {
            val remaining = trimmed.size - offset
            val sliceLen = if (remaining <= maxSingleSamples) remaining else chunkStepSamples

            val tMel0 = SystemClock.uptimeMillis()
            val mel = fe.compute(trimmed, offset, sliceLen)
            totalMelMs += SystemClock.uptimeMillis() - tMel0

            if (mel.frames > 0) {
                var tEnc = mel.frames
                var sub = cfg.subsampling
                while (sub > 1) {
                    tEnc = (tEnc - 1) / 2 + 1
                    sub /= 2
                }
                // All-zero attention bias = full bidirectional attention (same accuracy as offline encoder.onnx)
                val fullAttnMask = FloatArray(tEnc * tEnc)

                val tEnc0 = SystemClock.uptimeMillis()
                val encOut = runStreamEncoder(
                    env = env,
                    sess = encSess,
                    cfg = cfg,
                    mel = mel,
                    attnMask = fullAttnMask,
                    convMask = null,
                    tEnc = tEnc,
                    useFast = true,
                    speakerEmbedding = session.speakerEmbedding,
                    speakerWeight = session.speakerWeight
                )
                totalEncMs += SystemClock.uptimeMillis() - tEnc0

                val tDec0 = SystemClock.uptimeMillis()
                session.resetDecoderState(cfg)
                if (encOut.encLen > 0) {
                    decodeChunkLocked(
                        env = env,
                        cfg = cfg,
                        session = session,
                        projected = encOut.projected,
                        jointDim = encOut.jointDim,
                        frameOffset = 0,
                        frames = encOut.encLen
                    )
                }
                totalDecMs += SystemClock.uptimeMillis() - tDec0

                val segText = tok.decode(session.labels)
                if (segText.isNotEmpty()) {
                    allTextParts.add(segText)
                }
            }
            offset += sliceLen
        }

        val sliceText = allTextParts.joinToString("")
        val totalMs = SystemClock.uptimeMillis() - tStart
        val audioSec = trimmed.size.toFloat() / cfg.sampleRate.toFloat()
        val vadInfo = if (label == "batch") {
            String.format(
                Locale.US,
                ", pause=%s(n=%d,rms=%.3f..%.3f,maxSil=%dms)",
                session.enablePauseChunking,
                session.pauseFlushCount,
                if (session.diagMinRms == Float.MAX_VALUE) 0f else session.diagMinRms,
                session.diagMaxRms,
                session.diagMaxSilenceSamples * 1000 / cfg.sampleRate
            )
        } else {
            ""
        }
        Log.i(
            TAG,
            String.format(
                Locale.US,
                "Haas %s(%.2fs->%.2fs): mel=%dms enc=%dms dec=%dms total=%dms (EP=%s, threads=%d, focus=%.2f%s, len=%d%s)",
                label,
                audioSlice.size.toFloat() / cfg.sampleRate.toFloat(),
                audioSec,
                totalMelMs,
                totalEncMs,
                totalDecMs,
                totalMs,
                HaasRuntimePool.getActiveProviderLabel(),
                HaasRuntimePool.loadedThreads,
                session.speakerWeight,
                spkDiag,
                sliceText.length,
                vadInfo
            )
        )
        return sliceText
    }

    // -------------------------------------------------------------------------
    // Streaming Inference Pipeline (optional mode)
    // -------------------------------------------------------------------------

    private fun drainAvailableStepsLocked(session: ActiveStreamSession, final: Boolean) {
        while (sessionGen.get() == session.gen) {
            if (!final && session.finishing) break
            val stepped = runSingleStreamStepLocked(session, final = final)
            if (!stepped) break
        }
    }

    private fun runSingleStreamStepLocked(session: ActiveStreamSession, final: Boolean): Boolean {
        val cfg = HaasRuntimePool.config ?: return false
        val fe = HaasRuntimePool.frontend ?: return false
        val tok = HaasRuntimePool.tokenizer ?: return false
        val env = HaasRuntimePool.ortEnv ?: return false

        val total: Int
        val audioSlice: FloatArray?
        val start: Int
        val stop: Int
        val last: Boolean

        synchronized(audioLock) {
            total = session.received
            val end = session.decoded + session.chunkSamples + session.rightSamples
            last = end >= total
            if (session.done || total <= session.decoded || (last && !final)) {
                return false
            }
            start = maxOf(0, session.decoded - session.leftSamples)
            stop = minOf(end, total)
            audioSlice = if (stop - start >= session.minSamples) {
                session.copyRange(start, stop)
            } else {
                null
            }
        }

        val leftFrames = (session.decoded - start) / session.perFrame

        if (audioSlice != null && audioSlice.size >= session.minSamples) {
            val mel = fe.compute(audioSlice)
            if (mel.frames > 0) {
                var tEnc = mel.frames
                var sub = cfg.subsampling
                while (sub > 1) {
                    tEnc = (tEnc - 1) / 2 + 1
                    sub /= 2
                }
                val useFast = session.right >= cfg.convRightPad || cfg.convRightPad <= 0
                val masks = session.getOrCreateMasks(tEnc, leftFrames, cfg.convRightPad)
                val encSess = HaasRuntimePool.getOrLoadEncoderLocked(
                    dir = HaasModelManager.getModelDir(appContext),
                    env = env,
                    useFast = useFast,
                    threads = HaasRuntimePool.loadedThreads.coerceAtLeast(1),
                    enableXnnpack = HaasRuntimePool.loadedUseXnnpack
                )

                val encOut = runStreamEncoder(
                    env = env,
                    sess = encSess,
                    cfg = cfg,
                    mel = mel,
                    attnMask = masks.attnMask,
                    convMask = masks.convMask,
                    tEnc = tEnc,
                    useFast = useFast,
                    speakerEmbedding = session.speakerEmbedding,
                    speakerWeight = session.speakerWeight
                )

                val avail = maxOf(0, encOut.encLen - leftFrames)
                val toDecode = if (last) avail else minOf(session.chunk, avail)
                if (toDecode > 0) {
                    decodeChunkLocked(
                        env = env,
                        cfg = cfg,
                        session = session,
                        projected = encOut.projected,
                        jointDim = encOut.jointDim,
                        frameOffset = leftFrames,
                        frames = toDecode
                    )
                    val textNow = tok.decode(session.labels)
                    if (textNow.isNotEmpty() && textNow != session.lastEmittedText) {
                        session.lastEmittedText = textNow
                        if (sessionGen.get() == session.gen) {
                            session.onPartial(textNow)
                        }
                    }
                }
            }
        }

        synchronized(audioLock) {
            session.decoded = if (last) total else session.decoded + session.chunkSamples
            session.done = last
            val keep = maxOf(0, session.decoded - session.leftSamples)
            session.trimBefore(keep)
        }
        return true
    }

    private class EncoderOutput(
        val projected: FloatArray, // [encLen, jointDim]
        val encLen: Int,
        val jointDim: Int
    )

    private fun runStreamEncoder(
        env: OrtEnvironment,
        sess: OrtSession,
        cfg: HaasConfig,
        mel: HaasMelFrontend.MelOutput,
        attnMask: FloatArray,
        convMask: FloatArray?,
        tEnc: Int,
        useFast: Boolean,
        speakerEmbedding: FloatArray? = null,
        speakerWeight: Float = 0f
    ): EncoderOutput {
        val inputs = HashMap<String, OnnxTensor>(5)
        try {
            inputs["mel"] = OnnxTensor.createTensor(
                env,
                FloatBuffer.wrap(mel.data),
                longArrayOf(1L, mel.nMels.toLong(), mel.frames.toLong())
            )
            inputs["attn_mask"] = OnnxTensor.createTensor(
                env,
                FloatBuffer.wrap(attnMask),
                longArrayOf(1L, 1L, tEnc.toLong(), tEnc.toLong())
            )
            if (cfg.speakerEmbeddingDim != null && cfg.speakerEmbeddingDim > 0) {
                val useSpeaker = speakerEmbedding != null &&
                    speakerEmbedding.size == cfg.speakerEmbeddingDim &&
                    speakerWeight > 0f
                val embData = if (useSpeaker) {
                    speakerEmbedding!!
                } else {
                    HaasRuntimePool.getZeroSpeakerEmbedding(cfg.speakerEmbeddingDim)
                }
                val weightData = if (useSpeaker) {
                    floatArrayOf(speakerWeight.coerceIn(0f, 1f))
                } else {
                    HaasRuntimePool.zeroSpeakerWeight
                }
                inputs["speaker_embedding"] = OnnxTensor.createTensor(
                    env,
                    FloatBuffer.wrap(embData),
                    longArrayOf(1L, cfg.speakerEmbeddingDim.toLong())
                )
                inputs["speaker_weight"] = OnnxTensor.createTensor(
                    env,
                    FloatBuffer.wrap(weightData),
                    longArrayOf(1L)
                )
            }
            if (!useFast) {
                val pad = maxOf(cfg.convRightPad, 1)
                val maskData = convMask ?: FloatArray(pad * tEnc)
                inputs["conv_right_mask"] = OnnxTensor.createTensor(
                    env,
                    FloatBuffer.wrap(maskData),
                    longArrayOf(1L, pad.toLong(), tEnc.toLong())
                )
            }

            sess.run(inputs).use { result ->
                val projTensor = result[0] as OnnxTensor
                val lenTensor = result[1] as OnnxTensor
                val encLen = readFirstScalarInt(lenTensor)
                val shape = projTensor.info.shape
                val jointDim = if (shape.size >= 3) shape[2].toInt() else cfg.jointDim
                val totalNeeded = encLen * jointDim
                val projBuf = projTensor.floatBuffer
                val projected = FloatArray(totalNeeded)
                if (totalNeeded > 0) {
                    projBuf.get(projected, 0, totalNeeded)
                }
                return EncoderOutput(projected, encLen, jointDim)
            }
        } finally {
            inputs.values.forEach { runCatching { it.close() } }
        }
    }

    /**
     * Exact greedy TDT decoding loop matching `ondevice/onnx/decoder.py` (`OrtDecoderSession`)
     * and `ondevice/common/decoder.py` (`greedy_chunk`) with zero per-step array allocations.
     */
    private fun decodeChunkLocked(
        env: OrtEnvironment,
        cfg: HaasConfig,
        session: ActiveStreamSession,
        projected: FloatArray,
        jointDim: Int,
        frameOffset: Int,
        frames: Int
    ) {
        if (frames <= 0) return
        val stepSess = HaasRuntimePool.decoderStepSession ?: return
        val jointSess = HaasRuntimePool.decoderJointSession ?: return

        val scratchFrame = FloatArray(jointDim)
        val scratchLabel = IntArray(1)
        val scratchMode = intArrayOf(session.modeIndex)
        val labelShape = longArrayOf(1L)
        val stateShape = longArrayOf(1L, cfg.stateSize.toLong())
        val encShape = longArrayOf(1L, jointDim.toLong())

        val start = session.timeJump
        var first: Long = -1L
        if (session.predProj == null) {
            val initFrameIdx = frameOffset + minOf(start, frames - 1)
            first = runDecoderStepPacked(
                env, stepSess, cfg, session, cfg.blankId, projected, initFrameIdx, jointDim,
                scratchFrame, scratchLabel, scratchMode, labelShape, stateShape, encShape
            )
        }

        var t = start
        var lastTime = -1
        var repeats = 0
        var pending = first

        while (t < frames) {
            var labelTime = t
            var packed = if (pending != -1L) {
                pending
            } else {
                runDecoderJointPacked(
                    env, jointSess, cfg, session, projected, frameOffset + t, jointDim,
                    scratchFrame, encShape
                )
            }
            var token = unpackToken(packed)
            var duration = unpackDuration(packed)
            t += duration
            while (token == cfg.blankId && t < frames) {
                labelTime = t
                packed = runDecoderJointPacked(
                    env, jointSess, cfg, session, projected, frameOffset + t, jointDim,
                    scratchFrame, encShape
                )
                token = unpackToken(packed)
                duration = unpackDuration(packed)
                t += duration
            }
            if (token == cfg.blankId) {
                break
            }
            session.labels.add(token)
            repeats = if (lastTime == labelTime) repeats + 1 else 1
            lastTime = labelTime
            if (t < frames && cfg.maxSymbols > 0 && repeats >= cfg.maxSymbols && lastTime == t) {
                t += 1
            }
            val nextFrame = minOf(t, frames - 1)
            pending = runDecoderStepPacked(
                env, stepSess, cfg, session, token, projected, frameOffset + nextFrame, jointDim,
                scratchFrame, scratchLabel, scratchMode, labelShape, stateShape, encShape
            )
        }
        session.timeJump = t - frames
    }

    private fun runDecoderStepPacked(
        env: OrtEnvironment,
        stepSess: OrtSession,
        cfg: HaasConfig,
        session: ActiveStreamSession,
        label: Int,
        projected: FloatArray,
        frameIdx: Int,
        jointDim: Int,
        scratchFrame: FloatArray,
        scratchLabel: IntArray,
        scratchMode: IntArray,
        labelShape: LongArray,
        stateShape: LongArray,
        encShape: LongArray
    ): Long {
        System.arraycopy(projected, frameIdx * jointDim, scratchFrame, 0, jointDim)
        scratchLabel[0] = label

        val labelTensor = OnnxTensor.createTensor(env, IntBuffer.wrap(scratchLabel), labelShape)
        val stateTensor = OnnxTensor.createTensor(env, FloatBuffer.wrap(session.decoderState), stateShape)
        val modeTensor = OnnxTensor.createTensor(env, IntBuffer.wrap(scratchMode), labelShape)
        val encTensor = OnnxTensor.createTensor(env, FloatBuffer.wrap(scratchFrame), encShape)
        val feeds = HashMap<String, OnnxTensor>(4)
        feeds["label"] = labelTensor
        feeds["decoder_state"] = stateTensor
        feeds["mode"] = modeTensor
        feeds["encoded_projected"] = encTensor
        try {
            stepSess.run(feeds).use { result ->
                val predTensor = result[0] as OnnxTensor
                val newStateTensor = result[1] as OnnxTensor
                val tokenTensor = result[2] as OnnxTensor
                val durTensor = result[3] as OnnxTensor

                val predProj = session.predProj ?: FloatArray(jointDim).also { session.predProj = it }
                predTensor.floatBuffer.get(predProj)
                newStateTensor.floatBuffer.get(session.decoderState)

                return pickTokenAndDurationPacked(cfg, tokenTensor, durTensor)
            }
        } finally {
            labelTensor.close()
            stateTensor.close()
            modeTensor.close()
            encTensor.close()
        }
    }

    private fun runDecoderJointPacked(
        env: OrtEnvironment,
        jointSess: OrtSession,
        cfg: HaasConfig,
        session: ActiveStreamSession,
        projected: FloatArray,
        frameIdx: Int,
        jointDim: Int,
        scratchFrame: FloatArray,
        encShape: LongArray
    ): Long {
        val predProj = session.predProj
            ?: throw IllegalStateException("predProj not initialized before decoder_joint")
        System.arraycopy(projected, frameIdx * jointDim, scratchFrame, 0, jointDim)

        val encTensor = OnnxTensor.createTensor(env, FloatBuffer.wrap(scratchFrame), encShape)
        val decTensor = OnnxTensor.createTensor(env, FloatBuffer.wrap(predProj), encShape)
        val feeds = HashMap<String, OnnxTensor>(2)
        feeds["encoded_projected"] = encTensor
        feeds["decoder_projected"] = decTensor
        try {
            jointSess.run(feeds).use { result ->
                val tokenTensor = result[0] as OnnxTensor
                val durTensor = result[1] as OnnxTensor
                return pickTokenAndDurationPacked(cfg, tokenTensor, durTensor)
            }
        } finally {
            encTensor.close()
            decTensor.close()
        }
    }

    private fun pickTokenAndDurationPacked(
        cfg: HaasConfig,
        tokenTensor: OnnxTensor,
        durTensor: OnnxTensor
    ): Long {
        val token = readFirstScalarInt(tokenTensor)
        val durIdx = readFirstScalarInt(durTensor)
        var duration = if (durIdx in cfg.durations.indices) cfg.durations[durIdx] else 1
        if (token == cfg.blankId && duration == 0) {
            duration = 1
        }
        return (token.toLong() shl 32) or (duration.toLong() and 0xFFFF_FFFFL)
    }

    private fun unpackToken(packed: Long): Int = (packed ushr 32).toInt()
    private fun unpackDuration(packed: Long): Int = (packed and 0xFFFF_FFFFL).toInt()

    private fun readFirstScalarInt(tensor: OnnxTensor): Int {
        return when (tensor.info.type) {
            OnnxJavaType.INT64 -> tensor.longBuffer.get(0).toInt()
            OnnxJavaType.INT32 -> tensor.intBuffer.get(0)
            OnnxJavaType.INT16 -> tensor.shortBuffer.get(0).toInt()
            else -> (tensor.value as? Number)?.toInt() ?: 0
        }
    }

    // -------------------------------------------------------------------------
    // Process-wide Singleton ONNX Runtime Session Pool
    // -------------------------------------------------------------------------

    private object HaasRuntimePool {
        val worker = Executors.newSingleThreadExecutor { r ->
            Thread(r, "Haas-ASR-SingletonWorker").apply {
                isDaemon = true
                priority = Thread.MAX_PRIORITY - 1
            }
        }

        var ortEnv: OrtEnvironment? = null
        var config: HaasConfig? = null
        var frontend: HaasMelFrontend? = null
        var tokenizer: HaasTokenizer? = null
        var streamFastEncoder: OrtSession? = null
        var streamFullEncoder: OrtSession? = null
        var decoderStepSession: OrtSession? = null
        var decoderJointSession: OrtSession? = null
        var speakerSession: OrtSession? = null
        var loadedThreads: Int = -1
        var loadedUseXnnpack: Boolean = true
        val zeroSpeakerWeight = floatArrayOf(0f)
        private var cachedZeroSpeakerEmb: FloatArray? = null

        @Volatile
        private var loadedFlag: Boolean = false

        @Volatile
        private var providerLabel: String = "CPU"

        fun isLoaded(): Boolean = loadedFlag
        fun getActiveProviderLabel(): String = providerLabel

        fun getZeroSpeakerEmbedding(dim: Int): FloatArray {
            val cached = cachedZeroSpeakerEmb
            if (cached != null && cached.size == dim) return cached
            return FloatArray(dim).also { cachedZeroSpeakerEmb = it }
        }

        fun ensureLoadedLocked(
            dir: File,
            threads: Int,
            useFast: Boolean,
            enableXnnpack: Boolean
        ) {
            val clampedThreads = threads.coerceIn(1, 8)
            if (loadedFlag && (loadedThreads != clampedThreads || loadedUseXnnpack != enableXnnpack)) {
                closeSessionsLocked()
            }

            if (!loadedFlag) {
                val t0 = SystemClock.uptimeMillis()
                val cfg = HaasConfig.fromFile(File(dir, "config.json"))
                val fe = HaasMelFrontend.fromDirectory(dir, cfg.mel)
                val tok = HaasTokenizer.fromDirectory(dir, cfg.punctuation)
                val env = ortEnv ?: OrtEnvironment.getEnvironment().also { ortEnv = it }

                // Tiny decoder graphs run fastest with CPU EP + 1-2 threads (avoids thread-pool wakeup overhead)
                val decOpts = createSessionOptions(threads = 1, enableXnnpack = false)
                val stepSess: OrtSession
                val jointSess: OrtSession
                try {
                    stepSess = env.createSession(File(dir, "decoder_step.onnx").absolutePath, decOpts)
                    jointSess = env.createSession(File(dir, "decoder_joint.onnx").absolutePath, decOpts)
                } finally {
                    decOpts.close()
                }

                config = cfg
                frontend = fe
                tokenizer = tok
                decoderStepSession = stepSess
                decoderJointSession = jointSess
                loadedThreads = clampedThreads
                loadedUseXnnpack = enableXnnpack
                loadedFlag = true

                getOrLoadEncoderLocked(dir, env, useFast = useFast, threads = clampedThreads, enableXnnpack = enableXnnpack)
                Log.i(
                    TAG,
                    "Haas ONNX singleton loaded in ${SystemClock.uptimeMillis() - t0}ms " +
                        "(EP=$providerLabel, threads=$clampedThreads, xnnReq=$enableXnnpack, useFast=$useFast)"
                )
            } else {
                val env = ortEnv ?: return
                getOrLoadEncoderLocked(dir, env, useFast = useFast, threads = clampedThreads, enableXnnpack = enableXnnpack)
            }
        }

        fun getOrLoadEncoderLocked(
            dir: File,
            env: OrtEnvironment,
            useFast: Boolean,
            threads: Int,
            enableXnnpack: Boolean
        ): OrtSession {
            if (useFast) {
                streamFastEncoder?.let { return it }
                val modelPath = File(dir, "encoder_stream_fast.onnx").absolutePath
                return createEncoderSession(env, modelPath, threads, enableXnnpack).also {
                    streamFastEncoder = it
                }
            } else {
                streamFullEncoder?.let { return it }
                val modelPath = File(dir, "encoder_stream.onnx").absolutePath
                return createEncoderSession(env, modelPath, threads, enableXnnpack).also {
                    streamFullEncoder = it
                }
            }
        }

        private fun createEncoderSession(
            env: OrtEnvironment,
            modelPath: String,
            threads: Int,
            enableXnnpack: Boolean
        ): OrtSession {
            if (enableXnnpack) {
                try {
                    val xnnOpts = createSessionOptions(threads = threads, enableXnnpack = true)
                    try {
                        val sess = env.createSession(modelPath, xnnOpts)
                        providerLabel = "XNNPACK"
                        return sess
                    } finally {
                        xnnOpts.close()
                    }
                } catch (e: Throwable) {
                    Log.w(TAG, "XNNPACK EP unavailable, falling back to CPU EP: ${e.message}")
                }
            }

            val cpuOpts = createSessionOptions(threads = threads, enableXnnpack = false)
            return try {
                val sess = env.createSession(modelPath, cpuOpts)
                providerLabel = "CPU"
                sess
            } finally {
                cpuOpts.close()
            }
        }

        private fun createSessionOptions(threads: Int, enableXnnpack: Boolean): OrtSession.SessionOptions {
            val opts = OrtSession.SessionOptions()
            opts.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
            opts.setIntraOpNumThreads(threads)
            opts.setInterOpNumThreads(1)
            if (enableXnnpack) {
                opts.addXnnpack(mapOf("intra_op_num_threads" to threads.toString()))
            }
            return opts
        }

        fun getOrLoadSpeakerSessionLocked(
            dir: File,
            env: OrtEnvironment,
            threads: Int
        ): OrtSession? {
            speakerSession?.let { return it }
            val file = File(dir, HaasModelManager.SPEAKER_MODEL_SPEC.name)
            if (!file.isFile || file.length() < HaasModelManager.SPEAKER_MODEL_SPEC.minBytes) {
                return null
            }
            val t0 = SystemClock.uptimeMillis()
            val clamped = threads.coerceIn(1, 4)
            if (loadedUseXnnpack) {
                val xnnOpts = createSessionOptions(threads = clamped, enableXnnpack = true)
                try {
                    return env.createSession(file.absolutePath, xnnOpts).also {
                        speakerSession = it
                        Log.i(TAG, "Haas speaker.onnx loaded for gate in ${SystemClock.uptimeMillis() - t0}ms (EP=XNNPACK)")
                    }
                } catch (e: Throwable) {
                    Log.w(TAG, "speaker.onnx XNNPACK unavailable, falling back to CPU: ${e.message}")
                } finally {
                    xnnOpts.close()
                }
            }
            val opts = createSessionOptions(threads = clamped, enableXnnpack = false)
            return try {
                env.createSession(file.absolutePath, opts).also {
                    speakerSession = it
                    Log.i(TAG, "Haas speaker.onnx loaded for gate in ${SystemClock.uptimeMillis() - t0}ms (EP=CPU)")
                }
            } catch (e: Throwable) {
                Log.w(TAG, "Failed to load speaker.onnx for gate: ${e.message}")
                null
            } finally {
                opts.close()
            }
        }

        fun closeSpeakerSessionLocked() {
            runCatching { speakerSession?.close() }
            speakerSession = null
        }

        fun closeSessionsLocked() {
            runCatching { streamFastEncoder?.close() }
            runCatching { streamFullEncoder?.close() }
            runCatching { decoderStepSession?.close() }
            runCatching { decoderJointSession?.close() }
            closeSpeakerSessionLocked()
            streamFastEncoder = null
            streamFullEncoder = null
            decoderStepSession = null
            decoderJointSession = null
            frontend = null
            tokenizer = null
            config = null
            loadedThreads = -1
            loadedFlag = false
        }
    }

    // -------------------------------------------------------------------------
    // Config & Per-Session Buffers
    // -------------------------------------------------------------------------

    internal data class StreamingMasks(
        val attnMask: FloatArray,
        val convMask: FloatArray?
    )

    internal class ActiveStreamSession(
        val gen: Long,
        val batchMode: Boolean,
        val enablePauseChunking: Boolean,
        val pauseMinSpeechSamples: Int = PAUSE_MIN_SPEECH_SAMPLES,
        val pauseSilenceSamples: Int = PAUSE_SILENCE_SAMPLES,
        val requestedChunk: Int,
        val requestedRight: Int,
        val requestedMode: String,
        val speakerEmbedding: FloatArray?,
        val speakerWeight: Float,
        val speakerGateThreshold: Float = 0f,
        val onPartial: (String) -> Unit,
        val onFinal: (String) -> Unit,
        val onError: (String) -> Unit
    ) {
        @Volatile
        var isConfigBound: Boolean = false
        @Volatile
        var finishing: Boolean = false
        @Volatile
        var speakerGateRejectedAny: Boolean = false
        var left: Int = 70
        var chunk: Int = 1
        var right: Int = 6
        var perFrame: Int = 1280
        var leftSamples: Int = 70 * 1280
        var chunkSamples: Int = 1 * 1280
        var rightSamples: Int = 6 * 1280
        var minSamples: Int = 320
        var modeIndex: Int = 0

        var decoderState: FloatArray = FloatArray(0)
        var predProj: FloatArray? = null
        var timeJump: Int = 0
        val labels: MutableList<Int> = ArrayList(128)
        var lastEmittedText: String = ""

        // Mid-speech silence-pause chunking state (batch mode)
        var batchCommittedOffset: Int = 0
        val batchCommittedParts: MutableList<String> = ArrayList(8)
        private var pauseHasSpeech: Boolean = false
        private var pauseSpeechAccumSamples: Int = 0
        private var pauseTrailingSilenceSamples: Int = 0
        private var pauseBriefGlitchUsed: Boolean = false
        private var runningNoiseFloorRms: Float = -1f
        private var runningSpeechPeakRms: Float = 0f
        var pauseFlushCount: Int = 0
        var diagMinRms: Float = Float.MAX_VALUE
        var diagMaxRms: Float = 0f
        var diagMaxSilenceSamples: Int = 0

        private var audioBuf: FloatArray = FloatArray(16_000 * 6)
        private var audioLen: Int = 0
        var base: Int = 0
        var received: Int = 0
        var decoded: Int = 0
        var done: Boolean = false
        var finished: Boolean = false

        private var cachedMaskKey: Long = Long.MIN_VALUE
        private var cachedMasks: StreamingMasks? = null

        /**
         * Tracks speech vs. natural breath pauses in 16kHz batch mode using BOTH ambient noise
         * floor and running speech peak RMS. Tolerates a single brief inhale/lip-smack chunk
         * during a pause, and lowers pause requirement to 0.30s once continuous speech exceeds
         * 14s so long 30-60s monologues still pre-decode smoothly in the background.
         */
        fun updatePauseVadAndShouldFlush(
            sampleCount: Int,
            chunkRms: Float,
            speechThreshold: Float
        ): Boolean {
            if (chunkRms < diagMinRms) diagMinRms = chunkRms
            if (chunkRms > diagMaxRms) diagMaxRms = chunkRms
            if (runningNoiseFloorRms < 0f) {
                runningNoiseFloorRms = chunkRms
            } else if (chunkRms < runningNoiseFloorRms) {
                runningNoiseFloorRms = runningNoiseFloorRms * 0.72f + chunkRms * 0.28f
            } else if (chunkRms < runningNoiseFloorRms * 1.6f) {
                runningNoiseFloorRms = runningNoiseFloorRms * 0.96f + chunkRms * 0.04f
            }

            // Track running speech energy peak (gently decaying so volume changes adapt naturally)
            runningSpeechPeakRms = maxOf(runningSpeechPeakRms * 0.992f, chunkRms)

            val peakBasedCutoff = if (runningSpeechPeakRms >= speechThreshold * 2.2f) {
                runningSpeechPeakRms * 0.24f
            } else {
                0f
            }
            val adaptiveThreshold = maxOf(
                speechThreshold,
                runningNoiseFloorRms * 1.75f,
                peakBasedCutoff
            ).let { raw ->
                // Never raise cutoff above 38% of active speech peak so quiet syllables aren't cut
                if (runningSpeechPeakRms > speechThreshold * 2.0f) {
                    minOf(raw, runningSpeechPeakRms * 0.38f)
                } else {
                    raw
                }
            }

            val isActiveSpeech = chunkRms >= adaptiveThreshold
            if (isActiveSpeech) {
                // Tolerate a single brief low-energy breath/inhale chunk once already inside a pause
                val isBriefLowBreath = pauseHasSpeech &&
                    pauseTrailingSilenceSamples >= PAUSE_GLITCH_MIN_SILENCE_SAMPLES &&
                    !pauseBriefGlitchUsed &&
                    runningSpeechPeakRms > 0f &&
                    chunkRms < runningSpeechPeakRms * 0.45f
                if (isBriefLowBreath) {
                    pauseBriefGlitchUsed = true
                    pauseSpeechAccumSamples += sampleCount
                    pauseTrailingSilenceSamples += sampleCount
                } else {
                    pauseHasSpeech = true
                    pauseSpeechAccumSamples += sampleCount
                    pauseTrailingSilenceSamples = 0
                    pauseBriefGlitchUsed = false
                    return false
                }
            } else {
                if (!pauseHasSpeech) return false
                pauseSpeechAccumSamples += sampleCount
                pauseTrailingSilenceSamples += sampleCount
                pauseBriefGlitchUsed = false
            }

            if (pauseTrailingSilenceSamples > diagMaxSilenceSamples) {
                diagMaxSilenceSamples = pauseTrailingSilenceSamples
            }
            val requiredSilenceSamples = if (pauseSpeechAccumSamples >= PAUSE_LONG_MONOLOGUE_SAMPLES) {
                minOf(pauseSilenceSamples, PAUSE_LONG_MONOLOGUE_SILENCE_SAMPLES)
            } else {
                pauseSilenceSamples
            }
            if (pauseSpeechAccumSamples >= pauseMinSpeechSamples &&
                pauseTrailingSilenceSamples >= requiredSilenceSamples
            ) {
                pauseHasSpeech = false
                pauseSpeechAccumSamples = 0
                pauseTrailingSilenceSamples = 0
                pauseBriefGlitchUsed = false
                pauseFlushCount++
                return true
            }
            return false
        }

        fun bindConfig(cfg: HaasConfig) {
            left = cfg.streamLeft
            chunk = requestedChunk.coerceIn(1, 2)
            right = requestedRight.coerceIn(cfg.minRight, cfg.maxRight)
            perFrame = cfg.mel.hop * cfg.subsampling
            leftSamples = left * perFrame
            chunkSamples = chunk * perFrame
            rightSamples = right * perFrame
            minSamples = 2 * cfg.mel.hop
            val idx = cfg.modes.indexOf(requestedMode)
            modeIndex = if (idx >= 0) idx else 0
            resetDecoderState(cfg)
            isConfigBound = true
        }

        fun resetDecoderState(cfg: HaasConfig) {
            if (decoderState.size != cfg.stateSize) {
                decoderState = FloatArray(cfg.stateSize)
            } else {
                decoderState.fill(0f)
            }
            predProj = null
            timeJump = 0
            labels.clear()
        }

        fun appendAudio(samples: FloatArray) {
            val needed = audioLen + samples.size
            if (needed > audioBuf.size) {
                var newCap = audioBuf.size * 2
                while (newCap < needed) newCap *= 2
                audioBuf = audioBuf.copyOf(newCap)
            }
            System.arraycopy(samples, 0, audioBuf, audioLen, samples.size)
            audioLen = needed
            received += samples.size
        }

        fun copyAllAudio(): FloatArray {
            return audioBuf.copyOf(audioLen)
        }

        fun isReadyForStep(): Boolean {
            return isConfigBound && !done && received > decoded + chunkSamples + rightSamples
        }

        fun copyRange(startSample: Int, stopSample: Int): FloatArray {
            val relStart = (startSample - base).coerceIn(0, audioLen)
            val relStop = (stopSample - base).coerceIn(relStart, audioLen)
            val len = relStop - relStart
            val slice = FloatArray(len)
            if (len > 0) {
                System.arraycopy(audioBuf, relStart, slice, 0, len)
            }
            return slice
        }

        fun trimBefore(keepSample: Int) {
            if (keepSample <= base) return
            val drop = (keepSample - base).coerceAtMost(audioLen)
            if (drop <= 0) return
            val remaining = audioLen - drop
            if (remaining > 0) {
                System.arraycopy(audioBuf, drop, audioBuf, 0, remaining)
            }
            audioLen = remaining
            base += drop
        }

        fun getOrCreateMasks(tEnc: Int, offset: Int, convRightPad: Int): StreamingMasks {
            val key = (tEnc.toLong() shl 32) or (offset.toLong() and 0xFFFF_FFFFL)
            val cached = cachedMasks
            if (cached != null && cachedMaskKey == key) {
                return cached
            }
            val computed = buildStreamingMasks(tEnc, left, chunk, right, offset, convRightPad)
            cachedMaskKey = key
            cachedMasks = computed
            return computed
        }
    }

    internal data class HaasConfig(
        val sampleRate: Int,
        val mel: HaasMelFrontend.MelConfig,
        val subsampling: Int,
        val jointDim: Int,
        val blankId: Int,
        val durations: IntArray,
        val maxSymbols: Int,
        val stateSize: Int,
        val modes: List<String>,
        val speakerEmbeddingDim: Int?,
        val streamLeft: Int,
        val streamChunk: Int,
        val streamRight: Int,
        val minRight: Int,
        val maxRight: Int,
        val convRightPad: Int,
        val punctuation: List<String>
    ) {
        companion object {
            fun fromFile(file: File): HaasConfig {
                val root = JSONObject(file.readText(Charsets.UTF_8))
                val melObj = root.getJSONObject("mel")
                val mel = HaasMelFrontend.MelConfig(
                    nFft = melObj.getInt("n_fft"),
                    hop = melObj.getInt("hop"),
                    preemph = melObj.getDouble("preemph").toFloat(),
                    logGuard = melObj.getDouble("log_guard").toFloat(),
                    stdEps = melObj.getDouble("std_eps").toFloat(),
                    nMels = melObj.getInt("n_mels")
                )

                val durArr = root.getJSONArray("durations")
                val durations = IntArray(durArr.length()) { durArr.getInt(it) }

                val modesArr = root.optJSONArray("modes")
                val modes = ArrayList<String>()
                if (modesArr != null) {
                    for (i in 0 until modesArr.length()) modes.add(modesArr.getString(i))
                }
                if (modes.isEmpty()) modes.add("verbatim")

                val spkDim = if (root.isNull("speaker_embedding_dim")) {
                    null
                } else {
                    root.optInt("speaker_embedding_dim", 0).takeIf { it > 0 }
                }

                val streamObj = root.getJSONObject("streaming")
                val rightsArr = streamObj.optJSONArray("rights")
                var minR = 0
                var maxR = 13
                if (rightsArr != null && rightsArr.length() > 0) {
                    minR = Int.MAX_VALUE
                    maxR = Int.MIN_VALUE
                    for (i in 0 until rightsArr.length()) {
                        val v = rightsArr.getInt(i)
                        if (v < minR) minR = v
                        if (v > maxR) maxR = v
                    }
                }

                val punctArr = root.optJSONArray("punctuation")
                val punct = ArrayList<String>()
                if (punctArr != null) {
                    for (i in 0 until punctArr.length()) punct.add(punctArr.getString(i))
                }

                return HaasConfig(
                    sampleRate = root.optInt("sample_rate", 16000),
                    mel = mel,
                    subsampling = root.optInt("subsampling", 8),
                    jointDim = root.optInt("joint_dim", 640),
                    blankId = root.getInt("blank_id"),
                    durations = durations,
                    maxSymbols = root.optInt("max_symbols", 10),
                    stateSize = root.getInt("state_size"),
                    modes = modes,
                    speakerEmbeddingDim = spkDim,
                    streamLeft = streamObj.optInt("left", 70),
                    streamChunk = streamObj.optInt("chunk", 2),
                    streamRight = streamObj.optInt("right", 8),
                    minRight = minR,
                    maxRight = maxR,
                    convRightPad = streamObj.optInt("conv_right_pad", 4),
                    punctuation = punct
                )
            }
        }
    }

    companion object {
        private const val TAG = "HaasOnnxEngine"

        fun isSingletonLoaded(): Boolean = HaasRuntimePool.isLoaded()

        fun releaseSpeakerSessionAsync() {
            HaasRuntimePool.worker.execute {
                HaasRuntimePool.closeSpeakerSessionLocked()
            }
        }

        private const val PCM16_INV_SCALE = 1.0f / 32768.0f
        private const val DEFAULT_CONV_RIGHT_PAD = 4
        private const val BATCH_MAX_SINGLE_SEC = 25
        private const val BATCH_CHUNK_SEC = 20
        private const val SPEAKER_GATE_MIN_SAMPLES = 16_000 * 45 / 100 // 0.45s min for reliable ReDimNet2 voiceprint
        private const val SPEAKER_GATE_SINGLE_MAX_SEC = 2.4f
        private const val SPEAKER_GATE_WINDOW_SEC = 1.6f
        private const val WHISPER_GATE_RELAX = 0.05f

        /**
         * Selects up to 2 compact representative audio windows for fast (~45ms) ReDimNet2 speaker
         * verification. On clips <= 3.5s returns the whole trimmed clip; on longer clips returns
         * two non-overlapping 2.5s windows (from first half & second half) so even if TV played
         * before the user spoke, the user's segment still passes the gate.
         */
        internal fun selectSpeakerGateWindows(audio: FloatArray, sampleRate: Int): List<FloatArray> {
            val singleMax = (sampleRate * SPEAKER_GATE_SINGLE_MAX_SEC).toInt().coerceAtLeast(1)
            if (audio.size <= singleMax) {
                return listOf(audio)
            }
            val winLen = (sampleRate * SPEAKER_GATE_WINDOW_SEC).toInt().coerceAtMost(audio.size / 2).coerceAtLeast(1)
            val firstWin = audio.copyOfRange(0, winLen)
            val secondStart = (audio.size - winLen).coerceAtLeast(winLen)
            val secondWin = audio.copyOfRange(secondStart, audio.size)
            return listOf(firstWin, secondWin)
        }
        private const val PAUSE_MIN_SPEECH_SAMPLES = 16_000 * 11 / 10 // 1.1s minimum speech before pause split (explicit live-commit)
        private const val PAUSE_SILENCE_SAMPLES = 16_000 * 50 / 100   // 0.50s breath pause triggers async slice
        private const val PREFETCH_PAUSE_MIN_SPEECH_SAMPLES = 16_000 * 6       // 6.0s speech before invisible background prefetch (keep short/medium utterances full-context!)
        private const val PREFETCH_PAUSE_SILENCE_SAMPLES = 16_000 * 50 / 100   // 0.50s natural sentence pause for clean prefetch
        private const val PAUSE_GLITCH_MIN_SILENCE_SAMPLES = 16_000 * 18 / 100 // 0.18s into pause before tolerating a single breath glitch
        private const val PAUSE_LONG_MONOLOGUE_SAMPLES = 16_000 * 8            // 8s continuous speech -> trigger at next 0.30s clause dip
        private const val PAUSE_LONG_MONOLOGUE_SILENCE_SAMPLES = 16_000 * 30 / 100
        private const val PAUSE_NORMAL_RMS_THRESHOLD = 0.012f
        private const val PAUSE_WHISPER_RMS_THRESHOLD = 0.0045f
        private const val SILENCE_FRAME_MS = 20
        private const val SILENCE_PAD_MS = 220
        private const val SILENCE_TRAILING_PAD_MS = 350
        private const val WHISPER_SILENCE_PAD_MS = 350
        private const val WHISPER_SILENCE_TRAILING_PAD_MS = 400
        private const val SILENCE_RMS_THRESHOLD = 0.0035f
        private const val SILENCE_MAX_ADAPTIVE_THRESHOLD = 0.015f
        private const val WHISPER_SILENCE_RMS_THRESHOLD = 0.0012f
        private const val WHISPER_MAX_ADAPTIVE_THRESHOLD = 0.0055f

        /**
         * Conservatively trims ONLY true leading/trailing ambient silence (keeping generous
         * padding on both ends). Uses a strictly capped noise-floor threshold NEVER tied to
         * speech peak loudness, so a loud burst in the first half can NEVER clip quieter
         * conversational speech in the second half.
         */
        internal fun trimOuterSilence(
            audio: FloatArray,
            sampleRate: Int,
            whisperMode: Boolean = false
        ): FloatArray {
            val frameLen = (sampleRate * SILENCE_FRAME_MS) / 1000
            if (frameLen <= 0 || audio.size < frameLen * 6) return audio
            val baseThreshold = if (whisperMode) WHISPER_SILENCE_RMS_THRESHOLD else SILENCE_RMS_THRESHOLD
            val maxAdaptive = if (whisperMode) WHISPER_MAX_ADAPTIVE_THRESHOLD else SILENCE_MAX_ADAPTIVE_THRESHOLD
            val leadPadMs = if (whisperMode) WHISPER_SILENCE_PAD_MS else SILENCE_PAD_MS
            val trailPadMs = if (whisperMode) WHISPER_SILENCE_TRAILING_PAD_MS else SILENCE_TRAILING_PAD_MS
            val nFrames = audio.size / frameLen
            val frameRms = FloatArray(nFrames)
            for (f in 0 until nFrames) {
                val base = f * frameLen
                var sumSq = 0.0
                for (i in 0 until frameLen) {
                    val v = audio[base + i].toDouble()
                    sumSq += v * v
                }
                frameRms[f] = sqrt(sumSq / frameLen).toFloat()
            }

            val sortedRms = frameRms.copyOf().apply { sort() }
            val noiseFloor = sortedRms[(nFrames * 10) / 100]
            val peakRms = sortedRms[((nFrames * 95) / 100).coerceAtMost(nFrames - 1)]
            if (peakRms < baseThreshold) return FloatArray(0)

            // Strictly bound adaptive threshold to just above ambient floor (capped at 0.015f / 0.0055f)
            // so a loud first half never raises the cutoff above a quieter second half!
            val noiseMult = if (whisperMode) 1.5f else 1.7f
            val rmsThreshold = if (peakRms > noiseFloor * 2.2f) {
                maxOf(baseThreshold, minOf(noiseFloor * noiseMult, maxAdaptive, peakRms * 0.25f))
            } else {
                baseThreshold
            }

            // Require 2 consecutive active frames (40ms) or a strong frame (>= 2.5x threshold)
            // so isolated 20ms finger-tap clicks at start/end never defeat silence trimming.
            val strongThreshold = rmsThreshold * 2.5f
            var firstActive = -1
            var lastActive = -1
            for (f in 0 until nFrames) {
                val curr = frameRms[f]
                val isSpeechFrame = curr >= strongThreshold || (
                    curr >= rmsThreshold && (
                        (f + 1 < nFrames && frameRms[f + 1] >= rmsThreshold) ||
                            (f > 0 && frameRms[f - 1] >= rmsThreshold)
                        )
                    )
                if (isSpeechFrame) {
                    if (firstActive < 0) firstActive = f
                    lastActive = f
                }
            }
            if (firstActive < 0) return FloatArray(0)
            val leadPadSamples = (sampleRate * leadPadMs) / 1000
            val trailPadSamples = (sampleRate * trailPadMs) / 1000
            val startSample = maxOf(0, firstActive * frameLen - leadPadSamples)
            val endSample = minOf(audio.size, (lastActive + 1) * frameLen + trailPadSamples)
            if (startSample == 0 && endSample == audio.size) return audio
            return audio.copyOfRange(startSample, endSample)
        }

        /**
         * Exact Kotlin port of `_make_streaming_masks` from `Haas-ASR/ondevice/onnx/run.py`,
         * using `Math.floorDiv` to match Python's floor division for `t < rem`.
         */
        internal fun buildStreamingMasks(
            tEnc: Int,
            left: Int,
            chunk: Int,
            right: Int,
            offset: Int,
            convRightPad: Int
        ): StreamingMasks {
            val rem = Math.floorMod(offset, chunk)
            val attnMask = FloatArray(tEnc * tEnc)
            val endPerT = IntArray(tEnc)

            for (t in 0 until tEnc) {
                val cStart = Math.floorDiv(t - rem, chunk) * chunk + rem
                val start = maxOf(0, cStart - left)
                val end = cStart + chunk - 1 + right
                endPerT[t] = end
                val rowOff = t * tEnc
                for (j in 0 until tEnc) {
                    attnMask[rowOff + j] = if (j in start..end) 0.0f else -1e9f
                }
            }

            if (convRightPad <= 0 || right >= convRightPad) {
                return StreamingMasks(attnMask, null)
            }

            val convMask = FloatArray(convRightPad * tEnc)
            for (o in 1..convRightPad) {
                val rowOff = (o - 1) * tEnc
                for (t in 0 until tEnc) {
                    val idx = t + o
                    convMask[rowOff + t] = if (idx > endPerT[t] && idx < tEnc) 1.0f else 0.0f
                }
            }
            return StreamingMasks(attnMask, convMask)
        }
    }
}
