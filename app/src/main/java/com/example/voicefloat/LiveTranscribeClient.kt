package com.example.voicefloat

import android.os.SystemClock
import android.util.Base64
import android.util.Log
import okhttp3.Call
import okhttp3.Callback
import okhttp3.ConnectionPool
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.URLEncoder
import java.util.ArrayDeque
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Manages bidirectional WebSocket streaming with Gemini Live API (`BidiGenerateContent`)
 * using Manual VAD (`activityStart` / `activityEnd`) for instant turn finalization without
 * silence-timeout hangs, plus SSE streaming REST post-formatting (`streamGenerateContent?alt=sse`).
 */
class LiveTranscribeClient {

    private val lock = Any()
    private val pendingAudioQueue = ArrayDeque<ByteArray>()
    private val finalizedBuffer = StringBuilder()
    private val fallbackModelBuffer = StringBuilder()

    private var latestInterim: String = ""
    private var webSocket: WebSocket? = null
    private var isSmartMode: Boolean = false
    private var isSetupComplete: Boolean = false
    private var isFinishing: Boolean = false
    private var isClosedOrFailed: Boolean = false
    private var isCanceled: Boolean = false
    private var activityStartSent: Boolean = false
    private var activityEndSent: Boolean = false
    private var isPrewarmOnly: Boolean = false
    private var hasReceivedAudio: Boolean = false
    private var finishRequestedAtMs: Long = 0L

    private var configKey: String = ""

    private var onConnectedCallback: (() -> Unit)? = null
    private var onPartialCallback: ((String) -> Unit)? = null
    private var onTurnFinalizedCallback: ((String) -> Unit)? = null
    private var onErrorCallback: ((String) -> Unit)? = null
    private var onFinalCallback: ((String) -> Unit)? = null

    private val finalDispatched = AtomicBoolean(false)
    private val errorDispatched = AtomicBoolean(false)

    private var timeoutFuture: ScheduledFuture<*>? = null
    private var graceFuture: ScheduledFuture<*>? = null

    /**
     * Opens and completes `setupComplete` in the background before the user taps record,
     * eliminating DNS/TCP/TLS/WebSocket handshake latency at record start.
     */
    fun prewarm(
        apiKey: String,
        modelName: String,
        customDictionary: List<String>,
        smartMode: Boolean
    ) {
        val cleanKey = apiKey.trim()
        if (cleanKey.isEmpty()) return
        openSocketInternal(
            apiKey = cleanKey,
            modelName = modelName,
            customDictionary = customDictionary,
            smartMode = smartMode,
            prewarmOnly = true,
            onConnected = {},
            onPartialText = {},
            onTurnFinalized = {},
            onError = {}
        )
    }

    fun isReusableFor(
        apiKey: String,
        modelName: String,
        customDictionary: List<String>,
        smartMode: Boolean
    ): Boolean {
        val desired = buildConfigKey(apiKey, modelName, customDictionary, smartMode)
        synchronized(lock) {
            return !isCanceled &&
                !isClosedOrFailed &&
                !isFinishing &&
                !hasReceivedAudio &&
                !activityStartSent &&
                webSocket != null &&
                configKey == desired
        }
    }

    /**
     * Promotes a pre-warmed connection to an active recording session and immediately signals
     * `activityStart` if `setupComplete` has already completed (0ms start latency).
     */
    fun promotePrewarmedSession(
        onConnected: () -> Unit = {},
        onPartialText: (String) -> Unit = {},
        onTurnFinalized: (String) -> Unit = {},
        onError: (String) -> Unit = {}
    ): Boolean {
        val alreadyReady: Boolean
        val wsToStart: WebSocket?
        synchronized(lock) {
            isPrewarmOnly = false
            onConnectedCallback = onConnected
            onPartialCallback = onPartialText
            onTurnFinalizedCallback = onTurnFinalized
            onErrorCallback = onError
            alreadyReady = isSetupComplete
            if (alreadyReady && webSocket != null && !activityStartSent) {
                activityStartSent = true
                wsToStart = webSocket
            } else {
                wsToStart = null
            }
        }
        wsToStart?.send(ACTIVITY_START_JSON)
        if (alreadyReady) {
            onConnected()
        }
        return alreadyReady
    }

    fun connect(
        apiKey: String,
        modelName: String,
        customDictionary: List<String>,
        smartMode: Boolean,
        onConnected: () -> Unit = {},
        onPartialText: (String) -> Unit = {},
        onTurnFinalized: (String) -> Unit = {},
        onError: (String) -> Unit = {}
    ) {
        val cleanKey = apiKey.trim()
        if (cleanKey.isEmpty()) {
            onError("Gemini APIキーが設定されていません")
            return
        }
        openSocketInternal(
            apiKey = cleanKey,
            modelName = modelName,
            customDictionary = customDictionary,
            smartMode = smartMode,
            prewarmOnly = false,
            onConnected = onConnected,
            onPartialText = onPartialText,
            onTurnFinalized = onTurnFinalized,
            onError = onError
        )
    }

    private fun openSocketInternal(
        apiKey: String,
        modelName: String,
        customDictionary: List<String>,
        smartMode: Boolean,
        prewarmOnly: Boolean,
        onConnected: () -> Unit,
        onPartialText: (String) -> Unit,
        onTurnFinalized: (String) -> Unit,
        onError: (String) -> Unit
    ) {
        val normalizedModel = normalizeModelResource(modelName)
        val encodedKey = URLEncoder.encode(apiKey, "UTF-8")
        val url = "$LIVE_WS_BASE_URL?key=$encodedKey"
        val keySignature = buildConfigKey(apiKey, modelName, customDictionary, smartMode)

        synchronized(lock) {
            resetStateLocked()
            isSmartMode = smartMode
            isPrewarmOnly = prewarmOnly
            configKey = keySignature
            onConnectedCallback = onConnected
            onPartialCallback = onPartialText
            onTurnFinalizedCallback = onTurnFinalized
            onErrorCallback = onError
        }

        val request = Request.Builder()
            .url(url)
            .build()

        val setupJson = buildSetupMessage(normalizedModel, customDictionary, smartMode)

        val ws = sharedClient.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (isCanceled) {
                    webSocket.close(1000, "Canceled")
                    return
                }
                val sent = webSocket.send(setupJson)
                if (!sent) {
                    handleConnectionFailure("セットアップメッセージの送信に失敗しました")
                }
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                handleServerMessage(text)
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                handleServerMessage(bytes.utf8())
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
                handleSocketTerminated(code, reason)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                handleSocketTerminated(code, reason)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                val httpCode = response?.code
                val detail = when {
                    httpCode != null -> "通信エラー (HTTP $httpCode)"
                    !t.message.isNullOrBlank() -> "通信エラー: ${sanitizeError(t.message!!)}"
                    else -> "WebSocket接続に失敗しました"
                }
                Log.w(TAG, "WebSocket failure: $detail")
                handleConnectionFailure(detail)
            }
        })

        synchronized(lock) {
            if (isCanceled) {
                ws.close(1000, "Canceled")
            } else {
                webSocket = ws
            }
        }
    }

    /**
     * Queues PCM audio while setup is in flight (preventing front-word truncation)
     * or sends immediately once setup + activityStart are complete.
     */
    fun sendAudioChunk(pcmBytes: ByteArray) {
        if (pcmBytes.isEmpty()) return

        val wsToSend: WebSocket?
        val sendStartFirst: Boolean
        synchronized(lock) {
            if (isCanceled || isClosedOrFailed || isFinishing) return
            hasReceivedAudio = true
            if (!isSetupComplete || webSocket == null) {
                if (pendingAudioQueue.size >= MAX_PENDING_CHUNKS) {
                    pendingAudioQueue.removeFirst()
                }
                pendingAudioQueue.addLast(pcmBytes)
                return
            }
            sendStartFirst = !activityStartSent
            if (sendStartFirst) {
                activityStartSent = true
            }
            wsToSend = webSocket
        }

        if (wsToSend != null) {
            if (sendStartFirst) {
                wsToSend.send(ACTIVITY_START_JSON)
            }
            wsToSend.send(buildAudioChunkMessage(pcmBytes))
        }
    }

    /**
     * Signals explicit end of speech (`activityEnd: {}` per Manual VAD) so the server
     * finalizes and emits `inputTranscription` + `turnComplete` immediately without waiting
     * for any silence timeout.
     */
    fun finishAndGetFinalText(
        timeoutMs: Long = DEFAULT_FINALIZE_TIMEOUT_MS,
        onFinalText: (String) -> Unit
    ) {
        val immediateResult: String?
        var wsToFlush: WebSocket? = null
        var queuedChunks: List<ByteArray> = emptyList()
        var sendStartFirst = false
        var shouldSendActivityEnd = false

        synchronized(lock) {
            if (isCanceled) return
            isFinishing = true
            isPrewarmOnly = false
            finishRequestedAtMs = SystemClock.uptimeMillis()
            onFinalCallback = onFinalText

            if (isClosedOrFailed) {
                immediateResult = buildTranscriptLocked()
            } else {
                immediateResult = null
                if (isSetupComplete && webSocket != null) {
                    wsToFlush = webSocket
                    if (!activityStartSent) {
                        activityStartSent = true
                        sendStartFirst = true
                    }
                    if (pendingAudioQueue.isNotEmpty()) {
                        queuedChunks = pendingAudioQueue.toList()
                        pendingAudioQueue.clear()
                    }
                    if (!activityEndSent) {
                        activityEndSent = true
                        shouldSendActivityEnd = true
                    }
                }
                val hasTextAlready = finalizedBuffer.isNotEmpty() || latestInterim.isNotEmpty()
                val effectiveTimeout = if (hasTextAlready) minOf(timeoutMs, FAST_FINALIZE_TIMEOUT_MS) else timeoutMs
                scheduleTimeoutLocked(effectiveTimeout)
            }
        }

        if (immediateResult != null) {
            dispatchFinal(immediateResult, closeSocket = false)
            return
        }

        val ws = wsToFlush
        if (ws != null) {
            if (sendStartFirst) {
                ws.send(ACTIVITY_START_JSON)
            }
            for (chunk in queuedChunks) {
                ws.send(buildAudioChunkMessage(chunk))
            }
            if (shouldSendActivityEnd) {
                ws.send(ACTIVITY_END_JSON)
            }
        }
    }

    fun cancel() {
        val ws: WebSocket?
        synchronized(lock) {
            isCanceled = true
            isClosedOrFailed = true
            pendingAudioQueue.clear()
            cancelTimersLocked()
            ws = webSocket
            webSocket = null
        }
        try {
            ws?.close(1000, "Canceled")
        } catch (_: Throwable) {
        }
    }

    private fun handleServerMessage(rawJson: String) {
        if (isCanceled || rawJson.isBlank()) return

        val json = try {
            JSONObject(rawJson)
        } catch (_: Throwable) {
            Log.w(TAG, "Failed to parse Live API JSON message")
            return
        }

        val errorObj = json.optJSONObject("error")
        if (errorObj != null) {
            val msg = errorObj.optString("message").ifBlank { "APIエラーが発生しました" }
            handleConnectionFailure(msg)
            return
        }

        if (json.has("setupComplete")) {
            handleSetupComplete()
        }

        val serverContent = json.optJSONObject("serverContent") ?: return

        var partialToNotify: String? = null
        var turnFinalizedToNotify: String? = null
        var finalToDispatchNow: String? = null
        var scheduleGrace = false

        synchronized(lock) {
            if (isCanceled) return

            val interimObj = serverContent.optJSONObject("interimInputTranscription")
            if (interimObj != null) {
                val interimText = interimObj.optString("text", "")
                latestInterim = interimText
                partialToNotify = buildTranscriptLocked()
            }

            val finalObj = serverContent.optJSONObject("inputTranscription")
            if (finalObj != null) {
                val finalText = finalObj.optString("text", "")
                if (finalText.isNotEmpty()) {
                    if (isSmartMode) {
                        finalizedBuffer.setLength(0)
                        finalizedBuffer.append(finalText)
                    } else {
                        appendSegmentLocked(finalizedBuffer, finalText)
                    }
                }
                latestInterim = ""
                val current = buildTranscriptLocked()
                partialToNotify = current
                if (isFinishing) {
                    scheduleGrace = true
                } else if (current.isNotEmpty()) {
                    turnFinalizedToNotify = current
                }
            }

            val modelTurn = serverContent.optJSONObject("modelTurn")
            if (modelTurn != null) {
                val parts = modelTurn.optJSONArray("parts")
                if (parts != null) {
                    for (i in 0 until parts.length()) {
                        val partText = parts.optJSONObject(i)?.optString("text", "").orEmpty()
                        if (partText.isNotEmpty()) {
                            appendSegmentLocked(fallbackModelBuffer, partText)
                        }
                    }
                }
            }

            val turnDone = serverContent.optBoolean("turnComplete", false) ||
                serverContent.optBoolean("generationComplete", false)

            if (isFinishing && turnDone) {
                finalToDispatchNow = buildTranscriptLocked()
            } else if (isFinishing && scheduleGrace) {
                scheduleGraceLocked()
            }
        }

        if (partialToNotify != null) {
            onPartialCallback?.invoke(partialToNotify!!)
        }
        if (turnFinalizedToNotify != null) {
            onTurnFinalizedCallback?.invoke(turnFinalizedToNotify!!)
        }
        if (finalToDispatchNow != null) {
            dispatchFinal(finalToDispatchNow!!, closeSocket = true)
        }
    }

    private fun handleSetupComplete() {
        val ws: WebSocket?
        val chunksToFlush: List<ByteArray>
        val shouldSendStart: Boolean
        val shouldSendEnd: Boolean
        val connectedCb: (() -> Unit)?
        val prewarmOnly: Boolean

        synchronized(lock) {
            if (isCanceled || isSetupComplete) return
            isSetupComplete = true
            prewarmOnly = isPrewarmOnly
            ws = webSocket
            chunksToFlush = pendingAudioQueue.toList()
            pendingAudioQueue.clear()

            shouldSendStart = !prewarmOnly && !activityStartSent
            if (shouldSendStart) {
                activityStartSent = true
            }
            shouldSendEnd = isFinishing && !activityEndSent
            if (shouldSendEnd) {
                activityEndSent = true
            }
            connectedCb = onConnectedCallback
        }

        if (ws != null) {
            if (shouldSendStart) {
                ws.send(ACTIVITY_START_JSON)
            }
            for (chunk in chunksToFlush) {
                ws.send(buildAudioChunkMessage(chunk))
            }
            if (shouldSendEnd) {
                ws.send(ACTIVITY_END_JSON)
            }
        }

        if (!prewarmOnly) {
            connectedCb?.invoke()
        }
    }

    private fun handleSocketTerminated(code: Int, reason: String) {
        val textSoFar: String
        val finishing: Boolean
        val prewarmOnly: Boolean
        synchronized(lock) {
            if (isCanceled) return
            isClosedOrFailed = true
            finishing = isFinishing
            prewarmOnly = isPrewarmOnly
            textSoFar = buildTranscriptLocked()
        }

        if (prewarmOnly) return

        if (finishing || textSoFar.isNotEmpty()) {
            dispatchFinal(textSoFar, closeSocket = false)
        } else if (code != 1000) {
            val detail = if (reason.isNotBlank()) {
                "接続が切断されました (code=$code: ${sanitizeError(reason)})"
            } else {
                "接続が切断されました (code=$code)"
            }
            dispatchError(detail)
        }
    }

    private fun handleConnectionFailure(message: String) {
        val textSoFar: String
        val prewarmOnly: Boolean
        synchronized(lock) {
            if (isCanceled) return
            isClosedOrFailed = true
            prewarmOnly = isPrewarmOnly
            textSoFar = buildTranscriptLocked()
        }

        if (prewarmOnly) return

        if (textSoFar.isNotEmpty()) {
            dispatchFinal(textSoFar, closeSocket = false)
        } else {
            dispatchError(message)
        }
    }

    private fun scheduleTimeoutLocked(timeoutMs: Long) {
        timeoutFuture?.cancel(false)
        timeoutFuture = scheduler.schedule({
            val fallbackText = synchronized(lock) {
                if (isCanceled) return@schedule
                buildTranscriptLocked()
            }
            Log.i(PERF_TAG, "ASR finalize timeout (${timeoutMs}ms), returning len=${fallbackText.length}")
            dispatchFinal(fallbackText, closeSocket = true)
        }, timeoutMs.coerceAtLeast(200L), TimeUnit.MILLISECONDS)
    }

    private fun scheduleGraceLocked() {
        graceFuture?.cancel(false)
        graceFuture = scheduler.schedule({
            val text = synchronized(lock) {
                if (isCanceled) return@schedule
                buildTranscriptLocked()
            }
            dispatchFinal(text, closeSocket = true)
        }, FINAL_GRACE_MS, TimeUnit.MILLISECONDS)
    }

    private fun cancelTimersLocked() {
        timeoutFuture?.cancel(false)
        timeoutFuture = null
        graceFuture?.cancel(false)
        graceFuture = null
    }

    private fun dispatchFinal(text: String, closeSocket: Boolean) {
        if (!finalDispatched.compareAndSet(false, true)) return

        val cb: ((String) -> Unit)?
        val ws: WebSocket?
        val elapsedMs: Long
        synchronized(lock) {
            cancelTimersLocked()
            cb = onFinalCallback
            ws = if (closeSocket) webSocket else null
            elapsedMs = if (finishRequestedAtMs > 0L) SystemClock.uptimeMillis() - finishRequestedAtMs else -1L
            if (closeSocket) {
                webSocket = null
                isClosedOrFailed = true
            }
        }
        Log.i(PERF_TAG, "ASR stop->final: ${elapsedMs}ms (smart=$isSmartMode, len=${text.trim().length})")

        if (ws != null) {
            try {
                ws.close(1000, "Done")
            } catch (_: Throwable) {
            }
        }

        cb?.invoke(text.trim())
    }

    private fun dispatchError(message: String) {
        if (!errorDispatched.compareAndSet(false, true)) return
        val cb: ((String) -> Unit)?
        val ws: WebSocket?
        synchronized(lock) {
            cancelTimersLocked()
            cb = onErrorCallback
            ws = webSocket
            webSocket = null
            isClosedOrFailed = true
        }
        try {
            ws?.close(1000, "Error")
        } catch (_: Throwable) {
        }
        cb?.invoke(message)
    }

    private fun resetStateLocked() {
        cancelTimersLocked()
        pendingAudioQueue.clear()
        finalizedBuffer.setLength(0)
        fallbackModelBuffer.setLength(0)
        latestInterim = ""
        isSetupComplete = false
        isFinishing = false
        isClosedOrFailed = false
        isCanceled = false
        activityStartSent = false
        activityEndSent = false
        hasReceivedAudio = false
        finishRequestedAtMs = 0L
        finalDispatched.set(false)
        errorDispatched.set(false)
    }

    private fun buildTranscriptLocked(): String {
        val combined = StringBuilder()
        if (finalizedBuffer.isNotEmpty()) {
            combined.append(finalizedBuffer)
        }
        if (latestInterim.isNotEmpty()) {
            if (isSmartMode && combined.isNotEmpty() && latestInterim.startsWith(combined.toString())) {
                combined.setLength(0)
                combined.append(latestInterim)
            } else {
                appendSegmentLocked(combined, latestInterim)
            }
        }
        val primary = combined.toString().trim()
        if (primary.isNotEmpty()) {
            return primary
        }
        return fallbackModelBuffer.toString().trim()
    }

    private fun appendSegmentLocked(target: StringBuilder, segment: String) {
        if (segment.isEmpty()) return
        if (target.isNotEmpty()) {
            val prev = target[target.length - 1]
            val next = segment[0]
            if (isAsciiWordChar(prev) && isAsciiWordChar(next)) {
                target.append(' ')
            }
        }
        target.append(segment)
    }

    private fun isAsciiWordChar(c: Char): Boolean {
        return (c in 'a'..'z') || (c in 'A'..'Z') || (c in '0'..'9')
    }

    data class FormatContext(
        val appCategoryLabel: String = "",
        val textBeforeCursor: String = "",
        val selectedText: String = ""
    ) {
        val isEditMode: Boolean
            get() = selectedText.isNotBlank()

        companion object {
            val EMPTY = FormatContext()
        }
    }

    companion object {
        private const val TAG = "LiveTranscribeClient"
        const val PERF_TAG = "VoiceFloat-Perf"

        private const val LIVE_WS_BASE_URL =
            "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent"
        private const val REST_GENERATE_BASE_URL =
            "https://generativelanguage.googleapis.com/v1beta/models"

        private const val DEFAULT_FINALIZE_TIMEOUT_MS = 2000L
        private const val FAST_FINALIZE_TIMEOUT_MS = 900L
        private const val FINAL_GRACE_MS = 50L
        private const val REST_PREWARM_INTERVAL_MS = 120_000L
        private const val MAX_PENDING_CHUNKS = 300 // ~15 seconds of 50ms chunks

        private const val ACTIVITY_START_JSON =
            """{"realtimeInput":{"activityStart":{}}}"""
        private const val ACTIVITY_END_JSON =
            """{"realtimeInput":{"activityEnd":{}}}"""

        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        private val sharedPool = ConnectionPool(5, 3, TimeUnit.MINUTES)

        private val sharedClient: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectionPool(sharedPool)
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(0, TimeUnit.MILLISECONDS)
                .writeTimeout(10, TimeUnit.SECONDS)
                .pingInterval(20, TimeUnit.SECONDS)
                .build()
        }

        private val restClient: OkHttpClient by lazy {
            sharedClient.newBuilder()
                .readTimeout(12, TimeUnit.SECONDS)
                .callTimeout(15, TimeUnit.SECONDS)
                .build()
        }

        private val scheduler: ScheduledExecutorService by lazy {
            Executors.newSingleThreadScheduledExecutor { r ->
                Thread(r, "VoiceFloat-Timer").apply { isDaemon = true }
            }
        }

        @Volatile
        private var lastRestPrewarmMs: Long = 0L

        /**
         * Pre-warms the HTTP/2 TLS socket to `generativelanguage.googleapis.com` in the
         * shared REST connection pool so post-formatting has 0ms TCP/TLS handshake delay.
         */
        fun prewarmRestPool(apiKey: String, modelName: String) {
            val cleanKey = apiKey.trim()
            if (cleanKey.isEmpty()) return
            val now = SystemClock.uptimeMillis()
            if (now - lastRestPrewarmMs < REST_PREWARM_INTERVAL_MS) return
            lastRestPrewarmMs = now

            val cleanModel = modelName.trim().removePrefix("models/")
                .ifBlank { Prefs.DEFAULT_FORMAT_MODEL_NAME }
            val request = Request.Builder()
                .url("$REST_GENERATE_BASE_URL/$cleanModel")
                .header("x-goog-api-key", cleanKey)
                .get()
                .build()
            restClient.newCall(request).enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    lastRestPrewarmMs = 0L
                }

                override fun onResponse(call: Call, response: Response) {
                    response.close()
                }
            })
        }

        internal fun normalizeModelResource(modelName: String): String {
            val trimmed = modelName.trim().ifBlank { Prefs.DEFAULT_LIVE_MODEL_NAME }
            return if (trimmed.startsWith("models/")) trimmed else "models/$trimmed"
        }

        private fun buildConfigKey(
            apiKey: String,
            modelName: String,
            customDictionary: List<String>,
            smartMode: Boolean
        ): String {
            return "${apiKey.trim()}|${normalizeModelResource(modelName)}|$smartMode|${customDictionary.hashCode()}"
        }

        internal fun buildSetupMessage(
            normalizedModel: String,
            customDictionary: List<String>,
            smartMode: Boolean
        ): String {
            val transcriptionConfig = JSONObject().apply {
                put("languageCodes", JSONArray().apply { put("ja-JP") })
                if (smartMode) {
                    put("mode", "SMART")
                }
                if (customDictionary.isNotEmpty()) {
                    val vocabArray = JSONArray()
                    customDictionary.take(Prefs.MAX_CUSTOM_DICT_TERMS).forEach { term ->
                        vocabArray.put(term)
                    }
                    put("customVocabulary", vocabArray)
                }
            }

            // Use Manual VAD (`activityStart` / `activityEnd`) for push-to-talk / tap-to-stop
            // so Gemini Live finalizes the turn immediately on release with zero silence timeout.
            val realtimeInputConfig = JSONObject().apply {
                put(
                    "automaticActivityDetection",
                    JSONObject().apply {
                        put("disabled", true)
                    }
                )
            }

            val setup = JSONObject().apply {
                put("model", normalizedModel)
                put(
                    "generationConfig",
                    JSONObject().apply {
                        put("responseModalities", JSONArray().apply { put("TEXT") })
                    }
                )
                put("realtimeInputConfig", realtimeInputConfig)
                put("inputAudioTranscription", transcriptionConfig)
            }

            return JSONObject().apply {
                put("setup", setup)
            }.toString()
        }

        internal fun buildAudioChunkMessage(pcmBytes: ByteArray): String {
            val base64 = Base64.encodeToString(pcmBytes, Base64.NO_WRAP)
            return JSONObject().apply {
                put(
                    "realtimeInput",
                    JSONObject().apply {
                        put(
                            "audio",
                            JSONObject().apply {
                                put("data", base64)
                                put("mimeType", "audio/pcm;rate=16000")
                            }
                        )
                    }
                )
            }.toString()
        }

        private fun sanitizeError(message: String): String {
            return message.replace(Regex("key=[^&\\s]+"), "key=***")
        }

        private fun stripAccidentalCodeFence(text: String): String {
            val trimmed = text.trim()
            if (trimmed.startsWith("```") && trimmed.endsWith("```") && trimmed.length >= 6) {
                val firstNewline = trimmed.indexOf('\n')
                if (firstNewline in 3 until (trimmed.length - 3)) {
                    return trimmed.substring(firstNewline + 1, trimmed.length - 3).trim()
                }
            }
            return trimmed
        }

        internal fun buildPostFormatUserInput(
            customDictionary: List<String>,
            rawText: String,
            formatContext: FormatContext
        ): String {
            val hasMetadata = formatContext.appCategoryLabel.isNotBlank() ||
                customDictionary.isNotEmpty() ||
                formatContext.textBeforeCursor.isNotBlank() ||
                formatContext.selectedText.isNotBlank()
            if (!hasMetadata) {
                return rawText
            }
            return buildString {
                if (formatContext.appCategoryLabel.isNotBlank()) {
                    append("[対象アプリ]\n")
                    append(formatContext.appCategoryLabel.trim())
                    append("\n\n")
                }
                if (customDictionary.isNotEmpty()) {
                    append("[ユーザー辞書]\n")
                    append(customDictionary.take(200).joinToString(", "))
                    append("\n\n")
                }
                if (formatContext.textBeforeCursor.isNotBlank()) {
                    append("[直前のテキスト]\n")
                    append(formatContext.textBeforeCursor.takeLast(200))
                    append("\n\n")
                }
                if (formatContext.selectedText.isNotBlank()) {
                    append("[選択テキスト]\n")
                    append(formatContext.selectedText.take(1500))
                    append("\n\n")
                }
                append(if (formatContext.isEditMode) "[書き換え指示]\n" else "[音声認識テキスト]\n")
                append(rawText)
            }
        }

        private fun buildPostFormatBody(
            cleanModel: String,
            systemPrompt: String,
            customDictionary: List<String>,
            rawText: String,
            formatContext: FormatContext = FormatContext.EMPTY
        ): String {
            val userPayload = buildPostFormatUserInput(customDictionary, rawText, formatContext)

            val generationConfig = JSONObject().apply {
                put("temperature", 0.1)
                if (cleanModel.startsWith("gemini-2.5-flash")) {
                    put(
                        "thinkingConfig",
                        JSONObject().apply {
                            put("thinkingBudget", 0)
                        }
                    )
                } else if (cleanModel.startsWith("gemini-3") && cleanModel.contains("flash")) {
                    put(
                        "thinkingConfig",
                        JSONObject().apply {
                            put("thinkingLevel", "MINIMAL")
                        }
                    )
                }
            }

            return JSONObject().apply {
                put("generationConfig", generationConfig)
                put(
                    "system_instruction",
                    JSONObject().apply {
                        put(
                            "parts",
                            JSONArray().apply {
                                put(JSONObject().apply { put("text", systemPrompt) })
                            }
                        )
                    }
                )
                put(
                    "contents",
                    JSONArray().apply {
                        put(
                            JSONObject().apply {
                                put("role", "user")
                                put(
                                    "parts",
                                    JSONArray().apply {
                                        put(JSONObject().apply { put("text", userPayload) })
                                    }
                                )
                            }
                        )
                    }
                )
            }.toString()
        }

        /**
         * Streaming SSE post-formatting via `streamGenerateContent?alt=sse`.
         * Delivers formatted text deltas incrementally as soon as the first token arrives (~150-250ms),
         * allowing IME `commitText` to feel near-instantaneous!
         */
        fun streamPostFormatText(
            apiKey: String,
            modelName: String,
            systemPrompt: String,
            customDictionary: List<String>,
            rawText: String,
            formatContext: FormatContext = FormatContext.EMPTY,
            onDelta: (String) -> Unit,
            onComplete: (String) -> Unit,
            onError: (String) -> Unit
        ): Call {
            val startMs = SystemClock.uptimeMillis()
            val cleanKey = apiKey.trim()
            val cleanModel = modelName.trim().removePrefix("models/")
                .ifBlank { Prefs.DEFAULT_FORMAT_MODEL_NAME }

            val body = buildPostFormatBody(cleanModel, systemPrompt, customDictionary, rawText, formatContext)
            val url = "$REST_GENERATE_BASE_URL/$cleanModel:streamGenerateContent?alt=sse"
            val request = Request.Builder()
                .url(url)
                .header("x-goog-api-key", cleanKey)
                .post(body.toRequestBody(JSON_MEDIA_TYPE))
                .build()

            val call = restClient.newCall(request)
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (call.isCanceled()) return
                    onError("整文リクエスト失敗: ${sanitizeError(e.message ?: "ネットワークエラー")}")
                }

                override fun onResponse(call: Call, response: Response) {
                    if (call.isCanceled()) {
                        response.close()
                        return
                    }
                    response.use { res ->
                        if (!res.isSuccessful) {
                            Log.w(PERF_TAG, "Stream postFormat HTTP ${res.code} ($cleanModel)")
                            onError("整文APIエラー (HTTP ${res.code})")
                            return
                        }
                        val source = res.body?.source()
                        if (source == null) {
                            onError("整文レスポンスが空でした")
                            return
                        }
                        val fullBuilder = StringBuilder()
                        var firstTokenLogged = false
                        try {
                            while (!call.isCanceled()) {
                                val line = source.readUtf8Line() ?: break
                                if (!line.startsWith("data:")) continue
                                val payload = line.removePrefix("data:").trim()
                                if (payload.isEmpty() || payload == "[DONE]") continue

                                val chunkText = extractNonThoughtText(payload)
                                if (chunkText.isEmpty()) continue

                                val emitted = if (!firstTokenLogged) {
                                    firstTokenLogged = true
                                    Log.i(PERF_TAG, "Format TTFT ($cleanModel): ${SystemClock.uptimeMillis() - startMs}ms")
                                    chunkText.trimStart('\r', '\n', ' ')
                                } else {
                                    chunkText
                                }
                                if (emitted.isNotEmpty()) {
                                    fullBuilder.append(emitted)
                                    onDelta(emitted)
                                }
                            }
                            if (call.isCanceled()) return
                            val totalText = fullBuilder.toString().trim()
                            Log.i(PERF_TAG, "Format total ($cleanModel): ${SystemClock.uptimeMillis() - startMs}ms (len=${totalText.length})")
                            if (totalText.isNotEmpty()) {
                                onComplete(totalText)
                            } else {
                                onError("整文レスポンスが空でした")
                            }
                        } catch (_: Throwable) {
                            if (call.isCanceled()) return
                            val partial = fullBuilder.toString().trim()
                            if (partial.isNotEmpty()) {
                                onComplete(partial)
                            } else {
                                onError("整文ストリームの読み取りに失敗しました")
                            }
                        }
                    }
                }
            })
            return call
        }

        /**
         * Single-shot REST formatting via Gemini `generateContent` (used for speculative cache
         * and non-streaming clipboard mode).
         */
        fun postFormatText(
            apiKey: String,
            modelName: String,
            systemPrompt: String,
            customDictionary: List<String>,
            rawText: String,
            formatContext: FormatContext = FormatContext.EMPTY,
            onSuccess: (String) -> Unit,
            onError: (String) -> Unit
        ): Call {
            val startMs = SystemClock.uptimeMillis()
            val cleanKey = apiKey.trim()
            val cleanModel = modelName.trim().removePrefix("models/")
                .ifBlank { Prefs.DEFAULT_FORMAT_MODEL_NAME }

            val body = buildPostFormatBody(cleanModel, systemPrompt, customDictionary, rawText, formatContext)
            val url = "$REST_GENERATE_BASE_URL/$cleanModel:generateContent"
            val request = Request.Builder()
                .url(url)
                .header("x-goog-api-key", cleanKey)
                .post(body.toRequestBody(JSON_MEDIA_TYPE))
                .build()

            val call = restClient.newCall(request)
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (call.isCanceled()) return
                    onError("整文リクエスト失敗: ${sanitizeError(e.message ?: "ネットワークエラー")}")
                }

                override fun onResponse(call: Call, response: Response) {
                    if (call.isCanceled()) {
                        response.close()
                        return
                    }
                    response.use { res ->
                        val responseText = res.body?.string().orEmpty()
                        if (!res.isSuccessful) {
                            Log.w(PERF_TAG, "REST postFormat HTTP ${res.code} ($cleanModel)")
                            onError("整文APIエラー (HTTP ${res.code})")
                            return
                        }
                        try {
                            val formatted = stripAccidentalCodeFence(extractNonThoughtText(responseText).trim())
                            Log.i(PERF_TAG, "REST format ($cleanModel): ${SystemClock.uptimeMillis() - startMs}ms (len=${formatted.length})")
                            if (formatted.isNotEmpty()) {
                                onSuccess(formatted)
                            } else {
                                onError("整文レスポンスが空でした")
                            }
                        } catch (_: Throwable) {
                            onError("整文レスポンスの解析に失敗しました")
                        }
                    }
                }
            })
            return call
        }

        private fun extractNonThoughtText(jsonStr: String): String {
            val root = JSONObject(jsonStr)
            val candidates = root.optJSONArray("candidates") ?: return ""
            val first = candidates.optJSONObject(0) ?: return ""
            val parts = first.optJSONObject("content")?.optJSONArray("parts") ?: return ""
            val sb = StringBuilder()
            for (i in 0 until parts.length()) {
                val partObj = parts.optJSONObject(i) ?: continue
                if (partObj.optBoolean("thought", false)) continue
                sb.append(partObj.optString("text", ""))
            }
            return sb.toString()
        }
    }
}
