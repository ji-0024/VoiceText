package com.example.voicefloat

import android.app.ActivityManager
import android.content.Context
import android.content.SharedPreferences
import com.example.voicefloat.format.PromptMode

class Prefs(context: Context) {

    data class HaasRamProfile(
        val totalRamGb: Double,
        val defaultIdleReleaseSec: Int,
        val defaultNumThreads: Int,
        val tierLabel: String
    )

    private val appContext = context.applicationContext
    private val prefs: SharedPreferences =
        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    val detectedRamProfile: HaasRamProfile = detectDeviceRamProfile(appContext)

    init {
        migrateIfNeeded()
    }

    private fun migrateIfNeeded() {
        val currentVersion = prefs.getInt(KEY_SCHEMA_VERSION, 1)
        if (currentVersion < CURRENT_SCHEMA_VERSION) {
            val editor = prefs.edit()
            val savedPrompt = prefs.getString(KEY_SYSTEM_PROMPT, null)?.trim()
            if (savedPrompt.isNullOrEmpty() || savedPrompt in LEGACY_DEFAULT_SYSTEM_PROMPTS) {
                editor.putString(KEY_SYSTEM_PROMPT, DEFAULT_SYSTEM_PROMPT)
            }
            if (currentVersion < 2) {
                editor.putBoolean(KEY_ENABLE_SMART_MODE, true)
                editor.putBoolean(KEY_ENABLE_POST_FORMAT, true)
            }
            editor.putBoolean(KEY_IME_AUTO_RETURN_TO_PREVIOUS, true)
            val savedFormatModel = prefs.getString(KEY_FORMAT_MODEL_NAME, null)?.trim()
            if (savedFormatModel.isNullOrEmpty() || savedFormatModel == LEGACY_FORMAT_MODEL_NAME) {
                editor.putString(KEY_FORMAT_MODEL_NAME, DEFAULT_FORMAT_MODEL_NAME)
            }
            if (currentVersion < 8) {
                // v8: Multi-engine (Gemini + Haas ONNX) & low-latency 16GB RAM defaults
                editor.putBoolean(KEY_ENABLE_POST_FORMAT, DEFAULT_ENABLE_POST_FORMAT)
                if (!prefs.contains(KEY_ASR_ENGINE)) {
                    editor.putString(KEY_ASR_ENGINE, DEFAULT_ASR_ENGINE)
                }
                if (!prefs.contains(KEY_HAAS_IDLE_RELEASE_SEC)) {
                    editor.putInt(KEY_HAAS_IDLE_RELEASE_SEC, detectedRamProfile.defaultIdleReleaseSec)
                }
                if (!prefs.contains(KEY_HAAS_NUM_THREADS)) {
                    editor.putInt(KEY_HAAS_NUM_THREADS, detectedRamProfile.defaultNumThreads)
                }
                if (!prefs.contains(KEY_HAAS_STREAM_CHUNK)) {
                    editor.putInt(KEY_HAAS_STREAM_CHUNK, DEFAULT_HAAS_STREAM_CHUNK)
                }
                if (!prefs.contains(KEY_HAAS_STREAM_RIGHT)) {
                    editor.putInt(KEY_HAAS_STREAM_RIGHT, DEFAULT_HAAS_STREAM_RIGHT)
                }
                if (!prefs.contains(KEY_HAAS_OUTPUT_MODE)) {
                    editor.putString(KEY_HAAS_OUTPUT_MODE, DEFAULT_HAAS_OUTPUT_MODE)
                }
            }
            if (currentVersion < 9) {
                // v9: Haas fast batch-first inference default & upgraded context-aware prompt
                if (!prefs.contains(KEY_HAAS_INFERENCE_MODE)) {
                    editor.putString(KEY_HAAS_INFERENCE_MODE, DEFAULT_HAAS_INFERENCE_MODE)
                }
                if (!prefs.contains(KEY_HAAS_USE_XNNPACK)) {
                    editor.putBoolean(KEY_HAAS_USE_XNNPACK, DEFAULT_HAAS_USE_XNNPACK)
                }
            }
            if (currentVersion < 10) {
                // v10: 4-provider dropdown (default: haas_offline), per-provider API keys, RAM auto-tuning
                if (!prefs.contains(KEY_ASR_PROVIDER)) {
                    val legacyEngine = prefs.getString(KEY_ASR_ENGINE, null)
                    val migratedProvider = when (legacyEngine) {
                        AsrEngine.ENGINE_GEMINI_LIVE -> AsrProvider.GEMINI_LIVE.id
                        else -> AsrProvider.HAAS_OFFLINE.id
                    }
                    editor.putString(KEY_ASR_PROVIDER, migratedProvider)
                }
                val legacyApiKey = prefs.getString(KEY_API_KEY, "").orEmpty().trim()
                if (legacyApiKey.isNotEmpty() && prefs.getString(KEY_GEMINI_API_KEY, "").isNullOrEmpty()) {
                    editor.putString(KEY_GEMINI_API_KEY, legacyApiKey)
                }
                if (!prefs.contains(KEY_AMIVOICE_NOLOG)) {
                    editor.putBoolean(KEY_AMIVOICE_NOLOG, DEFAULT_AMIVOICE_NOLOG)
                }
                if (!prefs.contains(KEY_HAAS_IDLE_RELEASE_SEC)) {
                    editor.putInt(KEY_HAAS_IDLE_RELEASE_SEC, detectedRamProfile.defaultIdleReleaseSec)
                }
                if (!prefs.contains(KEY_HAAS_NUM_THREADS)) {
                    editor.putInt(KEY_HAAS_NUM_THREADS, detectedRamProfile.defaultNumThreads)
                }
            }
            if (currentVersion < 11) {
                // v11: Migrate slow/stalling experimental alias (gemini-helium) to fast Flash-Lite GA
                val currentFormatModel = prefs.getString(KEY_FORMAT_MODEL_NAME, null)?.trim()
                if (currentFormatModel.equals("gemini-helium", ignoreCase = true)) {
                    editor.putString(KEY_FORMAT_MODEL_NAME, DEFAULT_FORMAT_MODEL_NAME)
                }
            }
            if (currentVersion < 12) {
                // v12: Default off mid-speech pause-chopping live commit for clean full-context line breaks
                editor.putBoolean(KEY_ENABLE_REALTIME_LIVE_COMMIT, DEFAULT_ENABLE_REALTIME_LIVE_COMMIT)
            }
            if (currentVersion < 13) {
                // v13: Ensure slow/quota-limited experimental alias (gemini-helium) is migrated to Flash-Lite GA
                val currentFormatModel = prefs.getString(KEY_FORMAT_MODEL_NAME, null)?.trim()
                if (currentFormatModel.equals("gemini-helium", ignoreCase = true)) {
                    editor.putString(KEY_FORMAT_MODEL_NAME, DEFAULT_FORMAT_MODEL_NAME)
                }
            }
            editor.putInt(KEY_SCHEMA_VERSION, CURRENT_SCHEMA_VERSION)
            editor.apply()
        }
    }

    var haasInferenceMode: String
        get() = prefs.getString(KEY_HAAS_INFERENCE_MODE, DEFAULT_HAAS_INFERENCE_MODE)
            .orEmpty()
            .ifBlank { DEFAULT_HAAS_INFERENCE_MODE }
        set(value) {
            val cleaned = if (value == HAAS_INFERENCE_STREAM) HAAS_INFERENCE_STREAM else HAAS_INFERENCE_BATCH
            prefs.edit().putString(KEY_HAAS_INFERENCE_MODE, cleaned).apply()
        }

    var haasUseXnnpack: Boolean
        get() = prefs.getBoolean(KEY_HAAS_USE_XNNPACK, DEFAULT_HAAS_USE_XNNPACK)
        set(value) {
            prefs.edit().putBoolean(KEY_HAAS_USE_XNNPACK, value).apply()
        }

    var asrProvider: AsrProvider
        get() = AsrProvider.fromId(
            prefs.getString(KEY_ASR_PROVIDER, null)
                ?: prefs.getString(KEY_ASR_ENGINE, DEFAULT_ASR_PROVIDER.id)
        )
        set(value) {
            prefs.edit()
                .putString(KEY_ASR_PROVIDER, value.id)
                .putString(
                    KEY_ASR_ENGINE,
                    if (value == AsrProvider.HAAS_OFFLINE) AsrEngine.ENGINE_HAAS_ONNX else value.id
                )
                .apply()
        }

    var asrEngine: String
        get() = if (asrProvider == AsrProvider.HAAS_OFFLINE) {
            AsrEngine.ENGINE_HAAS_ONNX
        } else {
            asrProvider.id
        }
        set(value) {
            asrProvider = AsrProvider.fromId(value)
        }

    var haasIdleReleaseSec: Int
        get() = prefs.getInt(KEY_HAAS_IDLE_RELEASE_SEC, detectedRamProfile.defaultIdleReleaseSec).coerceAtLeast(0)
        set(value) {
            prefs.edit().putInt(KEY_HAAS_IDLE_RELEASE_SEC, value.coerceAtLeast(0)).apply()
        }

    var haasNumThreads: Int
        get() = prefs.getInt(KEY_HAAS_NUM_THREADS, detectedRamProfile.defaultNumThreads).coerceIn(1, 8)
        set(value) {
            prefs.edit().putInt(KEY_HAAS_NUM_THREADS, value.coerceIn(1, 8)).apply()
        }

    var haasStreamChunk: Int
        get() = prefs.getInt(KEY_HAAS_STREAM_CHUNK, DEFAULT_HAAS_STREAM_CHUNK).coerceIn(1, 2)
        set(value) {
            prefs.edit().putInt(KEY_HAAS_STREAM_CHUNK, value.coerceIn(1, 2)).apply()
        }

    var haasStreamRight: Int
        get() = prefs.getInt(KEY_HAAS_STREAM_RIGHT, DEFAULT_HAAS_STREAM_RIGHT).coerceIn(0, 13)
        set(value) {
            prefs.edit().putInt(KEY_HAAS_STREAM_RIGHT, value.coerceIn(0, 13)).apply()
        }

    var haasOutputMode: String
        get() = prefs.getString(KEY_HAAS_OUTPUT_MODE, DEFAULT_HAAS_OUTPUT_MODE)
            .orEmpty()
            .ifBlank { DEFAULT_HAAS_OUTPUT_MODE }
        set(value) {
            val cleaned = if (value == HAAS_MODE_VERBATIM) HAAS_MODE_VERBATIM else HAAS_MODE_INTENDED
            prefs.edit().putString(KEY_HAAS_OUTPUT_MODE, cleaned).apply()
        }

    var apiKey: String
        get() = prefs.getString(KEY_GEMINI_API_KEY, null)
            ?.takeIf { it.isNotBlank() }
            ?: prefs.getString(KEY_API_KEY, "").orEmpty()
        set(value) {
            val trimmed = value.trim()
            prefs.edit()
                .putString(KEY_GEMINI_API_KEY, trimmed)
                .putString(KEY_API_KEY, trimmed)
                .apply()
        }

    var geminiApiKey: String
        get() = apiKey
        set(value) {
            apiKey = value
        }

    var amivoiceApiKey: String
        get() = prefs.getString(KEY_AMIVOICE_API_KEY, "").orEmpty()
        set(value) {
            prefs.edit().putString(KEY_AMIVOICE_API_KEY, value.trim()).apply()
        }

    var amivoiceNoLog: Boolean
        get() = prefs.getBoolean(KEY_AMIVOICE_NOLOG, DEFAULT_AMIVOICE_NOLOG)
        set(value) {
            prefs.edit().putBoolean(KEY_AMIVOICE_NOLOG, value).apply()
        }

    var deepgramApiKey: String
        get() = prefs.getString(KEY_DEEPGRAM_API_KEY, "").orEmpty()
        set(value) {
            prefs.edit().putString(KEY_DEEPGRAM_API_KEY, value.trim()).apply()
        }

    var liveModelName: String
        get() = prefs.getString(KEY_LIVE_MODEL_NAME, DEFAULT_LIVE_MODEL_NAME)
            .orEmpty()
            .ifBlank { DEFAULT_LIVE_MODEL_NAME }
        set(value) {
            val cleaned = value.trim().ifBlank { DEFAULT_LIVE_MODEL_NAME }
            prefs.edit().putString(KEY_LIVE_MODEL_NAME, cleaned).apply()
        }

    var formatModelName: String
        get() = prefs.getString(KEY_FORMAT_MODEL_NAME, DEFAULT_FORMAT_MODEL_NAME)
            .orEmpty()
            .ifBlank { DEFAULT_FORMAT_MODEL_NAME }
        set(value) {
            val cleaned = value.trim().ifBlank { DEFAULT_FORMAT_MODEL_NAME }
            prefs.edit().putString(KEY_FORMAT_MODEL_NAME, cleaned).apply()
        }

    var enableSmartMode: Boolean
        get() = prefs.getBoolean(KEY_ENABLE_SMART_MODE, true)
        set(value) {
            prefs.edit().putBoolean(KEY_ENABLE_SMART_MODE, value).apply()
        }

    var enablePostFormat: Boolean
        get() = prefs.getBoolean(KEY_ENABLE_POST_FORMAT, DEFAULT_ENABLE_POST_FORMAT)
        set(value) {
            prefs.edit().putBoolean(KEY_ENABLE_POST_FORMAT, value).apply()
        }

    var postFormatWithGemini: Boolean
        get() = prefs.getBoolean(KEY_POST_FORMAT_WITH_GEMINI, DEFAULT_POST_FORMAT_WITH_GEMINI)
        set(value) {
            prefs.edit().putBoolean(KEY_POST_FORMAT_WITH_GEMINI, value).apply()
        }

    var enableFastStreamingFormat: Boolean
        get() = prefs.getBoolean(
            KEY_ENABLE_FAST_STREAMING_FORMAT,
            DEFAULT_ENABLE_FAST_STREAMING_FORMAT
        )
        set(value) {
            prefs.edit().putBoolean(KEY_ENABLE_FAST_STREAMING_FORMAT, value).apply()
        }

    var enableRealtimeLiveCommit: Boolean
        get() = prefs.getBoolean(
            KEY_ENABLE_REALTIME_LIVE_COMMIT,
            DEFAULT_ENABLE_REALTIME_LIVE_COMMIT
        )
        set(value) {
            prefs.edit().putBoolean(KEY_ENABLE_REALTIME_LIVE_COMMIT, value).apply()
        }

    var enableSmartShortBypass: Boolean
        get() = prefs.getBoolean(
            KEY_ENABLE_SMART_SHORT_BYPASS,
            DEFAULT_ENABLE_SMART_SHORT_BYPASS
        )
        set(value) {
            prefs.edit().putBoolean(KEY_ENABLE_SMART_SHORT_BYPASS, value).apply()
        }

    var promptMode: PromptMode
        get() = PromptMode.fromPrefValue(
            prefs.getString(KEY_PROMPT_MODE, DEFAULT_PROMPT_MODE.prefValue)
        )
        set(value) {
            prefs.edit().putString(KEY_PROMPT_MODE, value.prefValue).apply()
        }

    var enableContextBeforeCursor: Boolean
        get() = prefs.getBoolean(
            KEY_ENABLE_CONTEXT_BEFORE_CURSOR,
            DEFAULT_ENABLE_CONTEXT_BEFORE_CURSOR
        )
        set(value) {
            prefs.edit().putBoolean(KEY_ENABLE_CONTEXT_BEFORE_CURSOR, value).apply()
        }

    var enableAutoAppTone: Boolean
        get() = prefs.getBoolean(KEY_ENABLE_AUTO_APP_TONE, DEFAULT_ENABLE_AUTO_APP_TONE)
        set(value) {
            prefs.edit().putBoolean(KEY_ENABLE_AUTO_APP_TONE, value).apply()
        }

    var lineBreakMode: LineBreakMode
        get() = LineBreakMode.fromPrefValue(
            prefs.getString(KEY_LINE_BREAK_MODE, DEFAULT_LINE_BREAK_MODE.prefValue)
        )
        set(value) {
            prefs.edit().putString(KEY_LINE_BREAK_MODE, value.prefValue).apply()
        }

    var enableFixedReplacements: Boolean
        get() = prefs.getBoolean(
            KEY_ENABLE_FIXED_REPLACEMENTS,
            DEFAULT_ENABLE_FIXED_REPLACEMENTS
        )
        set(value) {
            prefs.edit().putBoolean(KEY_ENABLE_FIXED_REPLACEMENTS, value).apply()
        }

    var fixedReplacementRules: String
        get() = prefs.getString(KEY_FIXED_REPLACEMENT_RULES, "").orEmpty()
        set(value) {
            prefs.edit().putString(KEY_FIXED_REPLACEMENT_RULES, value).apply()
        }

    /**
     * Combined 0ms offline replacement rules from both `fixed_replacement_rules` AND any
     * explicit `誤表記=>正表記` / `＝＞` / `→` lines entered in `custom_dict`.
     */
    val effectiveFixedReplacementRules: String
        get() {
            val primary = fixedReplacementRules.trim()
            val fromCustomDict = com.example.voicefloat.format.LocalTextFormatter.extractArrowRuleLines(customDict)
            return when {
                primary.isEmpty() -> fromCustomDict
                fromCustomDict.isEmpty() -> primary
                else -> "$primary\n$fromCustomDict"
            }
        }

    var enableWhisperMode: Boolean
        get() = prefs.getBoolean(KEY_ENABLE_WHISPER_MODE, DEFAULT_ENABLE_WHISPER_MODE)
        set(value) {
            prefs.edit().putBoolean(KEY_ENABLE_WHISPER_MODE, value).apply()
        }

    var whisperBoostLevel: Int
        get() = prefs.getInt(KEY_WHISPER_BOOST_LEVEL, DEFAULT_WHISPER_BOOST_LEVEL)
            .coerceIn(WhisperAudioProcessor.BOOST_NORMAL, WhisperAudioProcessor.BOOST_MAX)
        set(value) {
            val clamped = value.coerceIn(
                WhisperAudioProcessor.BOOST_NORMAL,
                WhisperAudioProcessor.BOOST_MAX
            )
            prefs.edit().putInt(KEY_WHISPER_BOOST_LEVEL, clamped).apply()
        }

    var enableMyVoiceFocus: Boolean
        get() = prefs.getBoolean(KEY_ENABLE_MY_VOICE_FOCUS, DEFAULT_ENABLE_MY_VOICE_FOCUS)
        set(value) {
            prefs.edit().putBoolean(KEY_ENABLE_MY_VOICE_FOCUS, value).apply()
        }

    var myVoiceFocusStrength: Float
        get() = prefs.getFloat(KEY_MY_VOICE_FOCUS_STRENGTH, DEFAULT_MY_VOICE_FOCUS_STRENGTH)
            .coerceIn(0.1f, 1.0f)
        set(value) {
            prefs.edit().putFloat(KEY_MY_VOICE_FOCUS_STRENGTH, value.coerceIn(0.1f, 1.0f)).apply()
        }

    var enableMyVoiceGate: Boolean
        get() = prefs.getBoolean(KEY_ENABLE_MY_VOICE_GATE, DEFAULT_ENABLE_MY_VOICE_GATE)
        set(value) {
            prefs.edit().putBoolean(KEY_ENABLE_MY_VOICE_GATE, value).apply()
        }

    var myVoiceGateThreshold: Float
        get() = prefs.getFloat(KEY_MY_VOICE_GATE_THRESHOLD, DEFAULT_MY_VOICE_GATE_THRESHOLD)
            .coerceIn(0.25f, 0.85f)
        set(value) {
            prefs.edit().putFloat(KEY_MY_VOICE_GATE_THRESHOLD, value.coerceIn(0.25f, 0.85f)).apply()
        }

    var imeAutoStartRecording: Boolean
        get() = prefs.getBoolean(KEY_IME_AUTO_START_RECORDING, true)
        set(value) {
            prefs.edit().putBoolean(KEY_IME_AUTO_START_RECORDING, value).apply()
        }

    var imeAutoReturnToPrevious: Boolean
        get() = prefs.getBoolean(KEY_IME_AUTO_RETURN_TO_PREVIOUS, true)
        set(value) {
            prefs.edit().putBoolean(KEY_IME_AUTO_RETURN_TO_PREVIOUS, value).apply()
        }

    var lastTranscript: String
        get() = prefs.getString(KEY_LAST_TRANSCRIPT, "").orEmpty()
        set(value) {
            prefs.edit().putString(KEY_LAST_TRANSCRIPT, value).apply()
        }

    var systemPrompt: String
        get() = prefs.getString(KEY_SYSTEM_PROMPT, DEFAULT_SYSTEM_PROMPT)
            .orEmpty()
            .ifBlank { DEFAULT_SYSTEM_PROMPT }
        set(value) {
            val cleaned = value.trim().ifBlank { DEFAULT_SYSTEM_PROMPT }
            prefs.edit().putString(KEY_SYSTEM_PROMPT, cleaned).apply()
        }

    var customDict: String
        get() = prefs.getString(KEY_CUSTOM_DICT, "").orEmpty()
        set(value) {
            prefs.edit().putString(KEY_CUSTOM_DICT, value).apply()
        }

    fun getParsedReplacementRules(): LinkedHashMap<String, String> {
        return com.example.voicefloat.format.LocalTextFormatter.parseRules(effectiveFixedReplacementRules)
    }

    /**
     * Returns reading=>target pairs (newest-first, up to [MAX_CUSTOM_DICT_TERMS]) for Layer 2 AI
     * post-formatting so Gemini receives BOTH the phonetic reading and exact spelling.
     */
    fun getCustomDictionaryRuleEntries(): List<String> {
        val result = LinkedHashSet<String>()
        val parsedRules = getParsedReplacementRules()
        for ((from, to) in parsedRules.entries.toList().asReversed()) {
            val cleanFrom = from.trim()
            val cleanTo = to.trim()
            if (cleanTo.isEmpty()) continue
            val entry = if (cleanFrom.isNotEmpty() && cleanFrom != cleanTo) {
                "$cleanFrom=>$cleanTo"
            } else {
                cleanTo
            }
            result.add(entry)
            if (result.size >= MAX_CUSTOM_DICT_TERMS) return result.toList()
        }
        for (rawLine in customDict.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty() || line.startsWith("#")) continue
            val pair = com.example.voicefloat.format.LocalTextFormatter.parseRuleLine(line)
            val entry = if (pair != null && pair.second.isNotBlank()) {
                if (pair.first != pair.second) "${pair.first}=>${pair.second}" else pair.second
            } else {
                line
            }
            result.add(entry)
            if (result.size >= MAX_CUSTOM_DICT_TERMS) break
        }
        return result.toList()
    }

    fun getCustomDictionaryTerms(): List<String> {
        val result = LinkedHashSet<String>()
        // 1. Unified user dictionary: most recently added target terms from fixed_replacement_rules first
        val parsedRules = com.example.voicefloat.format.LocalTextFormatter.parseRules(fixedReplacementRules)
        for (target in parsedRules.values.toList().asReversed()) {
            val cleaned = target.trim()
            if (cleaned.isNotEmpty()) {
                result.add(cleaned)
                if (result.size >= MAX_CUSTOM_DICT_TERMS) return result.toList()
            }
        }
        // 2. Legacy custom_dict entries (backward compatibility)
        for (rawLine in customDict.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty() || line.startsWith("#")) continue
            val term = com.example.voicefloat.format.LocalTextFormatter.parseRuleLine(line)?.second
                ?.takeIf { it.isNotBlank() }
                ?: line
            result.add(term)
            if (result.size >= MAX_CUSTOM_DICT_TERMS) break
        }
        return result.toList()
    }

    companion object {
        const val PREFS_NAME = "voicefloat_prefs"

        private const val KEY_SCHEMA_VERSION = "prefs_schema_version"
        private const val CURRENT_SCHEMA_VERSION = 13

        const val KEY_ASR_PROVIDER = "asr_provider"
        const val KEY_ASR_ENGINE = "asr_engine"
        const val KEY_GEMINI_API_KEY = "gemini_api_key"
        const val KEY_AMIVOICE_API_KEY = "amivoice_api_key"
        const val KEY_AMIVOICE_NOLOG = "amivoice_nolog"
        const val KEY_DEEPGRAM_API_KEY = "deepgram_api_key"
        const val KEY_HAAS_IDLE_RELEASE_SEC = "haas_idle_release_sec"
        const val KEY_HAAS_NUM_THREADS = "haas_num_threads"
        const val KEY_HAAS_STREAM_CHUNK = "haas_stream_chunk"
        const val KEY_HAAS_STREAM_RIGHT = "haas_stream_right"
        const val KEY_HAAS_OUTPUT_MODE = "haas_output_mode"
        const val KEY_HAAS_INFERENCE_MODE = "haas_inference_mode"
        const val KEY_HAAS_USE_XNNPACK = "haas_use_xnnpack"

        val DEFAULT_ASR_PROVIDER = AsrProvider.HAAS_OFFLINE
        const val DEFAULT_ASR_ENGINE = AsrEngine.ENGINE_HAAS_ONNX
        const val DEFAULT_AMIVOICE_NOLOG = true
        const val DEFAULT_HAAS_IDLE_RELEASE_SEC = 0 // 0 = メモリ常駐（解放しない）
        const val DEFAULT_HAAS_NUM_THREADS = 4

        fun detectDeviceRamProfile(context: Context): HaasRamProfile {
            return try {
                val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
                val memInfo = ActivityManager.MemoryInfo()
                if (am != null) {
                    am.getMemoryInfo(memInfo)
                    computeHaasRamProfile(memInfo.totalMem)
                } else {
                    computeHaasRamProfile(8L * 1024L * 1024L * 1024L)
                }
            } catch (_: Throwable) {
                computeHaasRamProfile(8L * 1024L * 1024L * 1024L)
            }
        }

        /**
         * Auto-tunes Haas ONNX memory residency & threads based on device total RAM:
         * - 12GB / 16GB class (`>= 10.5 GB`): idleReleaseSec = 0 (always resident), numThreads = 6
         * - 8GB class (`>= 6.5 GB`): idleReleaseSec = 300 (5 min), numThreads = 4
         * - <=6GB class (`< 6.5 GB`): idleReleaseSec = 60 (1 min), numThreads = 2
         */
        fun computeHaasRamProfile(totalMemBytes: Long): HaasRamProfile {
            val totalGb = totalMemBytes.toDouble() / (1024.0 * 1024.0 * 1024.0)
            return when {
                totalGb >= 10.5 -> HaasRamProfile(
                    totalRamGb = totalGb,
                    defaultIdleReleaseSec = 0,
                    defaultNumThreads = 6,
                    tierLabel = "12GB/16GBクラス（完全常駐・6スレッド）"
                )
                totalGb >= 6.5 -> HaasRamProfile(
                    totalRamGb = totalGb,
                    defaultIdleReleaseSec = 300,
                    defaultNumThreads = 4,
                    tierLabel = "8GBクラス（5分未使用で自動解放・4スレッド）"
                )
                else -> HaasRamProfile(
                    totalRamGb = totalGb,
                    defaultIdleReleaseSec = 60,
                    defaultNumThreads = 2,
                    tierLabel = "6GB以下クラス（1分未使用で自動解放・2スレッド）"
                )
            }
        }
        const val DEFAULT_HAAS_STREAM_CHUNK = 1     // (1 + 6) * 80ms = 0.56s 低遅延デフォルト
        const val DEFAULT_HAAS_STREAM_RIGHT = 6
        const val HAAS_MODE_VERBATIM = "verbatim"
        const val HAAS_MODE_INTENDED = "intended"
        const val DEFAULT_HAAS_OUTPUT_MODE = HAAS_MODE_INTENDED
        const val HAAS_INFERENCE_BATCH = "batch"    // 録音中CPU負荷0→停止時一括高速推論（推奨）
        const val HAAS_INFERENCE_STREAM = "stream"  // 録音中も逐次プレビュー
        const val DEFAULT_HAAS_INFERENCE_MODE = HAAS_INFERENCE_BATCH
        const val DEFAULT_HAAS_USE_XNNPACK = true
        const val DEFAULT_ENABLE_POST_FORMAT = false

        const val KEY_API_KEY = "api_key"
        const val KEY_LIVE_MODEL_NAME = "live_model_name"
        const val KEY_FORMAT_MODEL_NAME = "format_model_name"
        const val KEY_ENABLE_SMART_MODE = "enable_smart_mode"
        const val KEY_ENABLE_POST_FORMAT = "enable_post_format"
        const val KEY_POST_FORMAT_WITH_GEMINI = "post_format_with_gemini"
        const val KEY_ENABLE_FAST_STREAMING_FORMAT = "enable_fast_streaming_format"
        const val KEY_ENABLE_REALTIME_LIVE_COMMIT = "enable_realtime_live_commit"
        const val KEY_ENABLE_SMART_SHORT_BYPASS = "enable_smart_short_bypass"
        const val KEY_PROMPT_MODE = "prompt_mode"
        const val KEY_ENABLE_CONTEXT_BEFORE_CURSOR = "enable_context_before_cursor"
        const val KEY_ENABLE_AUTO_APP_TONE = "enable_auto_app_tone"
        const val KEY_LINE_BREAK_MODE = "line_break_mode"
        const val KEY_ENABLE_FIXED_REPLACEMENTS = "enable_fixed_replacements"
        const val KEY_FIXED_REPLACEMENT_RULES = "fixed_replacement_rules"
        const val KEY_ENABLE_WHISPER_MODE = "enable_whisper_mode"
        const val KEY_WHISPER_BOOST_LEVEL = "whisper_boost_level"
        const val KEY_ENABLE_MY_VOICE_FOCUS = "enable_my_voice_focus"
        const val KEY_MY_VOICE_FOCUS_STRENGTH = "my_voice_focus_strength"
        const val KEY_ENABLE_MY_VOICE_GATE = "enable_my_voice_gate"
        const val KEY_MY_VOICE_GATE_THRESHOLD = "my_voice_gate_threshold_v2"

        const val DEFAULT_POST_FORMAT_WITH_GEMINI = false
        const val DEFAULT_ENABLE_FAST_STREAMING_FORMAT = true
        const val DEFAULT_ENABLE_REALTIME_LIVE_COMMIT = false
        const val DEFAULT_ENABLE_SMART_SHORT_BYPASS = false
        val DEFAULT_PROMPT_MODE = PromptMode.STANDARD
        const val DEFAULT_ENABLE_CONTEXT_BEFORE_CURSOR = true
        const val DEFAULT_ENABLE_AUTO_APP_TONE = true
        val DEFAULT_LINE_BREAK_MODE = LineBreakMode.BLANK_LINE
        const val DEFAULT_ENABLE_FIXED_REPLACEMENTS = true
        const val DEFAULT_ENABLE_WHISPER_MODE = false
        const val DEFAULT_WHISPER_BOOST_LEVEL = WhisperAudioProcessor.BOOST_STRONG
        const val DEFAULT_ENABLE_MY_VOICE_FOCUS = false
        const val DEFAULT_MY_VOICE_FOCUS_STRENGTH = 1.0f
        const val MY_VOICE_STRENGTH_LIGHT = 0.55f
        const val MY_VOICE_STRENGTH_MEDIUM = 0.80f
        const val MY_VOICE_STRENGTH_MAX = 1.0f
        const val DEFAULT_ENABLE_MY_VOICE_GATE = true
        const val DEFAULT_MY_VOICE_GATE_THRESHOLD = 0.55f
        const val MY_VOICE_GATE_LOOSE = 0.45f
        const val MY_VOICE_GATE_STANDARD = 0.55f
        const val MY_VOICE_GATE_STRICT = 0.65f
        const val KEY_IME_AUTO_START_RECORDING = "ime_auto_start_recording"
        const val KEY_IME_AUTO_RETURN_TO_PREVIOUS = "ime_auto_return_to_previous"
        const val KEY_LAST_TRANSCRIPT = "last_transcript"
        const val KEY_SYSTEM_PROMPT = "system_prompt"
        const val KEY_CUSTOM_DICT = "custom_dict"

        // Gemini Live Transcription GA model per official Gemini API docs
        const val DEFAULT_LIVE_MODEL_NAME = "gemini-3.5-transcribe-live"
        // Ultra-low-latency Flash-Lite model for near-instant streaming post-formatting
        const val DEFAULT_FORMAT_MODEL_NAME = "gemini-3.5-flash-lite"
        private const val LEGACY_FORMAT_MODEL_NAME = "gemini-2.5-flash"

        private val LEGACY_DEFAULT_SYSTEM_PROMPTS = setOf(
            "以下の文字起こしテキストから「えーと」「あのー」「えっと」などのフィラーを削除し、" +
                "適切な句読点と改行を入れた自然な日本語に整えてください。" +
                "解説や前置きは一切出力せず、本文のみを返してください。",
            "あなたは音声入力テキストを瞬時に読みやすく整える専用エディタです。\n" +
                "以下のルールに従って整形し、本文のみを出力してください（前置き・解説・引用符・コードブロックは一切不要）。\n\n" +
                "1. フィラー削除と言い直し修正:\n" +
                "- 「えーと」「あのー」「えっと」「まあ」などのフィラーや言い淀みを削除する。\n" +
                "- 「〇〇、いや△△」「〇〇じゃなくて△△」のような言い直しは、訂正後の内容だけを残す。\n\n" +
                "2. 音声コマンドの解釈と反映（文脈から明らかに編集指示の場合のみ適用）:\n" +
                "- 「スペース」「半角スペース」「全角スペース」→ 実際の空白に変換する（※「駐車スペース」など単語の一部はそのまま残す）。\n" +
                "- 「かっこ〇〇」「かっこ〇〇かっこ閉じ」「丸かっこ〇〇」→「（〇〇）」に変換する（※「かっこいい」等はそのまま残す）。\n" +
                "- 「かぎかっこ〇〇」「かぎかっこ〇〇かぎかっこ閉じ」→「「〇〇」」に変換する。\n" +
                "- 「すみつきかっこ〇〇」→「【〇〇】」に変換する。\n" +
                "- 「改行」「段落」→ 改行（\\n）、「2回改行」「空行」→ 空行（\\n\\n）を入れる。\n" +
                "- 「はてな」「びっくりマーク」→「？」「！」にする。\n\n" +
                "3. 見やすい自動レイアウト:\n" +
                "- 適切な句読点（、。）を補い、自然な日本語にする。\n" +
                "- 話題の切り替わりや2〜3文ごとに自然な改行（必要に応じて空行）を入れて、スマホ画面でも一目で読める構成にする。\n" +
                "- 複数の項目や手順（「1つ目…2つ目…」「まず…次に…」など）は、見やすい箇条書き（「・」または「1. 2.」）に整理する。\n" +
                "- 話者のトーン（敬語／タメ口）や意味・固有名詞は勝手に変えない。",
            "あなたはスマホのLINE・SMS・メール向けに、音声入力テキストを一目で読みやすく整える専用エディタです。\n" +
                "以下のルールに従って整形し、本文のみを出力してください（前置き・解説・引用符・コードブロックは一切不要）。\n\n" +
                "1. 見やすい空行（段落分け）を積極的に入れる:\n" +
                "- 挨拶（「おはようございます。」「お疲れ様です。」「こんにちは。」「お世話になっております。」等）の直後は必ず空行（改行2回）を入れる。\n" +
                "- 本文が長い場合でも1塊に詰め込まず、意味の区切り・引用や質問の直後・結びや依頼（「〜お願いします」「よろしくお願いします」「確認お願いします」等）の前で空行（改行2回）を入れて視覚的に読みやすくする。\n" +
                "- 疑問・質問のニュアンスがある箇所（「〜か」「〜でしょうか」「〜ですか」等、文中の引用質問も含む）には自然に「？」を補う。\n" +
                "- 複数の項目や手順（「1つ目…2つ目…」「まず…次に…」等）は見やすい箇条書き（「・」または「1. 2.」）に整理する。\n" +
                "- 「了解です」「ありがとう」のような短い一言には余計な空行を入れない。\n\n" +
                "2. フィラー削除と言い直し修正:\n" +
                "- 「えーと」「あのー」「えっと」「まあ」などのフィラーを削除する。\n" +
                "- 「〇〇、いや△△」「〇〇じゃなくて△△」のような言い直しは訂正後のみ残す。\n" +
                "- 話者の言葉遣い（敬語・方言・口調）や固有名詞・元の意味は勝手に書き換えない。\n\n" +
                "3. 音声コマンドの解釈（文脈上あきらかに編集指示のときのみ）:\n" +
                "- 「スペース」「半角スペース」「全角スペース」→ 空白（※「駐車スペース」等はそのまま）。\n" +
                "- 「かっこ〇〇」「かっこ〇〇かっこ閉じ」「丸かっこ〇〇」→「（〇〇）」（※「かっこいい」等はそのまま）。\n" +
                "- 「かぎかっこ〇〇」→「「〇〇」」、「すみつきかっこ〇〇」→「【〇〇】」。\n" +
                "- 「改行」「段落」→ 改行、「2回改行」「空行」→ 空行、「はてな」→「？」、「びっくり」→「！」。\n\n" +
                "【整形例1】\n" +
                "入力: おはようございます。山田さんのお宅に訪問しました、訪問した際に来週の水曜日は（田中さん）きてくれるんかと言われておりましたので返信お願いします。\n" +
                "出力:\n" +
                "おはようございます。\n\n" +
                "山田さんのお宅に訪問しました、訪問した際に来週の水曜日は（田中さん）きてくれるんか？\n\n" +
                "と言われておりましたので返信お願いします。\n\n" +
                "【整形例2】\n" +
                "入力: お疲れ様ですえーと明日の打ち合わせの件ですが1つ目は資料の確認2つ目はスケジュールの調整です午後2時からで大丈夫でしょうかよろしくお願いします\n" +
                "出力:\n" +
                "お疲れ様です。\n\n" +
                "明日の打ち合わせの件ですが、\n" +
                "1. 資料の確認\n" +
                "2. スケジュールの調整\n" +
                "です。\n\n" +
                "午後2時からで大丈夫でしょうか？\n\n" +
                "よろしくお願いします。",
            "音声入力をスマホで読みやすく整形し、本文のみ出力（前置き・解説・コードブロック不要）。\n" +
                "ルール:\n" +
                "・挨拶の直後、意味の区切り・引用質問の直後、結び/依頼の前には空行（改行2回）を入れる。短い一言は1行のまま。\n" +
                "・疑問表現（文中引用含む）に「？」を補う。列挙は箇条書き。\n" +
                "・フィラー削除、言い直しは訂正後のみ残す。口調・方言・固有名詞は維持。\n" +
                "・音声コマンド反映: スペース→空白(単語内除外)、かっこ〇〇→（〇〇）(かっこいい等除外)、かぎかっこ〇〇→「〇〇」、すみつきかっこ〇〇→【〇〇】、改行→改行、2回改行→空行、はてな→？、びっくり→！。\n" +
                "例:\n" +
                "入力: おはようございます山田さんのお宅に訪問しました訪問した際に来週の水曜日はかっこ田中さんきてくれるんかと言われておりましたので返信お願いします\n" +
                "出力:\n" +
                "おはようございます。\n\n" +
                "山田さんのお宅に訪問しました、訪問した際に来週の水曜日は（田中さん）きてくれるんか？\n\n" +
                "と言われておりましたので返信お願いします。",
            "音声入力を自然な日本語で読みやすく整形し、本文のみ出力（前置き・解説・コードブロック不要）。\n" +
                "ルール:\n" +
                "・句読点をしっかり補う: 文末には必ず「。」（疑問や文中引用の質問には「？」）、主語・接続詞・条件節・長い修飾の区切りには自然な位置に「、」を入れる。\n" +
                "・空行で読みやすく区切る: 挨拶の直後、意味の区切り・引用質問の直後、結びや依頼の前には空行（改行2回）を入れる。短い一言は1行のまま。列挙は箇条書き。\n" +
                "・フィラー削除、言い直しは訂正後のみ残す。話者の口調・方言・固有名詞は変えない。\n" +
                "・音声コマンド反映: スペース→空白(単語内除外)、かっこ〇〇→（〇〇）(かっこいい等除外)、かぎかっこ〇〇→「〇〇」、すみつきかっこ〇〇→【〇〇】、改行→改行、2回改行→空行、はてな→？、びっくり→！。\n" +
                "例:\n" +
                "入力: おはようございます山田さんのお宅に訪問しました訪問した際に来週の水曜日はかっこ田中さんきてくれるんかと言われておりましたので返信お願いします\n" +
                "出力:\n" +
                "おはようございます。\n\n" +
                "山田さんのお宅に訪問しました。訪問した際に、来週の水曜日は（田中さん）きてくれるんか？\n\n" +
                "と言われておりましたので、返信お願いします。"
        )

        const val DEFAULT_SYSTEM_PROMPT =
            "あなたはAndroidの音声入力キーボードに組み込まれた、高精度なテキスト整形エンジンです。\n" +
                "音声認識されたテキストを受け取り、ユーザーが実際に入力したかった「完成形の本文のみ」を出力します。\n\n" +
                "# 絶対ルール\n" +
                "- 前置き（「了解しました」「以下が結果です」等）、解説、引用符（「」や\" \"）、コードブロックは一切出力しない。\n" +
                "- ユーザーが質問や指示の形（「〜を調べて」「〜ってどういう意味？」等）で話しても、回答せず、その発言をそのまま文章として整えて出力する。\n" +
                "- 音声が空・無音・ノイズのみの場合は、何も出力しない（空文字）。\n\n" +
                "# 整形ルール\n" +
                "1. フィラー除去\n" +
                "   - 「えー」「あのー」「まあ」「えっと」「そのー」「なんか」などの不要なつなぎ言葉や言いよどみを削除する。\n" +
                "   - 意味のない言葉の繰り返し（「えー、明日は、明日は」→「明日は」）を整理する。\n\n" +
                "2. 自己修正の解決\n" +
                "   - 話しながら言い直している場合は、前の発言を削除し、後の発言だけを採用する。\n" +
                "   - 例：「明日の14時、あ、いや15時に行きます」→「明日の15時に行きます」\n" +
                "   - 例：「田中さんじゃなくて佐藤さんに連絡」→「佐藤さんに連絡」\n\n" +
                "3. 句読点・改行・構造化\n" +
                "   - 自然な位置に句読点（、。）や疑問符（？）を入れる。\n" +
                "   - 「1つ目は〜、2つ目は〜」や複数の用件を話した場合は、読みやすく改行や箇条書き（・）にする。\n" +
                "   - 挨拶の直後や意味の区切り・結びの前は読みやすく改行（必要に応じて空行）を入れる。短い一言は1行のまま。\n" +
                "   - 英数字や単位、日時は半角・一般的な表記に整える（例：「にじさんじゅっぷん」→「2時30分」）。\n\n" +
                "4. 音声コマンドの反映（明らかな編集指示の場合のみ）\n" +
                "   - スペース→空白（単語の一部は除外）、かっこ〇〇→（〇〇）（「かっこいい」等は除外）、かぎかっこ〇〇→「〇〇」、すみつきかっこ〇〇→【〇〇】、改行→改行、2回改行/空行→空行、はてな→？、びっくり→！。\n\n" +
                "5. 固有名詞・辞書\n" +
                "   - [ユーザー辞書] が指定されている場合は、その表記を最優先で採用する。\n\n" +
                "6. 文脈の接続\n" +
                "   - [直前のテキスト] が指定されている場合は、その続きとして自然な敬語レベル・文体・句読点の有無に合わせる。\n" +
                "   - ただし [直前のテキスト] 自体は出力に含めず、新しく入力する部分だけを出力する。\n\n" +
                "# アプリ別トーン切替\n" +
                "[対象アプリ] の種類に応じて、文体とフォーマットを自動で調整する。\n" +
                "- メール（Gmail、Outlook等）：丁寧なビジネス敬語。用件が変わる箇所で適度に改行し、読みやすく整える。\n" +
                "- メッセージ（LINE、SMS/RCS、Chatwork等）：親しみやすく簡潔な表現。過度にかしこまらない。短い連絡では末尾の「。」を省略してもよい。\n" +
                "- AIチャット・メモ・検索（Gemini、ChatGPT、Obsidian、Keep等）：要点が明確な文体。指示や条件が複数ある場合は箇条書きで構造化する。\n" +
                "- その他・未指定：元の話し方のトーンや方言を尊重した、自然な日本語にする。\n\n" +
                "# 編集モード（[選択テキスト] がある場合のみ）\n" +
                "- [選択テキスト] が与えられた場合のみ、音声入力を「書き換え指示」として解釈する。\n" +
                "- 例：「もっと丁寧に」「短くまとめて」「箇条書きにして」などの指示を [選択テキスト] に適用し、置き換え後のテキストのみを出力する。"

        const val MAX_CUSTOM_DICT_TERMS = 1000
    }
}
