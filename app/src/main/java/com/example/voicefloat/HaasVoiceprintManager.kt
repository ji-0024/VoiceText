package com.example.voicefloat

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.os.SystemClock
import android.util.Log
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlin.math.sqrt

/**
 * Extracts, validates, persists, and loads the user's 192-dim unit-length speaker voiceprint
 * using Haas-ja-v1.5's official ReDimNet2 network (`speaker.onnx`), strictly on-device.
 *
 * `speaker.onnx` is opened transiently during enrollment and immediately closed afterwards so
 * it consumes 0 MB of resident RAM during everyday typing.
 */
object HaasVoiceprintManager {

    private const val TAG = "HaasVoiceprintManager"
    private const val VOICEPRINT_FILENAME = "my_voiceprint.f32"
    const val EMBEDDING_DIM = 192
    const val SAMPLE_RATE = 16000
    const val MIN_ENROLLMENT_SEC = 1.0f
    const val MAX_ENROLLMENT_SEC = 30.0f
    private const val PCM16_INV_SCALE = 1.0f / 32768.0f

    private val lock = Any()
    private var cachedVoiceprint: FloatArray? = null
    private var cachedLastModified: Long = -1L

    fun getVoiceprintFile(context: Context): File {
        return File(HaasModelManager.getModelDir(context), VOICEPRINT_FILENAME)
    }

    fun hasVoiceprint(context: Context): Boolean {
        val file = getVoiceprintFile(context)
        return file.isFile && file.length() == (EMBEDDING_DIM * 4L)
    }

    fun loadVoiceprint(context: Context): FloatArray? {
        val file = getVoiceprintFile(context)
        if (!file.isFile || file.length() != (EMBEDDING_DIM * 4L)) {
            synchronized(lock) {
                cachedVoiceprint = null
                cachedLastModified = -1L
            }
            return null
        }
        val mtime = file.lastModified()
        synchronized(lock) {
            val cached = cachedVoiceprint
            if (cached != null && cachedLastModified == mtime) {
                return cached
            }
        }
        return try {
            val raw = HaasMelFrontend.readLittleEndianFloats(file)
            val normalized = normalizeUnitVector(raw, EMBEDDING_DIM) ?: return null
            synchronized(lock) {
                cachedVoiceprint = normalized
                cachedLastModified = mtime
            }
            normalized
        } catch (e: Throwable) {
            Log.w(TAG, "Failed to read voiceprint file", e)
            null
        }
    }

    fun deleteVoiceprint(context: Context): Boolean {
        synchronized(lock) {
            cachedVoiceprint = null
            cachedLastModified = -1L
        }
        val file = getVoiceprintFile(context)
        return !file.exists() || file.delete()
    }

    /**
     * Runs `speaker.onnx` on a background thread over the captured 16kHz PCM16 audio,
     * validates and normalizes the 192-dim voiceprint, and saves it locally.
     */
    fun enrollFromPcm16Async(
        context: Context,
        pcm16kMono: ByteArray,
        threads: Int = 4,
        onSuccess: (durationSec: Float, elapsedMs: Long) -> Unit,
        onError: (String) -> Unit
    ) {
        val appCtx = context.applicationContext
        if (!HaasModelManager.isSpeakerModelReady(appCtx)) {
            onError("声紋モデル（speaker.onnx）が未ダウンロードです")
            return
        }

        val sampleCount = pcm16kMono.size / 2
        val durationSec = sampleCount.toFloat() / SAMPLE_RATE.toFloat()
        if (durationSec < MIN_ENROLLMENT_SEC) {
            onError("録音が短すぎます（最低1秒以上、推奨5〜10秒ほど話してください）")
            return
        }

        val worker = Thread({
            val t0 = SystemClock.uptimeMillis()
            try {
                val maxSamples = (MAX_ENROLLMENT_SEC * SAMPLE_RATE).toInt()
                val usableSamples = minOf(sampleCount, maxSamples)
                val floats = FloatArray(usableSamples)
                var sumSq = 0.0
                var i = 0
                var b = 0
                while (i < usableSamples) {
                    val lo = pcm16kMono[b].toInt() and 0xFF
                    val hi = pcm16kMono[b + 1].toInt()
                    val v = ((hi shl 8) or lo) * PCM16_INV_SCALE
                    floats[i] = v
                    sumSq += (v * v).toDouble()
                    i++
                    b += 2
                }

                val rms = sqrt(sumSq / usableSamples).toFloat()
                if (rms < 0.0015f) {
                    onError("音声が小さすぎます。マイクに向かって普段の声ではっきり話してください。")
                    return@Thread
                }

                val trimmed = HaasOnnxEngine.trimOuterSilence(floats, SAMPLE_RATE, whisperMode = false)
                val enrollAudio = if (trimmed.size >= (SAMPLE_RATE * 8 / 10)) trimmed else floats

                val embedding = runSpeakerModelBlocking(
                    modelFile = HaasModelManager.getSpeakerModelFile(appCtx),
                    audio = enrollAudio,
                    threads = threads.coerceIn(1, 4)
                )
                val normalized = normalizeUnitVector(embedding, EMBEDDING_DIM)
                    ?: throw IllegalStateException("声紋ベクトルの正規化に失敗しました")

                saveVoiceprint(appCtx, normalized)
                val elapsedMs = SystemClock.uptimeMillis() - t0
                val usedSec = enrollAudio.size.toFloat() / SAMPLE_RATE.toFloat()
                Log.i(TAG, "Enrolled My Voice voiceprint in ${elapsedMs}ms (audio=${durationSec}s, trimmed=${usedSec}s, rms=$rms)")
                onSuccess(durationSec, elapsedMs)
            } catch (e: Throwable) {
                Log.e(TAG, "Voiceprint enrollment failed", e)
                onError("声紋の抽出に失敗しました: ${e.message ?: "推論エラー"}")
            }
        }, "HaasVoiceprintEnroll")
        worker.isDaemon = true
        worker.start()
    }

    /**
     * Runs an already-loaded `speaker.onnx` session on 16kHz float audio and returns a
     * unit-normalized 192-dim speaker embedding (or `null` if extraction fails).
     */
    fun extractEmbeddingWithSession(
        env: OrtEnvironment,
        sess: OrtSession,
        audio: FloatArray
    ): FloatArray? {
        if (audio.isEmpty()) return null
        val audioTensor = OnnxTensor.createTensor(
            env,
            FloatBuffer.wrap(audio),
            longArrayOf(1L, audio.size.toLong())
        )
        audioTensor.use { tensor ->
            sess.run(mapOf("audio" to tensor)).use { result ->
                val outTensor = result[0] as OnnxTensor
                val outBuf = outTensor.floatBuffer
                val out = FloatArray(EMBEDDING_DIM)
                if (outBuf.remaining() < EMBEDDING_DIM) {
                    throw IllegalStateException("Unexpected voiceprint size: ${outBuf.remaining()}")
                }
                outBuf.get(out, 0, EMBEDDING_DIM)
                return normalizeUnitVector(out, EMBEDDING_DIM)
            }
        }
    }

    /**
     * Cosine similarity in `[-1.0, 1.0]` between two unit-normalized speaker voiceprint vectors.
     */
    fun cosineSimilarity(a: FloatArray, b: FloatArray): Float {
        if (a.size != b.size || a.isEmpty()) return 0f
        var dot = 0.0
        for (i in a.indices) {
            dot += a[i].toDouble() * b[i].toDouble()
        }
        return dot.toFloat().coerceIn(-1f, 1f)
    }

    private fun runSpeakerModelBlocking(
        modelFile: File,
        audio: FloatArray,
        threads: Int
    ): FloatArray {
        val env = OrtEnvironment.getEnvironment()
        val opts = OrtSession.SessionOptions().apply {
            setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
            setIntraOpNumThreads(threads)
            setInterOpNumThreads(1)
        }
        val session: OrtSession = try {
            env.createSession(modelFile.absolutePath, opts)
        } finally {
            opts.close()
        }
        session.use { sess ->
            return extractEmbeddingWithSession(env, sess, audio)
                ?: throw IllegalStateException("声紋ベクトルの正規化に失敗しました")
        }
    }

    internal fun saveVoiceprint(context: Context, voiceprint: FloatArray) {
        val dir = HaasModelManager.getModelDir(context)
        if (!dir.exists()) dir.mkdirs()
        val target = getVoiceprintFile(context)
        val tmp = File(dir, "$VOICEPRINT_FILENAME.tmp")
        val buf = ByteBuffer.allocate(voiceprint.size * 4).order(ByteOrder.LITTLE_ENDIAN)
        buf.asFloatBuffer().put(voiceprint)
        tmp.writeBytes(buf.array())
        if (target.exists()) target.delete()
        if (!tmp.renameTo(target)) {
            tmp.copyTo(target, overwrite = true)
            tmp.delete()
        }
        synchronized(lock) {
            cachedVoiceprint = voiceprint.copyOf()
            cachedLastModified = target.lastModified()
        }
    }

    /**
     * Validates finite values and normalizes to exact unit L2 norm (matching Haas-ASR's
     * `check_voiceprint` requirement: `abs(norm - 1.0) <= 1e-3`).
     */
    internal fun normalizeUnitVector(raw: FloatArray, expectedDim: Int = EMBEDDING_DIM): FloatArray? {
        if (raw.size != expectedDim) return null
        var sumSq = 0.0
        for (v in raw) {
            if (!v.isFinite()) return null
            sumSq += v.toDouble() * v.toDouble()
        }
        val norm = sqrt(sumSq)
        if (!norm.isFinite() || norm < 1e-6) return null
        val inv = (1.0 / norm).toFloat()
        return FloatArray(expectedDim) { i -> raw[i] * inv }
    }
}
