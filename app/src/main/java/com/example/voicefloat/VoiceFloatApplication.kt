package com.example.voicefloat

import android.app.Application
import android.content.Context
import android.os.SystemClock
import android.util.Log
import com.example.voicefloat.format.GeminiPostFormatter
import com.example.voicefloat.format.KanjiReadingMatcher
import com.example.voicefloat.format.LocalTextFormatter
import java.util.concurrent.Executors

/**
 * Process-level Application entry point that eagerly prewarms heavy offline/online resources
 * on background threads as soon as the app or IME process starts (zero main-thread blocking,
 * zero extra permissions).
 *
 * Preloaded into process-wide singletons shared between `MainActivity` and `VoiceFloatImeService`:
 * 1. Haas-ja-v1.5 ONNX `OrtSession` (`HaasRuntimePool`) -> eliminates ~2s morning cold-start lag
 * 2. 6,683-entry Kanji reading dictionary (`KanjiReadingMatcher`)
 * 3. Compiled user dictionary regex / phonetic Trie (`LocalTextFormatter`)
 * 4. Cached 192-dim speaker voiceprint (`HaasVoiceprintManager`)
 * 5. Gemini HTTP/2 TLS connection pool (`GeminiPostFormatter`)
 */
class VoiceFloatApplication : Application() {

    override fun onCreate() {
        super.onCreate()
        prewarmProcess(this)
    }

    companion object {
        private val warmupExecutor = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "VoiceText-Prewarm").apply {
                isDaemon = true
                priority = Thread.NORM_PRIORITY
            }
        }

        fun prewarmProcess(
            context: Context,
            onHaasReady: (() -> Unit)? = null
        ) {
            val appCtx = context.applicationContext
            // Register AssetManager context immediately without blocking the UI thread
            KanjiReadingMatcher.initAsync(appCtx)

            warmupExecutor.execute {
                val t0 = SystemClock.uptimeMillis()
                val prefs = Prefs(appCtx)

                // 1. Ensure Kanji reading table + user dictionary regex/Trie are compiled in RAM
                KanjiReadingMatcher.init(appCtx)
                if (prefs.enableFixedReplacements) {
                    LocalTextFormatter.prewarm(prefs.effectiveFixedReplacementRules)
                }

                // 2. Cache My Voice 192-dim voiceprint in memory so startSession() never hits disk
                if (prefs.enableMyVoiceFocus) {
                    HaasVoiceprintManager.loadVoiceprint(appCtx)
                }

                // 3. Pre-warm Gemini HTTP/2 TLS socket when AI post-formatting is enabled
                if (prefs.apiKey.isNotBlank() &&
                    (prefs.enablePostFormat || prefs.postFormatWithGemini)
                ) {
                    GeminiPostFormatter.prewarmConnection(prefs.apiKey, prefs.formatModelName)
                }

                // 4. Preload Haas ONNX singleton into RAM if Haas offline is selected & downloaded
                if (prefs.asrProvider == AsrProvider.HAAS_OFFLINE &&
                    HaasModelManager.isModelReady(appCtx)
                ) {
                    if (HaasOnnxEngine.isSingletonLoaded()) {
                        onHaasReady?.invoke()
                    } else {
                        HaasOnnxEngine(appCtx, prefs).prepare(
                            onReady = {
                                val elapsed = SystemClock.uptimeMillis() - t0
                                Log.i(
                                    LiveTranscribeClient.PERF_TAG,
                                    "VoiceFloatApplication prewarm complete (Haas ready in ${elapsed}ms)"
                                )
                                onHaasReady?.invoke()
                            },
                            onError = { err ->
                                Log.w(LiveTranscribeClient.PERF_TAG, "Prewarm Haas skipped: $err")
                            }
                        )
                    }
                } else {
                    val elapsed = SystemClock.uptimeMillis() - t0
                    Log.i(
                        LiveTranscribeClient.PERF_TAG,
                        "VoiceFloatApplication prewarm complete (non-Haas in ${elapsed}ms)"
                    )
                }
            }
        }
    }
}
