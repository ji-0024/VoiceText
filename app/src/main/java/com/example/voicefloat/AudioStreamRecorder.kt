package com.example.voicefloat

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.NoiseSuppressor
import android.os.Process
import android.util.Log
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Captures 16kHz / 16-bit / mono PCM audio directly in memory without any file I/O.
 * Uses 50ms chunks (1600 bytes) for low-latency real-time streaming and non-blocking hardware release.
 * Supports an optional Whisper Capture Mode (high-pass breath-pop filter + speech-aware soft AGC +
 * hardware NoiseSuppressor when available) for quiet / hushed speech.
 */
class AudioStreamRecorder {

    private val isRecording = AtomicBoolean(false)
    private val recordLock = Any()

    @Volatile
    private var audioRecord: AudioRecord? = null

    @Volatile
    private var recordThread: Thread? = null

    @Volatile
    private var pendingReleaseLatch: CountDownLatch? = null

    @SuppressLint("MissingPermission")
    fun start(
        whisperMode: Boolean = false,
        whisperBoostLevel: Int = WhisperAudioProcessor.BOOST_STRONG,
        onAudioChunk: (ByteArray) -> Unit,
        onError: (String) -> Unit
    ): Boolean {
        if (!isRecording.compareAndSet(false, true)) {
            return true
        }

        // Wait briefly (0ms normally, <=300ms right after back-to-back stop) for any previous
        // AudioRecord release to finish so Android 14/15 AudioFlinger never mutes or rejects mic reopen.
        pendingReleaseLatch?.let { latch ->
            try {
                latch.await(300L, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }

        val minBufferSize = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            CHANNEL_CONFIG,
            AUDIO_FORMAT
        )
        if (minBufferSize == AudioRecord.ERROR || minBufferSize == AudioRecord.ERROR_BAD_VALUE) {
            isRecording.set(false)
            onError("音声録音の初期化に失敗しました（サポート外のオーディオ設定）")
            return false
        }

        val bufferSize = maxOf(minBufferSize * 2, CHUNK_SIZE_BYTES * 6)
        val recorder = try {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                SAMPLE_RATE,
                CHANNEL_CONFIG,
                AUDIO_FORMAT,
                bufferSize
            )
        } catch (se: SecurityException) {
            isRecording.set(false)
            onError("マイク権限が許可されていません")
            return false
        } catch (t: Throwable) {
            isRecording.set(false)
            onError("AudioRecord の作成に失敗しました: ${t.message}")
            return false
        }

        if (recorder.state != AudioRecord.STATE_INITIALIZED) {
            try {
                recorder.release()
            } catch (_: Throwable) {
            }
            isRecording.set(false)
            onError("マイクの初期化に失敗しました（他アプリが使用中の可能性があります）")
            return false
        }

        val noiseSuppressor: NoiseSuppressor? = if (whisperMode && NoiseSuppressor.isAvailable()) {
            runCatching {
                NoiseSuppressor.create(recorder.audioSessionId)?.apply {
                    enabled = true
                }
            }.getOrNull()
        } else {
            null
        }
        val whisperProcessor = if (whisperMode) {
            WhisperAudioProcessor(boostLevel = whisperBoostLevel, sampleRate = SAMPLE_RATE)
        } else {
            null
        }

        synchronized(recordLock) {
            audioRecord = recorder
        }

        // Arm the release latch BEFORE starting the recording thread so that even if stop()
        // returns before recordThread reaches finally, an immediate next start() still awaits
        // actual AudioRecord.release() completion (closing the Android 14/15 AudioFlinger race).
        val releaseLatch = CountDownLatch(1)
        pendingReleaseLatch = releaseLatch

        val thread = Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            try {
                recorder.startRecording()
                if (recorder.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                    isRecording.set(false)
                    onError("録音を開始できませんでした")
                    return@Thread
                }

                val chunkBuffer = ByteArray(CHUNK_SIZE_BYTES)
                var offset = 0
                var consecutiveAllZeroChunks = 0
                var loggedAllZeroWarning = false

                while (isRecording.get()) {
                    val read = recorder.read(
                        chunkBuffer,
                        offset,
                        CHUNK_SIZE_BYTES - offset
                    )
                    when {
                        read > 0 -> {
                            offset += read
                            if (offset >= CHUNK_SIZE_BYTES) {
                                val outChunk = chunkBuffer.copyOf(offset)
                                var anyNonZero = false
                                for (idx in outChunk.indices) {
                                    if (outChunk[idx].toInt() != 0) {
                                        anyNonZero = true
                                        break
                                    }
                                }
                                if (!anyNonZero) {
                                    consecutiveAllZeroChunks++
                                    if (consecutiveAllZeroChunks == 80 && !loggedAllZeroWarning) {
                                        loggedAllZeroWarning = true
                                        Log.w(LiveTranscribeClient.PERF_TAG, "AudioStreamRecorder: >=2.0s of pure digital zero PCM (mic muted by OS/focus?)")
                                    }
                                } else {
                                    consecutiveAllZeroChunks = 0
                                }
                                whisperProcessor?.processPcm16InPlace(outChunk)
                                onAudioChunk(outChunk)
                                offset = 0
                            }
                        }

                        read == 0 -> {
                            // No samples available yet; continue loop while recording.
                        }

                        else -> {
                            if (isRecording.get()) {
                                onError("音声の読み取り中にエラーが発生しました (code=$read)")
                            }
                            break
                        }
                    }
                }

                // Flush any trailing samples captured right before stop().
                if (offset > 0) {
                    val outChunk = chunkBuffer.copyOf(offset)
                    whisperProcessor?.processPcm16InPlace(outChunk)
                    onAudioChunk(outChunk)
                }
            } catch (t: Throwable) {
                if (isRecording.get()) {
                    onError("録音スレッドでエラーが発生しました: ${t.message}")
                }
            } finally {
                isRecording.set(false)
                synchronized(recordLock) {
                    if (audioRecord === recorder) {
                        audioRecord = null
                    }
                }
                // Release audio hardware asynchronously so finish/audioStreamEnd isn't delayed,
                // while signaling `releaseLatch` so any rapid next `start()` awaits clean release.
                try {
                    Thread({
                        try {
                            try {
                                noiseSuppressor?.release()
                            } catch (_: Throwable) {
                            }
                            try {
                                if (recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                                    recorder.stop()
                                }
                            } catch (_: Throwable) {
                            }
                            try {
                                recorder.release()
                            } catch (_: Throwable) {
                            }
                        } finally {
                            releaseLatch.countDown()
                            if (pendingReleaseLatch === releaseLatch) {
                                pendingReleaseLatch = null
                            }
                        }
                    }, "VoiceFloat-AudioRelease").apply { isDaemon = true }.start()
                } catch (_: Throwable) {
                    releaseLatch.countDown()
                    if (pendingReleaseLatch === releaseLatch) {
                        pendingReleaseLatch = null
                    }
                }
            }
        }, "VoiceFloat-AudioRecord")

        recordThread = thread
        try {
            thread.start()
        } catch (t: Throwable) {
            isRecording.set(false)
            synchronized(recordLock) {
                if (audioRecord === recorder) {
                    audioRecord = null
                }
            }
            try {
                noiseSuppressor?.release()
            } catch (_: Throwable) {
            }
            try {
                recorder.release()
            } catch (_: Throwable) {
            }
            releaseLatch.countDown()
            if (pendingReleaseLatch === releaseLatch) {
                pendingReleaseLatch = null
            }
            onError("録音スレッドの開始に失敗しました: ${t.message}")
            return false
        }
        return true
    }

    fun stop() {
        isRecording.set(false)
        val recorderToStop = synchronized(recordLock) { audioRecord }
        if (recorderToStop != null) {
            // Stop hardware asynchronously so AudioFlinger Binder IPC (~70-100ms) never blocks
            // Haas/ASR finalization while still unblocking any in-progress recorder.read().
            Thread({
                try {
                    if (recorderToStop.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                        recorderToStop.stop()
                    }
                } catch (_: Throwable) {
                }
            }, "VoiceFloat-AudioStop").apply { isDaemon = true }.start()
        }
        val thread = recordThread
        recordThread = null
        if (thread != null && thread !== Thread.currentThread()) {
            try {
                // Wait briefly (<=25ms) for the final 25ms PCM tail chunk to flush.
                thread.join(25L)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
    }

    fun isActive(): Boolean = isRecording.get()

    companion object {
        const val SAMPLE_RATE = 16000
        const val CHANNEL_CONFIG = AudioFormat.CHANNEL_IN_MONO
        const val AUDIO_FORMAT = AudioFormat.ENCODING_PCM_16BIT

        // 16000 samples/sec * 2 bytes/sample * 0.025 sec = 800 bytes (~25ms) for ultra-low stop latency.
        const val CHUNK_SIZE_BYTES = 800
    }
}
