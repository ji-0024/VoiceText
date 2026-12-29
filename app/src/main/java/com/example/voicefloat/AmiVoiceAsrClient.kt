package com.example.voicefloat

import android.os.SystemClock
import android.util.Log
import com.example.voicefloat.format.KanjiReadingMatcher
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString.Companion.toByteString
import org.json.JSONObject
import java.util.ArrayDeque
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * AmiVoice Cloud Platform WebSocket (WRP) streaming ASR client.
 *
 * Protocol flow:
 * 1. Connect to `wss://acp-api.amivoice.com/v1/nolog/` (when `noLog == true`) or `/v1/`.
 * 2. Send text frame `s LSB16K -a-general resultUpdatedInterval=300 [profileWords="..."] authorization=<APPKEY>`.
 * 3. After `s` ack, send audio binary frames prefixed with ASCII `'p'` (0x70) + raw 16kHz PCM16LE.
 * 4. Receive `U <json>` (interim update) and `A <json>` (finalized segment) text events.
 * 5. On `stopAndFinalize()`, send text frame `e`, wait for `e` ack (with safe timeout), emit final text, and close.
 */
class AmiVoiceAsrClient(
    private val appKey: String,
    private val noLog: Boolean = true,
    private val engineGrammar: String = DEFAULT_GRAMMAR,
    private val dictionaryRules: Map<String, String> = emptyMap()
) : StreamingAsrClient {

    private val lock = Any()
    private val pendingChunks = ArrayDeque<ByteArray>()
    private val finalizedSegments = StringBuilder()

    private var webSocket: WebSocket? = null
    private var startAccepted = false
    private var stopRequested = false
    private var endCommandSent = false
    private var released = false
    private var latestInterim = ""
    private var stopRequestedAtMs = 0L
    private var sentProfileWordsInAttempt = false
    private var retriedWithoutProfileWords = false

    private var onPartialCb: ((String) -> Unit)? = null
    private var onFinalCb: ((String) -> Unit)? = null
    private var onErrorCb: ((String) -> Unit)? = null

    private val terminalDispatched = AtomicBoolean(false)
    private var finalizeTimeoutFuture: ScheduledFuture<*>? = null

    override fun start(
        onPartial: (String) -> Unit,
        onFinal: (String) -> Unit,
        onError: (String) -> Unit
    ) {
        val cleanKey = appKey.trim()
        if (cleanKey.isEmpty()) {
            onError("AmiVoice APPKEYを設定してください（右上の⚙から入力）")
            return
        }

        synchronized(lock) {
            released = false
            startAccepted = false
            stopRequested = false
            endCommandSent = false
            pendingChunks.clear()
            finalizedSegments.setLength(0)
            latestInterim = ""
            sentProfileWordsInAttempt = false
            retriedWithoutProfileWords = false
            onPartialCb = onPartial
            onFinalCb = onFinal
            onErrorCb = onError
            terminalDispatched.set(false)
        }

        connectWebSocket(cleanKey, includeProfileWords = dictionaryRules.isNotEmpty())
    }

    private fun connectWebSocket(cleanKey: String, includeProfileWords: Boolean) {
        val profileWords = if (includeProfileWords) formatProfileWords(dictionaryRules) else ""
        val endpoint = buildEndpointUrl(noLog)
        Log.i(
            LiveTranscribeClient.PERF_TAG,
            "AmiVoice connecting: $endpoint (grammar=$engineGrammar, profileWordsChars=${profileWords.length})"
        )
        val request = Request.Builder().url(endpoint).build()
        val ws = sharedClient.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                synchronized(lock) {
                    if (released || this@AmiVoiceAsrClient.webSocket !== webSocket) return
                    sentProfileWordsInAttempt = profileWords.isNotEmpty()
                }
                Log.i(
                    LiveTranscribeClient.PERF_TAG,
                    "AmiVoice WS open (HTTP ${response.code}), sending s LSB16K (profileWords=${profileWords.isNotEmpty()})"
                )
                val startCmd = buildStartCommand(cleanKey, engineGrammar, profileWords)
                webSocket.send(startCmd)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                val isActive = synchronized(lock) { !released && this@AmiVoiceAsrClient.webSocket === webSocket }
                if (!isActive) return
                handleServerTextEvent(webSocket, text, cleanKey)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                val fallbackText = synchronized(lock) {
                    if (released || this@AmiVoiceAsrClient.webSocket !== webSocket) return
                    buildCombinedTranscriptLocked()
                }
                val codeNote = response?.code?.let { " (HTTP $it)" }.orEmpty()
                Log.w(LiveTranscribeClient.PERF_TAG, "AmiVoice WS failure$codeNote: ${t.message}")
                if (fallbackText.isNotEmpty()) {
                    dispatchFinal(fallbackText, closeSocket = false)
                } else {
                    dispatchError("AmiVoice接続エラー$codeNote: ${t.message ?: "ネットワークエラー"}")
                }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                val textSoFar = synchronized(lock) {
                    if (released || this@AmiVoiceAsrClient.webSocket !== webSocket) return
                    buildCombinedTranscriptLocked()
                }
                Log.i(LiveTranscribeClient.PERF_TAG, "AmiVoice WS closed (code=$code, reason=$reason, stopReq=$stopRequested, len=${textSoFar.length})")
                if (stopRequested || textSoFar.isNotEmpty()) {
                    dispatchFinal(textSoFar, closeSocket = false)
                } else {
                    val reasonNote = if (reason.isNotBlank()) " / $reason" else ""
                    dispatchError("AmiVoice接続が終了しました (code=$code$reasonNote)")
                }
            }
        })

        synchronized(lock) {
            if (released) {
                ws.cancel()
            } else {
                webSocket = ws
            }
        }
    }

    override fun sendAudioChunk(pcmBytes: ByteArray) {
        if (pcmBytes.isEmpty()) return
        val wsToSend: WebSocket?
        synchronized(lock) {
            if (released || stopRequested) return
            if (!startAccepted || webSocket == null) {
                if (pendingChunks.size < MAX_PENDING_CHUNKS) {
                    pendingChunks.addLast(pcmBytes.copyOf())
                }
                return
            }
            wsToSend = webSocket
        }
        wsToSend?.send(buildAudioBinaryFrame(pcmBytes).toByteString())
    }

    override fun stopAndFinalize() {
        val wsToFlush: WebSocket?
        val chunksToFlush: List<ByteArray>
        val sendEndNow: Boolean
        synchronized(lock) {
            if (released) return
            stopRequested = true
            stopRequestedAtMs = SystemClock.uptimeMillis()
            wsToFlush = webSocket
            if (startAccepted && wsToFlush != null) {
                chunksToFlush = ArrayList(pendingChunks)
                pendingChunks.clear()
                sendEndNow = !endCommandSent
                if (sendEndNow) endCommandSent = true
            } else {
                chunksToFlush = emptyList()
                sendEndNow = false
            }
            scheduleFinalizeTimeoutLocked()
        }

        if (wsToFlush != null) {
            for (chunk in chunksToFlush) {
                wsToFlush.send(buildAudioBinaryFrame(chunk).toByteString())
            }
            if (sendEndNow) {
                wsToFlush.send("e")
            }
        } else {
            dispatchFinal("", closeSocket = false)
        }
    }

    override fun release() {
        val ws: WebSocket?
        synchronized(lock) {
            released = true
            cancelTimeoutLocked()
            pendingChunks.clear()
            ws = webSocket
            webSocket = null
            onPartialCb = null
            onFinalCb = null
            onErrorCb = null
        }
        try {
            ws?.cancel()
        } catch (_: Throwable) {
        }
    }

    private fun handleServerTextEvent(ws: WebSocket, message: String, cleanKey: String) {
        if (message.isEmpty()) return
        when (val event = parseServerEvent(message)) {
            is ParsedEvent.StartOk -> {
                Log.i(LiveTranscribeClient.PERF_TAG, "AmiVoice start accepted (s OK)")
                val queued: List<ByteArray>
                val shouldSendEnd: Boolean
                synchronized(lock) {
                    if (released) return
                    startAccepted = true
                    queued = ArrayList(pendingChunks)
                    pendingChunks.clear()
                    shouldSendEnd = stopRequested && !endCommandSent
                    if (shouldSendEnd) endCommandSent = true
                }
                for (chunk in queued) {
                    ws.send(buildAudioBinaryFrame(chunk).toByteString())
                }
                if (shouldSendEnd) {
                    ws.send("e")
                }
            }

            is ParsedEvent.StartError -> {
                val shouldRetryPlain = synchronized(lock) {
                    if (!released && sentProfileWordsInAttempt && !retriedWithoutProfileWords) {
                        retriedWithoutProfileWords = true
                        sentProfileWordsInAttempt = false
                        webSocket = null
                        true
                    } else {
                        false
                    }
                }
                if (shouldRetryPlain) {
                    Log.w(
                        LiveTranscribeClient.PERF_TAG,
                        "AmiVoice start rejected with profileWords (${event.message}), retrying without profileWords"
                    )
                    try {
                        ws.cancel()
                    } catch (_: Throwable) {
                    }
                    connectWebSocket(cleanKey, includeProfileWords = false)
                    return
                }
                Log.w(LiveTranscribeClient.PERF_TAG, "AmiVoice start error: ${event.message}")
                dispatchError("AmiVoice開始エラー: ${event.message}")
            }

            is ParsedEvent.AudioError -> {
                Log.w(LiveTranscribeClient.PERF_TAG, "AmiVoice audio error: ${event.message}")
                val textSoFar = synchronized(lock) {
                    if (released) return
                    buildCombinedTranscriptLocked()
                }
                if (textSoFar.isNotEmpty()) {
                    dispatchFinal(textSoFar, closeSocket = true)
                } else {
                    dispatchError("AmiVoice音声送信エラー: ${event.message}")
                }
            }

            is ParsedEvent.Interim -> {
                val combined: String
                val cb: ((String) -> Unit)?
                synchronized(lock) {
                    if (released) return
                    latestInterim = event.text
                    combined = buildCombinedTranscriptLocked()
                    cb = onPartialCb
                }
                if (combined.isNotEmpty()) {
                    cb?.invoke(combined)
                }
            }

            is ParsedEvent.FinalSegment -> {
                val combined: String
                val cb: ((String) -> Unit)?
                synchronized(lock) {
                    if (released) return
                    if (event.text.isNotEmpty()) {
                        finalizedSegments.append(event.text)
                    }
                    latestInterim = ""
                    combined = buildCombinedTranscriptLocked()
                    cb = onPartialCb
                }
                if (combined.isNotEmpty()) {
                    cb?.invoke(combined)
                }
            }

            is ParsedEvent.EndOk -> {
                val finalText = synchronized(lock) {
                    if (released) return
                    buildCombinedTranscriptLocked()
                }
                dispatchFinal(finalText, closeSocket = true)
            }

            is ParsedEvent.EndError -> {
                Log.w(LiveTranscribeClient.PERF_TAG, "AmiVoice end error: ${event.message}")
                val textSoFar = synchronized(lock) {
                    if (released) return
                    buildCombinedTranscriptLocked()
                }
                if (textSoFar.isNotEmpty()) {
                    dispatchFinal(textSoFar, closeSocket = true)
                } else {
                    dispatchError("AmiVoice終了エラー: ${event.message}")
                }
            }

            is ParsedEvent.Ignored -> Unit
        }
    }

    private fun buildCombinedTranscriptLocked(): String {
        val sb = StringBuilder()
        if (finalizedSegments.isNotEmpty()) {
            sb.append(finalizedSegments)
        }
        if (latestInterim.isNotEmpty()) {
            sb.append(latestInterim)
        }
        return sb.toString().trim()
    }

    private fun scheduleFinalizeTimeoutLocked() {
        cancelTimeoutLocked()
        finalizeTimeoutFuture = scheduler.schedule({
            val fallback = synchronized(lock) {
                if (released) return@schedule
                buildCombinedTranscriptLocked()
            }
            Log.i(LiveTranscribeClient.PERF_TAG, "AmiVoice finalize timeout, returning len=${fallback.length}")
            dispatchFinal(fallback, closeSocket = true)
        }, FINALIZE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
    }

    private fun cancelTimeoutLocked() {
        finalizeTimeoutFuture?.cancel(false)
        finalizeTimeoutFuture = null
    }

    private fun dispatchFinal(text: String, closeSocket: Boolean) {
        if (!terminalDispatched.compareAndSet(false, true)) return
        val cb: ((String) -> Unit)?
        val ws: WebSocket?
        val elapsedMs: Long
        synchronized(lock) {
            cancelTimeoutLocked()
            cb = onFinalCb
            ws = webSocket
            webSocket = null
            elapsedMs = if (stopRequestedAtMs > 0L) SystemClock.uptimeMillis() - stopRequestedAtMs else -1L
        }
        Log.i(LiveTranscribeClient.PERF_TAG, "AmiVoice stop->final: ${elapsedMs}ms (len=${text.length})")
        if (closeSocket) {
            try {
                ws?.close(1000, "Done")
            } catch (_: Throwable) {
            }
        }
        cb?.invoke(text)
    }

    private fun dispatchError(message: String) {
        if (!terminalDispatched.compareAndSet(false, true)) return
        val cb: ((String) -> Unit)?
        val ws: WebSocket?
        synchronized(lock) {
            cancelTimeoutLocked()
            cb = onErrorCb
            ws = webSocket
            webSocket = null
        }
        try {
            ws?.cancel()
        } catch (_: Throwable) {
        }
        cb?.invoke(message)
    }

    internal sealed class ParsedEvent {
        data object StartOk : ParsedEvent()
        data class StartError(val message: String) : ParsedEvent()
        data class AudioError(val message: String) : ParsedEvent()
        data class Interim(val text: String) : ParsedEvent()
        data class FinalSegment(val text: String) : ParsedEvent()
        data object EndOk : ParsedEvent()
        data class EndError(val message: String) : ParsedEvent()
        data object Ignored : ParsedEvent()
    }

    companion object {
        const val ENDPOINT_NOLOG = "wss://acp-api.amivoice.com/v1/nolog/"
        const val ENDPOINT_LOGGING = "wss://acp-api.amivoice.com/v1/"
        const val DEFAULT_GRAMMAR = "-a-general"

        private const val MAX_PENDING_CHUNKS = 300
        private const val FINALIZE_TIMEOUT_MS = 2500L
        private const val MAX_PROFILE_WORDS = 150
        private const val MAX_PROFILE_WORDS_CHARS = 3500

        private val sharedClient: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(8, TimeUnit.SECONDS)
                .readTimeout(0, TimeUnit.MILLISECONDS)
                .writeTimeout(8, TimeUnit.SECONDS)
                .pingInterval(20, TimeUnit.SECONDS)
                .build()
        }

        private val scheduler by lazy {
            Executors.newSingleThreadScheduledExecutor { r ->
                Thread(r, "AmiVoice-Timer").apply { isDaemon = true }
            }
        }

        fun buildEndpointUrl(noLog: Boolean): String {
            return if (noLog) ENDPOINT_NOLOG else ENDPOINT_LOGGING
        }

        /**
         * Formats user dictionary rules into AmiVoice WRP `profileWords` syntax:
         * `written1 spoken1|written2 spoken2` (newest-first, kana readings >= 2 chars,
         * sanitized so quotes/pipes/spaces can never break the WRP `s` command frame).
         */
        internal fun formatProfileWords(
            rules: Map<String, String>,
            maxEntries: Int = MAX_PROFILE_WORDS,
            maxChars: Int = MAX_PROFILE_WORDS_CHARS
        ): String {
            if (rules.isEmpty() || maxEntries <= 0 || maxChars <= 0) return ""
            val seen = HashSet<String>()
            val sb = StringBuilder()
            var count = 0

            for ((rawFrom, rawTo) in rules.entries.toList().asReversed()) {
                val written = rawTo.trim()
                val spokenRaw = rawFrom.trim()
                if (written.isEmpty() || spokenRaw.isEmpty() || written == spokenRaw) continue
                if (!isSafeProfileToken(written)) continue
                if (!KanjiReadingMatcher.isAllKana(spokenRaw)) continue
                val spoken = KanjiReadingMatcher.toHiragana(spokenRaw)
                if (spoken.length < 2 || !isSafeProfileToken(spoken)) continue

                val entry = "$written $spoken"
                if (!seen.add(entry)) continue
                val addedLen = if (sb.isEmpty()) entry.length else entry.length + 1
                if (sb.length + addedLen > maxChars) break
                if (sb.isNotEmpty()) sb.append('|')
                sb.append(entry)
                count++
                if (count >= maxEntries) break
            }
            return sb.toString()
        }

        private fun isSafeProfileToken(token: String): Boolean {
            for (c in token) {
                if (c.isWhitespace() || c == '"' || c == '|' || c == '\\' || c.code < 0x20) {
                    return false
                }
            }
            return true
        }

        internal fun buildStartCommand(
            appKey: String,
            grammar: String = DEFAULT_GRAMMAR,
            profileWords: String = ""
        ): String {
            // AmiVoice WRP requires uppercase codec name `LSB16K`
            val wordsParam = if (profileWords.isNotBlank()) " profileWords=\"$profileWords\"" else ""
            return "s LSB16K $grammar resultUpdatedInterval=300$wordsParam authorization=${appKey.trim()}"
        }

        internal fun buildAudioBinaryFrame(pcmBytes: ByteArray): ByteArray {
            val frame = ByteArray(pcmBytes.size + 1)
            frame[0] = 'p'.code.toByte()
            System.arraycopy(pcmBytes, 0, frame, 1, pcmBytes.size)
            return frame
        }

        internal fun parseServerEvent(raw: String): ParsedEvent {
            if (raw.isEmpty()) return ParsedEvent.Ignored
            val code = raw[0]
            val payload = if (raw.length > 2 && raw[1] == ' ') raw.substring(2).trim() else raw.substring(1).trim()
            return when (code) {
                's' -> if (payload.isEmpty()) ParsedEvent.StartOk else ParsedEvent.StartError(payload)
                'p' -> if (payload.isEmpty()) ParsedEvent.Ignored else ParsedEvent.AudioError(payload)
                'e' -> if (payload.isEmpty()) ParsedEvent.EndOk else ParsedEvent.EndError(payload)
                'U' -> ParsedEvent.Interim(extractTextFromJson(payload).removeSuffix("...").trim())
                'A' -> ParsedEvent.FinalSegment(extractTextFromJson(payload))
                else -> ParsedEvent.Ignored
            }
        }

        internal fun extractTextFromJson(jsonPayload: String): String {
            if (jsonPayload.isEmpty()) return ""
            return try {
                val root = JSONObject(jsonPayload)
                val direct = root.optString("text", "").trim()
                if (direct.isNotEmpty()) return direct
                val results = root.optJSONArray("results")
                if (results != null && results.length() > 0) {
                    results.optJSONObject(0)?.optString("text", "")?.trim().orEmpty()
                } else {
                    ""
                }
            } catch (_: Throwable) {
                // Lightweight fallback parser when running unit tests without org.json implementation
                val match = Regex("\"text\"\\s*:\\s*\"((?:\\\\.|[^\"\\\\])*)\"").find(jsonPayload)
                match?.groupValues?.get(1)
                    ?.replace("\\\"", "\"")
                    ?.replace("\\n", "\n")
                    ?.replace("\\\\", "\\")
                    ?.trim()
                    .orEmpty()
            }
        }
    }
}
