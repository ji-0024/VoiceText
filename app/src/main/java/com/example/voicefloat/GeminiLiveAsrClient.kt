package com.example.voicefloat

/**
 * `StreamingAsrClient` adapter wrapping the existing `GeminiLiveEngine` without altering
 * its WebSocket pre-warming, Manual VAD, SMART mode, or custom dictionary behavior.
 */
class GeminiLiveAsrClient(
    private val geminiEngine: GeminiLiveEngine,
    private val customTerms: List<String>,
    private val contextAppPackage: String?
) : StreamingAsrClient {

    override fun start(
        onPartial: (String) -> Unit,
        onFinal: (String) -> Unit,
        onError: (String) -> Unit
    ) {
        geminiEngine.startSession(
            customTerms = customTerms,
            contextAppPackage = contextAppPackage,
            onPartial = onPartial,
            onFinal = onFinal,
            onError = onError
        )
    }

    override fun sendAudioChunk(pcmBytes: ByteArray) {
        geminiEngine.pushAudioChunk(pcmBytes)
    }

    override fun stopAndFinalize() {
        geminiEngine.finishSession()
    }

    override fun release() {
        geminiEngine.cancelSession()
    }
}
