package com.example.voicefloat

import android.os.SystemClock
import android.util.Log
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
 * Deepgram Nova-3 Japanese real-time WebSocket streaming ASR client.
 *
 * Endpoint:
 * `wss://api.deepgram.com/v1/listen?model=nova-3&language=ja&encoding=linear16&sample_rate=16000&channels=1&interim_results=true&punctuate=true&smart_format=true`
 * Auth header: `Authorization: Token <deepgram_api_key>`
 */
class DeepgramAsrClient(
    private val apiKey: String
) : StreamingAsrClient {

    private val lock = Any()
    private val pendingChunks = ArrayDeque<ByteArray>()
    private val finalizedSegments = StringBuilder()

    private var webSocket: WebSocket? = null
    private var isOpen = false
    private var stopRequested = false
    private var finalizeSent = false
    private var released = false
    private var latestInterim = ""
    private var stopRequestedAtMs = 0L

    private var onPartialCb: ((String) -> Unit)? = null
    private var onFinalCb: ((String) -> Unit)? = null
    private var onErrorCb: ((String) -> Unit)? = null

    private val terminalDispatched = AtomicBoolean(false)
    private var finalizeTimeoutFuture: ScheduledFuture<*>? = null
    private var postFinalGraceFuture: ScheduledFuture<*>? = null

    override fun start(
        onPartial: (String) -> Unit,
        onFinal: (String) -> Unit,
        onError: (String) -> Unit
    ) {
        val cleanKey = apiKey.trim()
        if (cleanKey.isEmpty()) {
            onError("Deepgram APIキーを設定してください（右上の⚙から入力）")
            return
        }

        synchronized(lock) {
            released = false
            isOpen = false
            stopRequested = false
            finalizeSent = false
            pendingChunks.clear()
            finalizedSegments.setLength(0)
            latestInterim = ""
            onPartialCb = onPartial
            onFinalCb = onFinal
            onErrorCb = onError
            terminalDispatched.set(false)
        }

        val request = Request.Builder()
            .url(STREAM_URL)
            .header("Authorization", "Token $cleanKey")
            .build()

        val ws = sharedClient.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                val queued: List<ByteArray>
                val shouldFinalize: Boolean
                synchronized(lock) {
                    if (released) return
                    isOpen = true
                    queued = ArrayList(pendingChunks)
                    pendingChunks.clear()
                    shouldFinalize = stopRequested && !finalizeSent
                    if (shouldFinalize) finalizeSent = true
                }
                for (chunk in queued) {
                    webSocket.send(chunk.toByteString())
                }
                if (shouldFinalize) {
                    webSocket.send(FINALIZE_JSON)
                    webSocket.send(CLOSE_STREAM_JSON)
                }
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                handleServerMessage(text)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                val fallback = synchronized(lock) {
                    if (released) return
                    buildCombinedTranscriptLocked()
                }
                if (fallback.isNotEmpty()) {
                    dispatchFinal(fallback, closeSocket = false)
                } else {
                    val codeNote = response?.code?.let { " (HTTP $it)" }.orEmpty()
                    dispatchError("Deepgram接続エラー$codeNote: ${t.message ?: "ネットワークエラー"}")
                }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                val textSoFar = synchronized(lock) {
                    if (released) return
                    buildCombinedTranscriptLocked()
                }
                if (stopRequested || textSoFar.isNotEmpty()) {
                    dispatchFinal(textSoFar, closeSocket = false)
                } else {
                    dispatchError("Deepgram接続が終了しました (code=$code)")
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
            if (!isOpen || webSocket == null) {
                if (pendingChunks.size < MAX_PENDING_CHUNKS) {
                    pendingChunks.addLast(pcmBytes.copyOf())
                }
                return
            }
            wsToSend = webSocket
        }
        wsToSend?.send(pcmBytes.toByteString())
    }

    override fun stopAndFinalize() {
        val wsToFlush: WebSocket?
        val chunksToFlush: List<ByteArray>
        val sendFinalizeNow: Boolean
        synchronized(lock) {
            if (released) return
            stopRequested = true
            stopRequestedAtMs = SystemClock.uptimeMillis()
            wsToFlush = webSocket
            if (isOpen && wsToFlush != null) {
                chunksToFlush = ArrayList(pendingChunks)
                pendingChunks.clear()
                sendFinalizeNow = !finalizeSent
                if (sendFinalizeNow) finalizeSent = true
            } else {
                chunksToFlush = emptyList()
                sendFinalizeNow = false
            }
            scheduleFinalizeTimeoutLocked()
        }

        if (wsToFlush != null) {
            for (chunk in chunksToFlush) {
                wsToFlush.send(chunk.toByteString())
            }
            if (sendFinalizeNow) {
                wsToFlush.send(FINALIZE_JSON)
                wsToFlush.send(CLOSE_STREAM_JSON)
            }
        } else {
            dispatchFinal("", closeSocket = false)
        }
    }

    override fun release() {
        val ws: WebSocket?
        synchronized(lock) {
            released = true
            cancelTimersLocked()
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

    private fun handleServerMessage(jsonText: String) {
        val parsed = parseResultMessage(jsonText) ?: return
        if (parsed.isMetadata) {
            val finalText = synchronized(lock) {
                if (released || !stopRequested) return
                buildCombinedTranscriptLocked()
            }
            dispatchFinal(finalText, closeSocket = true)
            return
        }

        val combined: String
        val cb: ((String) -> Unit)?
        val shouldFinishNow: Boolean
        val scheduleGrace: Boolean

        synchronized(lock) {
            if (released) return
            if (parsed.isFinal) {
                if (parsed.transcript.isNotEmpty()) {
                    appendSegmentLocked(finalizedSegments, parsed.transcript)
                }
                latestInterim = ""
            } else {
                latestInterim = parsed.transcript
            }
            combined = buildCombinedTranscriptLocked()
            cb = onPartialCb
            shouldFinishNow = stopRequested && parsed.fromFinalize
            scheduleGrace = stopRequested && parsed.isFinal && !shouldFinishNow
        }

        if (combined.isNotEmpty() && !stopRequested) {
            cb?.invoke(combined)
        }
        if (shouldFinishNow) {
            dispatchFinal(combined, closeSocket = true)
        } else if (scheduleGrace) {
            synchronized(lock) {
                if (!released) schedulePostFinalGraceLocked()
            }
        }
    }

    private fun appendSegmentLocked(target: StringBuilder, segment: String) {
        if (segment.isEmpty()) return
        if (target.isNotEmpty()) {
            val prev = target[target.length - 1]
            val next = segment[0]
            if (prev.isAsciiWord() && next.isAsciiWord()) {
                target.append(' ')
            }
        }
        target.append(segment)
    }

    private fun Char.isAsciiWord(): Boolean {
        return (this in 'a'..'z') || (this in 'A'..'Z') || (this in '0'..'9')
    }

    private fun buildCombinedTranscriptLocked(): String {
        val sb = StringBuilder()
        if (finalizedSegments.isNotEmpty()) {
            sb.append(finalizedSegments)
        }
        if (latestInterim.isNotEmpty()) {
            appendSegmentLocked(sb, latestInterim)
        }
        return sb.toString().trim()
    }

    private fun scheduleFinalizeTimeoutLocked() {
        finalizeTimeoutFuture?.cancel(false)
        finalizeTimeoutFuture = scheduler.schedule({
            val fallback = synchronized(lock) {
                if (released) return@schedule
                buildCombinedTranscriptLocked()
            }
            Log.i(LiveTranscribeClient.PERF_TAG, "Deepgram finalize timeout, returning len=${fallback.length}")
            dispatchFinal(fallback, closeSocket = true)
        }, FINALIZE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
    }

    private fun schedulePostFinalGraceLocked() {
        postFinalGraceFuture?.cancel(false)
        postFinalGraceFuture = scheduler.schedule({
            val text = synchronized(lock) {
                if (released) return@schedule
                buildCombinedTranscriptLocked()
            }
            dispatchFinal(text, closeSocket = true)
        }, POST_FINAL_GRACE_MS, TimeUnit.MILLISECONDS)
    }

    private fun cancelTimersLocked() {
        finalizeTimeoutFuture?.cancel(false)
        finalizeTimeoutFuture = null
        postFinalGraceFuture?.cancel(false)
        postFinalGraceFuture = null
    }

    private fun dispatchFinal(text: String, closeSocket: Boolean) {
        if (!terminalDispatched.compareAndSet(false, true)) return
        val cb: ((String) -> Unit)?
        val ws: WebSocket?
        val elapsedMs: Long
        synchronized(lock) {
            cancelTimersLocked()
            cb = onFinalCb
            ws = webSocket
            webSocket = null
            elapsedMs = if (stopRequestedAtMs > 0L) SystemClock.uptimeMillis() - stopRequestedAtMs else -1L
        }
        Log.i(LiveTranscribeClient.PERF_TAG, "Deepgram stop->final: ${elapsedMs}ms (len=${text.length})")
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
            cancelTimersLocked()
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

    internal data class ParsedDeepgramMessage(
        val transcript: String,
        val isFinal: Boolean,
        val speechFinal: Boolean,
        val fromFinalize: Boolean,
        val isMetadata: Boolean
    )

    companion object {
        const val STREAM_URL =
            "wss://api.deepgram.com/v1/listen" +
                "?model=nova-3&language=ja&encoding=linear16&sample_rate=16000" +
                "&channels=1&interim_results=true&punctuate=true&smart_format=true"

        private const val FINALIZE_JSON = """{"type":"Finalize"}"""
        private const val CLOSE_STREAM_JSON = """{"type":"CloseStream"}"""
        private const val MAX_PENDING_CHUNKS = 300
        private const val FINALIZE_TIMEOUT_MS = 2200L
        private const val POST_FINAL_GRACE_MS = 180L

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
                Thread(r, "Deepgram-Timer").apply { isDaemon = true }
            }
        }

        internal fun parseResultMessage(jsonText: String): ParsedDeepgramMessage? {
            if (jsonText.isBlank()) return null
            return try {
                val root = JSONObject(jsonText)
                val type = root.optString("type", "")
                if (type == "Metadata") {
                    return ParsedDeepgramMessage("", isFinal = true, speechFinal = true, fromFinalize = true, isMetadata = true)
                }
                if (type != "Results") return null
                val channel = root.optJSONObject("channel") ?: return null
                val alts = channel.optJSONArray("alternatives") ?: return null
                val first = alts.optJSONObject(0) ?: return null
                val transcript = first.optString("transcript", "").trim()
                ParsedDeepgramMessage(
                    transcript = transcript,
                    isFinal = root.optBoolean("is_final", false),
                    speechFinal = root.optBoolean("speech_final", false),
                    fromFinalize = root.optBoolean("from_finalize", false),
                    isMetadata = false
                )
            } catch (_: Throwable) {
                // Fallback parser for host JVM unit tests where org.json.JSONObject is stubbed
                if (jsonText.contains("\"type\"") && jsonText.contains("\"Metadata\"")) {
                    return ParsedDeepgramMessage("", isFinal = true, speechFinal = true, fromFinalize = true, isMetadata = true)
                }
                if (!jsonText.contains("\"Results\"")) return null
                val transcript = Regex("\"transcript\"\\s*:\\s*\"((?:\\\\.|[^\"\\\\])*)\"")
                    .find(jsonText)?.groupValues?.get(1)
                    ?.replace("\\\"", "\"")
                    ?.replace("\\n", "\n")
                    ?.replace("\\\\", "\\")
                    ?.trim()
                    .orEmpty()
                val isFinal = Regex("\"is_final\"\\s*:\\s*true").containsMatchIn(jsonText)
                val speechFinal = Regex("\"speech_final\"\\s*:\\s*true").containsMatchIn(jsonText)
                val fromFinalize = Regex("\"from_finalize\"\\s*:\\s*true").containsMatchIn(jsonText)
                ParsedDeepgramMessage(transcript, isFinal, speechFinal, fromFinalize, isMetadata = false)
            }
        }
    }
}
