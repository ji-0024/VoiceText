package com.example.voicefloat.format

import android.os.SystemClock
import android.util.Log
import com.example.voicefloat.AsrEngine
import com.example.voicefloat.AsrProvider
import com.example.voicefloat.LiveTranscribeClient
import com.example.voicefloat.Prefs
import okhttp3.Call
import okhttp3.Callback
import okhttp3.ConnectionPool
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Layer 2 of the Aqua Voice 3-layer formatting pipeline:
 * ultra-low-latency Gemini REST / SSE post-formatter (`temperature=0.0`, `thinkingBudget=0`,
 * connect timeout 5s, read timeout 8s) with safe fallback to raw text on offline/error/timeout.
 */
object GeminiPostFormatter {

    private const val REST_GENERATE_BASE_URL =
        "https://generativelanguage.googleapis.com/v1beta/models"
    private const val CONNECT_TIMEOUT_SEC = 5L
    private const val READ_TIMEOUT_SEC = 8L
    private const val CALL_TIMEOUT_SEC = 10L
    // Shorter pool keep-alive (45s) avoids hanging on stale NAT/HTTP2 sockets after phone sleep or Wi-Fi switch
    private const val POOL_KEEP_ALIVE_SEC = 45L
    private const val PREWARM_INTERVAL_MS = 30_000L

    private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectionPool(ConnectionPool(4, POOL_KEEP_ALIVE_SEC, TimeUnit.SECONDS))
            .retryOnConnectionFailure(true)
            .connectTimeout(CONNECT_TIMEOUT_SEC, TimeUnit.SECONDS)
            .readTimeout(READ_TIMEOUT_SEC, TimeUnit.SECONDS)
            .writeTimeout(CONNECT_TIMEOUT_SEC, TimeUnit.SECONDS)
            .callTimeout(CALL_TIMEOUT_SEC, TimeUnit.SECONDS)
            .build()
    }

    @Volatile
    private var lastPrewarmMs: Long = 0L

    /**
     * Evicts idle connections after a timeout/network glitch so the next request opens a fresh socket immediately.
     */
    fun evictStaleConnections() {
        lastPrewarmMs = 0L
        runCatching { client.connectionPool.evictAll() }
    }

    /**
     * Decides whether Layer 2 AI formatting should execute for this utterance per SPEC_AQUA_FORMATTER.md.
     * Always returns `false` on password fields or when the API key is missing.
     */
    fun shouldRunAiFormatting(
        apiKey: String,
        activeEngineId: String,
        enablePostFormatForGemini: Boolean,
        postFormatWithGeminiForHaas: Boolean,
        context: CollectedTextContext
    ): Boolean {
        if (context.isPasswordField) return false
        if (apiKey.trim().isEmpty()) return false
        if (context.isEditMode) return true
        return when (activeEngineId) {
            AsrEngine.ENGINE_HAAS_ONNX, AsrProvider.HAAS_OFFLINE.id -> postFormatWithGeminiForHaas
            else -> enablePostFormatForGemini
        }
    }

    fun shouldRunAiFormatting(
        prefs: Prefs,
        activeEngineId: String,
        context: CollectedTextContext
    ): Boolean {
        return shouldRunAiFormatting(
            apiKey = prefs.apiKey,
            activeEngineId = activeEngineId,
            enablePostFormatForGemini = prefs.enablePostFormat,
            postFormatWithGeminiForHaas = prefs.postFormatWithGemini,
            context = context
        )
    }

    fun prewarmConnection(apiKey: String, modelName: String) {
        val cleanKey = apiKey.trim()
        if (cleanKey.isEmpty()) return
        val now = SystemClock.uptimeMillis()
        if (now - lastPrewarmMs < PREWARM_INTERVAL_MS) return
        lastPrewarmMs = now

        val cleanModel = cleanModelName(modelName)
        val request = Request.Builder()
            .url("$REST_GENERATE_BASE_URL/$cleanModel")
            .header("x-goog-api-key", cleanKey)
            .get()
            .build()
        client.newCall(request).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                lastPrewarmMs = 0L
            }

            override fun onResponse(call: Call, response: Response) {
                response.close()
            }
        })
    }

    internal fun resolveThinkingConfigEntry(modelName: String): Pair<String, Any>? {
        val lowerModel = cleanModelName(modelName).lowercase()
        return when {
            lowerModel.startsWith("gemini-2.5-flash") -> "thinkingBudget" to 0
            lowerModel.startsWith("gemini-3") ||
                lowerModel.startsWith("gemini-helium") ||
                lowerModel.startsWith("gemini-carbon") ||
                lowerModel.startsWith("gemini-neon") ||
                lowerModel.startsWith("gemini-hydrogen") -> "thinkingLevel" to "MINIMAL"
            else -> null
        }
    }

    internal fun buildRequestBody(
        modelName: String,
        promptMode: PromptMode,
        rawText: String,
        context: CollectedTextContext,
        includeThinkingConfig: Boolean = true
    ): String {
        val cleanModel = cleanModelName(modelName)
        val systemInstruction = PromptTemplates.buildSystemInstruction(promptMode, context)
        val userContent = PromptTemplates.buildUserContent(rawText, context)

        val generationConfig = JSONObject().apply {
            put("temperature", 0.0)
            if (includeThinkingConfig) {
                resolveThinkingConfigEntry(cleanModel)?.let { (k, v) ->
                    put(
                        "thinkingConfig",
                        JSONObject().apply {
                            put(k, v)
                        }
                    )
                }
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
                            put(JSONObject().apply { put("text", systemInstruction) })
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
                                    put(JSONObject().apply { put("text", userContent) })
                                }
                            )
                        }
                    )
                }
            )
        }.toString()
    }

    /**
     * Streams AI-formatted text via SSE (`streamGenerateContent?alt=sse`) for lowest TTFT.
     * Automatically retries once without `thinkingConfig` if a custom model rejects it with HTTP 400,
     * and evicts stale HTTP/2 sockets on transport failures so the next dictation stays fast.
     */
    fun streamFormat(
        apiKey: String,
        modelName: String,
        promptMode: PromptMode,
        rawText: String,
        context: CollectedTextContext,
        onDelta: (String) -> Unit,
        onComplete: (String) -> Unit,
        onError: (String) -> Unit
    ): Call {
        return enqueueStreamFormat(
            apiKey = apiKey,
            modelName = modelName,
            promptMode = promptMode,
            rawText = rawText,
            context = context,
            includeThinkingConfig = true,
            onDelta = onDelta,
            onComplete = onComplete,
            onError = onError
        )
    }

    private fun enqueueStreamFormat(
        apiKey: String,
        modelName: String,
        promptMode: PromptMode,
        rawText: String,
        context: CollectedTextContext,
        includeThinkingConfig: Boolean,
        onDelta: (String) -> Unit,
        onComplete: (String) -> Unit,
        onError: (String) -> Unit
    ): Call {
        val startMs = SystemClock.uptimeMillis()
        val cleanKey = apiKey.trim()
        val cleanModel = cleanModelName(modelName)
        val body = buildRequestBody(
            modelName = cleanModel,
            promptMode = promptMode,
            rawText = rawText,
            context = context,
            includeThinkingConfig = includeThinkingConfig
        )
        val url = "$REST_GENERATE_BASE_URL/$cleanModel:streamGenerateContent?alt=sse"
        val request = Request.Builder()
            .url(url)
            .header("x-goog-api-key", cleanKey)
            .post(body.toRequestBody(JSON_MEDIA_TYPE))
            .build()

        val call = client.newCall(request)
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (call.isCanceled()) return
                evictStaleConnections()
                onError("整文リクエスト失敗: ${sanitizeError(e.message ?: "ネットワークエラー")}")
            }

            override fun onResponse(call: Call, response: Response) {
                if (call.isCanceled()) {
                    response.close()
                    return
                }
                response.use { res ->
                    if (!res.isSuccessful) {
                        Log.w(
                            LiveTranscribeClient.PERF_TAG,
                            "GeminiPostFormatter HTTP ${res.code} ($cleanModel, thinkingCfg=$includeThinkingConfig)"
                        )
                        if (res.code == 400 && includeThinkingConfig) {
                            enqueueStreamFormat(
                                apiKey = apiKey,
                                modelName = modelName,
                                promptMode = promptMode,
                                rawText = rawText,
                                context = context,
                                includeThinkingConfig = false,
                                onDelta = onDelta,
                                onComplete = onComplete,
                                onError = onError
                            )
                            return
                        }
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
                                Log.i(
                                    LiveTranscribeClient.PERF_TAG,
                                    "AquaFormat TTFT ($cleanModel/${promptMode.name}): ${SystemClock.uptimeMillis() - startMs}ms"
                                )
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
                        val totalText = stripAccidentalCodeFence(fullBuilder.toString().trim())
                        Log.i(
                            LiveTranscribeClient.PERF_TAG,
                            "AquaFormat total ($cleanModel/${promptMode.name}): ${SystemClock.uptimeMillis() - startMs}ms (len=${totalText.length})"
                        )
                        if (totalText.isNotEmpty()) {
                            onComplete(totalText)
                        } else {
                            onError("整文レスポンスが空でした")
                        }
                    } catch (_: Throwable) {
                        if (call.isCanceled()) return
                        evictStaleConnections()
                        val partial = stripAccidentalCodeFence(fullBuilder.toString().trim())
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

    private fun cleanModelName(modelName: String): String {
        return modelName.trim().removePrefix("models/").ifBlank { Prefs.DEFAULT_FORMAT_MODEL_NAME }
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
