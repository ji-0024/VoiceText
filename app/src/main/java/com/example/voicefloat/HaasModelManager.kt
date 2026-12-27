package com.example.voicefloat

import android.content.Context
import android.util.Log
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Downloads, verifies, and manages local Haas-ja-v1.5 INT8 ONNX model files inside
 * app-private storage (`filesDir/models/haas-ja-v1.5-int8`).
 *
 * Supports resumable downloads (`Range: bytes=...`) with per-file automatic retries
 * and atomic `.part` -> target file promotion so large ~655MB weight downloads stay resilient.
 */
object HaasModelManager {

    private const val TAG = "HaasModelManager"
    private const val MODEL_SUBDIR = "models/haas-ja-v1.5-int8"
    private const val BASE_URL =
        "https://huggingface.co/third-intelligence/Haas-ja-v1.5-ONNX/resolve/main/Haas-ja-v1.5-int8/"
    private const val MAX_RETRIES_PER_FILE = 5

    data class ModelFileSpec(
        val name: String,
        val minBytes: Long,
        val approxBytes: Long
    )

    data class DownloadProgress(
        val downloadedBytes: Long,
        val totalBytes: Long,
        val currentFileName: String,
        val fileIndex: Int,
        val fileCount: Int
    ) {
        val percent: Int
            get() = if (totalBytes > 0L) {
                ((downloadedBytes * 100L) / totalBytes).toInt().coerceIn(0, 100)
            } else {
                0
            }
    }

    /**
     * Exact file set needed for pure-ORT streaming inference on Android
     * (omits unused `speaker.onnx`, `decoder.bin`, and offline `encoder.onnx` to save ~45MB).
     */
    val REQUIRED_FILES: List<ModelFileSpec> = listOf(
        ModelFileSpec("config.json", minBytes = 200L, approxBytes = 900L),
        ModelFileSpec("vocab.json", minBytes = 4_096L, approxBytes = 60_000L),
        ModelFileSpec("tokenizer.json", minBytes = 4_096L, approxBytes = 180_000L),
        ModelFileSpec("mel_window.f32", minBytes = 256L, approxBytes = 1_600L),
        ModelFileSpec("mel_filterbank.f32", minBytes = 16_384L, approxBytes = 131_584L),
        ModelFileSpec("encoder_stream_fast.onnx", minBytes = 100_000L, approxBytes = 1_050_000L),
        ModelFileSpec("encoder_stream.onnx", minBytes = 100_000L, approxBytes = 1_100_000L),
        ModelFileSpec("decoder_step.onnx", minBytes = 1_000_000L, approxBytes = 25_200_000L),
        ModelFileSpec("decoder_joint.onnx", minBytes = 100_000L, approxBytes = 5_000_000L),
        ModelFileSpec("encoder_weights.bin", minBytes = 500_000_000L, approxBytes = 655_100_928L)
    )

    /**
     * Optional ReDimNet2 speaker-embedding model (~48.8MB) used for My Voice (Focus Mode).
     */
    val SPEAKER_MODEL_SPEC = ModelFileSpec(
        name = "speaker.onnx",
        minBytes = 30_000_000L,
        approxBytes = 51_206_672L
    )

    private val downloadClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    private val isDownloadingFlag = AtomicBoolean(false)
    private val cancelRequested = AtomicBoolean(false)

    @Volatile
    private var activeCall: Call? = null

    fun getModelDir(context: Context): File = File(context.applicationContext.filesDir, MODEL_SUBDIR)

    fun isModelReady(context: Context): Boolean {
        val dir = getModelDir(context)
        if (!dir.isDirectory) return false
        return REQUIRED_FILES.all { spec ->
            val file = File(dir, spec.name)
            file.isFile && file.length() >= spec.minBytes
        }
    }

    fun getSpeakerModelFile(context: Context): File = File(getModelDir(context), SPEAKER_MODEL_SPEC.name)

    fun isSpeakerModelReady(context: Context): Boolean {
        val file = getSpeakerModelFile(context)
        return file.isFile && file.length() >= SPEAKER_MODEL_SPEC.minBytes
    }

    fun deleteSpeakerModel(context: Context): Boolean {
        val file = getSpeakerModelFile(context)
        val part = File(getModelDir(context), "${SPEAKER_MODEL_SPEC.name}.part")
        if (part.exists()) part.delete()
        return !file.exists() || file.delete()
    }

    /**
     * Downloads the optional `speaker.onnx` (~48.8MB) model for My Voice Focus Mode.
     */
    fun downloadSpeakerModelAsync(
        context: Context,
        onProgress: (DownloadProgress) -> Unit,
        onComplete: () -> Unit,
        onError: (String) -> Unit
    ) {
        if (!isDownloadingFlag.compareAndSet(false, true)) {
            onError("すでにダウンロード中です")
            return
        }
        cancelRequested.set(false)
        val appCtx = context.applicationContext

        val worker = Thread({
            try {
                val dir = getModelDir(appCtx)
                if (!dir.exists() && !dir.mkdirs()) {
                    throw IOException("モデル保存ディレクトリを作成できませんでした: ${dir.absolutePath}")
                }
                val targetFile = File(dir, SPEAKER_MODEL_SPEC.name)
                if (!targetFile.isFile || targetFile.length() < SPEAKER_MODEL_SPEC.minBytes) {
                    val partFile = File(dir, "${SPEAKER_MODEL_SPEC.name}.part")
                    downloadSingleFileWithRetry(
                        spec = SPEAKER_MODEL_SPEC,
                        partFile = partFile,
                        targetFile = targetFile,
                        onBytes = { downloaded, total ->
                            val effectiveTotal = if (total > 0L) total else SPEAKER_MODEL_SPEC.approxBytes
                            onProgress(
                                DownloadProgress(
                                    downloadedBytes = downloaded.coerceAtMost(effectiveTotal),
                                    totalBytes = effectiveTotal,
                                    currentFileName = SPEAKER_MODEL_SPEC.name,
                                    fileIndex = 1,
                                    fileCount = 1
                                )
                            )
                        }
                    )
                }
                if (cancelRequested.get()) {
                    onError("ダウンロードをキャンセルしました")
                } else if (isSpeakerModelReady(appCtx)) {
                    onComplete()
                } else {
                    onError("声紋モデルの検証に失敗しました。再度お試しください。")
                }
            } catch (e: Throwable) {
                val msg = if (cancelRequested.get()) {
                    "ダウンロードをキャンセルしました"
                } else {
                    "声紋モデルダウンロード失敗: ${e.message ?: "ネットワークエラー"}"
                }
                Log.w(TAG, msg, e)
                onError(msg)
            } finally {
                activeCall = null
                isDownloadingFlag.set(false)
            }
        }, "HaasSpeakerDownloader")
        worker.isDaemon = true
        worker.start()
    }

    fun isDownloading(): Boolean = isDownloadingFlag.get()

    fun getInstalledSizeBytes(context: Context): Long {
        val dir = getModelDir(context)
        if (!dir.isDirectory) return 0L
        return dir.listFiles()?.sumOf { if (it.isFile) it.length() else 0L } ?: 0L
    }

    fun deleteModel(context: Context): Boolean {
        cancelDownload()
        val dir = getModelDir(context)
        if (!dir.exists()) return true
        return dir.deleteRecursively()
    }

    fun cancelDownload() {
        cancelRequested.set(true)
        try {
            activeCall?.cancel()
        } catch (_: Throwable) {
            // Ignore cancel errors
        }
        activeCall = null
    }

    /**
     * Downloads all required Haas-ja-v1.5-int8 files on a background thread.
     */
    fun downloadModelAsync(
        context: Context,
        onProgress: (DownloadProgress) -> Unit,
        onComplete: () -> Unit,
        onError: (String) -> Unit
    ) {
        if (!isDownloadingFlag.compareAndSet(false, true)) {
            onError("すでにダウンロード中です")
            return
        }
        cancelRequested.set(false)
        val appCtx = context.applicationContext

        val worker = Thread({
            try {
                downloadAllBlocking(appCtx, onProgress)
                if (cancelRequested.get()) {
                    onError("ダウンロードをキャンセルしました")
                } else if (isModelReady(appCtx)) {
                    onComplete()
                } else {
                    onError("モデルファイルの検証に失敗しました。再度ダウンロードしてください。")
                }
            } catch (e: Throwable) {
                val msg = if (cancelRequested.get()) {
                    "ダウンロードをキャンセルしました"
                } else {
                    "ダウンロード失敗: ${e.message ?: "ネットワークエラー"}"
                }
                Log.w(TAG, msg, e)
                onError(msg)
            } finally {
                activeCall = null
                isDownloadingFlag.set(false)
            }
        }, "HaasModelDownloader")
        worker.isDaemon = true
        worker.start()
    }

    private fun downloadAllBlocking(
        context: Context,
        onProgress: (DownloadProgress) -> Unit
    ) {
        val dir = getModelDir(context)
        if (!dir.exists() && !dir.mkdirs()) {
            throw IOException("モデル保存ディレクトリを作成できませんでした: ${dir.absolutePath}")
        }

        val estimatedSizes = LongArray(REQUIRED_FILES.size) { idx ->
            val spec = REQUIRED_FILES[idx]
            val existing = File(dir, spec.name)
            if (existing.isFile && existing.length() >= spec.minBytes) {
                existing.length()
            } else {
                spec.approxBytes
            }
        }
        var completedBytesBeforeCurrent = 0L

        for ((index, spec) in REQUIRED_FILES.withIndex()) {
            if (cancelRequested.get()) return

            val targetFile = File(dir, spec.name)
            if (targetFile.isFile && targetFile.length() >= spec.minBytes) {
                completedBytesBeforeCurrent += targetFile.length()
                val totalNow = estimatedSizes.sum()
                onProgress(
                    DownloadProgress(
                        downloadedBytes = completedBytesBeforeCurrent,
                        totalBytes = totalNow,
                        currentFileName = spec.name,
                        fileIndex = index + 1,
                        fileCount = REQUIRED_FILES.size
                    )
                )
                continue
            }

            val partFile = File(dir, "${spec.name}.part")
            downloadSingleFileWithRetry(
                spec = spec,
                partFile = partFile,
                targetFile = targetFile,
                onBytes = { fileDownloaded, fileTotal ->
                    if (fileTotal > 0L) {
                        estimatedSizes[index] = fileTotal
                    }
                    val totalNow = estimatedSizes.sum()
                    onProgress(
                        DownloadProgress(
                            downloadedBytes = (completedBytesBeforeCurrent + fileDownloaded).coerceAtMost(totalNow),
                            totalBytes = totalNow,
                            currentFileName = spec.name,
                            fileIndex = index + 1,
                            fileCount = REQUIRED_FILES.size
                        )
                    )
                }
            )
            completedBytesBeforeCurrent += targetFile.length()
        }
    }

    private fun downloadSingleFileWithRetry(
        spec: ModelFileSpec,
        partFile: File,
        targetFile: File,
        onBytes: (downloaded: Long, totalForFile: Long) -> Unit
    ) {
        var lastError: Throwable? = null
        val url = BASE_URL + spec.name

        for (attempt in 1..MAX_RETRIES_PER_FILE) {
            if (cancelRequested.get()) return
            try {
                val existingLen = if (partFile.isFile) partFile.length() else 0L
                val reqBuilder = Request.Builder().url(url)
                if (existingLen > 0L) {
                    reqBuilder.header("Range", "bytes=$existingLen-")
                }
                val call = downloadClient.newCall(reqBuilder.build())
                activeCall = call

                call.execute().use { response ->
                    val code = response.code
                    if (code == 416 && existingLen >= spec.minBytes) {
                        // Already downloaded fully into .part
                        promotePartFile(partFile, targetFile, spec.minBytes)
                        onBytes(targetFile.length(), targetFile.length())
                        return
                    }
                    if (!response.isSuccessful && code != 206) {
                        throw IOException("HTTP $code (${spec.name})")
                    }

                    val body = response.body ?: throw IOException("空のレスポンス (${spec.name})")
                    val appendMode = (code == 206 && existingLen > 0L)
                    val startOffset = if (appendMode) existingLen else 0L
                    val contentLength = body.contentLength()
                    val expectedTotal = if (contentLength > 0L) startOffset + contentLength else -1L

                    var written = startOffset
                    var lastReportMs = 0L
                    val buf = ByteArray(64 * 1024)

                    FileOutputStream(partFile, appendMode).use { fos ->
                        body.byteStream().use { input ->
                            while (true) {
                                if (cancelRequested.get()) {
                                    throw IOException("キャンセルされました")
                                }
                                val read = input.read(buf)
                                if (read < 0) break
                                fos.write(buf, 0, read)
                                written += read
                                val now = System.currentTimeMillis()
                                if (now - lastReportMs >= 120L) {
                                    lastReportMs = now
                                    onBytes(written, expectedTotal)
                                }
                            }
                            fos.flush()
                        }
                    }

                    if (expectedTotal > 0L && partFile.length() < expectedTotal) {
                        throw IOException("転送が途中で終了しました (${partFile.length()}/$expectedTotal)")
                    }
                    promotePartFile(partFile, targetFile, spec.minBytes)
                    onBytes(targetFile.length(), targetFile.length())
                    return
                }
            } catch (e: Throwable) {
                lastError = e
                if (cancelRequested.get()) return
                Log.w(TAG, "Download attempt $attempt/$MAX_RETRIES_PER_FILE failed for ${spec.name}: ${e.message}")
                if (attempt < MAX_RETRIES_PER_FILE) {
                    try {
                        Thread.sleep(attempt * 1_200L)
                    } catch (_: InterruptedException) {
                        return
                    }
                }
            }
        }
        throw lastError ?: IOException("${spec.name} のダウンロードに失敗しました")
    }

    private fun promotePartFile(partFile: File, targetFile: File, minBytes: Long) {
        if (!partFile.isFile || partFile.length() < minBytes) {
            throw IOException("ダウンロードファイルサイズが不足しています (${partFile.name}: ${partFile.length()} bytes)")
        }
        if (targetFile.exists()) {
            targetFile.delete()
        }
        if (!partFile.renameTo(targetFile)) {
            partFile.copyTo(targetFile, overwrite = true)
            partFile.delete()
        }
    }
}
