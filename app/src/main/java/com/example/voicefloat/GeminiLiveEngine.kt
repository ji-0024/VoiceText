package com.example.voicefloat

import android.os.Handler
import android.os.Looper

/**
 * Online ASR engine backed by Gemini Live API (`BidiGenerateContent` WebSocket).
 *
 * Prioritizes WebSocket pre-warming on keyboard open and immediate audio capture
 * with initial chunk queueing while handshake completes.
 */
class GeminiLiveEngine(
    private val prefs: Prefs
) : AsrEngine {

    override val engineId: String = AsrEngine.ENGINE_GEMINI_LIVE
    override val displayName: String = "Gemini"
    override val isOffline: Boolean = false
    override val isReady: Boolean
        get() = prefs.apiKey.isNotBlank()

    private val mainHandler = Handler(Looper.getMainLooper())
    private val lock = Any()

    private var activeClient: LiveTranscribeClient? = null
    private var prewarmedClient: LiveTranscribeClient? = null
    private var activeOnFinal: ((String) -> Unit)? = null
    private var lastSessionWasPrewarmed: Boolean = false

    private val prewarmExpiryRunnable = Runnable {
        releasePrewarmedClient()
    }

    fun wasLastSessionPrewarmed(): Boolean = lastSessionWasPrewarmed

    /**
     * When `enablePostFormat` is false, use Live SMART_MODE directly when enabled
     * so punctuation/readability stay strong without extra REST round-trip latency.
     */
    private fun effectiveLiveSmartMode(): Boolean {
        return prefs.enableSmartMode && !prefs.enablePostFormat
    }

    override fun prepare(onReady: () -> Unit, onError: (String) -> Unit) {
        val apiKey = prefs.apiKey.trim()
        if (apiKey.isEmpty()) {
            onError("Gemini APIキーが未設定です（右上の⚙から入力）")
            return
        }

        val liveModel = prefs.liveModelName
        val customDict = prefs.getCustomDictionaryTerms()
        val smartMode = effectiveLiveSmartMode()

        synchronized(lock) {
            val existing = prewarmedClient
            if (existing == null || !existing.isReusableFor(apiKey, liveModel, customDict, smartMode)) {
                existing?.cancel()
                val fresh = LiveTranscribeClient()
                prewarmedClient = fresh
                fresh.prewarm(
                    apiKey = apiKey,
                    modelName = liveModel,
                    customDictionary = customDict,
                    smartMode = smartMode
                )
            }
        }
        if (prefs.enablePostFormat) {
            LiveTranscribeClient.prewarmRestPool(apiKey, prefs.formatModelName)
        }
        mainHandler.removeCallbacks(prewarmExpiryRunnable)
        mainHandler.postDelayed(prewarmExpiryRunnable, PREWARM_IDLE_TTL_MS)
        onReady()
    }

    override fun startSession(
        customTerms: List<String>,
        contextAppPackage: String?,
        onPartial: (String) -> Unit,
        onFinal: (String) -> Unit,
        onError: (String) -> Unit
    ) {
        val apiKey = prefs.apiKey.trim()
        if (apiKey.isEmpty()) {
            onError("Gemini APIキーが未設定です（右上の⚙から入力）")
            return
        }

        mainHandler.removeCallbacks(prewarmExpiryRunnable)
        val liveModel = prefs.liveModelName
        val smartMode = effectiveLiveSmartMode()

        val clientToUse: LiveTranscribeClient
        var promotedReady = false
        synchronized(lock) {
            activeClient?.cancel()
            activeOnFinal = onFinal

            val warm = prewarmedClient
            if (warm != null && warm.isReusableFor(apiKey, liveModel, customTerms, smartMode)) {
                prewarmedClient = null
                clientToUse = warm
                activeClient = clientToUse
                promotedReady = clientToUse.promotePrewarmedSession(
                    onConnected = {},
                    onPartialText = onPartial,
                    onError = onError
                )
            } else {
                warm?.cancel()
                prewarmedClient = null
                clientToUse = LiveTranscribeClient()
                activeClient = clientToUse
                clientToUse.connect(
                    apiKey = apiKey,
                    modelName = liveModel,
                    customDictionary = customTerms,
                    smartMode = smartMode,
                    onConnected = {},
                    onPartialText = onPartial,
                    onError = onError
                )
            }
            lastSessionWasPrewarmed = promotedReady
        }
    }

    override fun pushAudioChunk(pcm16kMono: ByteArray) {
        val client = synchronized(lock) { activeClient } ?: return
        client.sendAudioChunk(pcm16kMono)
    }

    override fun finishSession() {
        val client: LiveTranscribeClient?
        val onFinalCb: ((String) -> Unit)?
        synchronized(lock) {
            client = activeClient
            onFinalCb = activeOnFinal
            activeClient = null
            activeOnFinal = null
        }
        if (client == null) {
            onFinalCb?.invoke("")
            return
        }
        client.finishAndGetFinalText(timeoutMs = FINALIZE_TIMEOUT_MS) { rawText ->
            onFinalCb?.invoke(rawText)
        }
    }

    override fun cancelSession() {
        val client = synchronized(lock) {
            val c = activeClient
            activeClient = null
            activeOnFinal = null
            c
        }
        client?.cancel()
    }

    override fun release() {
        mainHandler.removeCallbacks(prewarmExpiryRunnable)
        cancelSession()
        releasePrewarmedClient()
    }

    private fun releasePrewarmedClient() {
        val warm = synchronized(lock) {
            val w = prewarmedClient
            prewarmedClient = null
            w
        }
        warm?.cancel()
    }

    companion object {
        private const val FINALIZE_TIMEOUT_MS = 1800L
        private const val PREWARM_IDLE_TTL_MS = 90_000L
    }
}
