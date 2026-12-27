package com.example.voicefloat

/**
 * Supported speech-recognition engines selectable from the 4-option dropdown.
 * Default is offline Haas-ja-v1.5 (`haas_offline`) so the keyboard works out of the box
 * without an API key.
 */
enum class AsrProvider(
    val id: String,
    val displayName: String,
    val shortLabel: String,
    val isOffline: Boolean
) {
    HAAS_OFFLINE(
        id = "haas_offline",
        displayName = "Haas-ja-v1.5（オフライン）",
        shortLabel = "Haas",
        isOffline = true
    ),
    GEMINI_LIVE(
        id = "gemini_live",
        displayName = "Google Gemini Live",
        shortLabel = "Gemini",
        isOffline = false
    ),
    AMIVOICE(
        id = "amivoice",
        displayName = "AmiVoice API（日本語特化・実機未検証）",
        shortLabel = "AmiVoice",
        isOffline = false
    ),
    DEEPGRAM(
        id = "deepgram",
        displayName = "Deepgram（Nova-3 日本語）",
        shortLabel = "Deepgram",
        isOffline = false
    );

    companion object {
        fun fromId(rawId: String?): AsrProvider {
            val cleaned = rawId?.trim().orEmpty()
            if (cleaned == AsrEngine.ENGINE_HAAS_ONNX) return HAAS_OFFLINE
            return entries.firstOrNull { it.id == cleaned } ?: HAAS_OFFLINE
        }
    }
}

/**
 * Common WebSocket streaming ASR interface shared by online providers
 * (Gemini Live, AmiVoice, Deepgram). Accepts 16kHz / 16-bit / mono / little-endian PCM.
 */
interface StreamingAsrClient {
    /** 接続を開始する。エラー時は onError を呼び、クラッシュさせない */
    fun start(
        onPartial: (String) -> Unit,
        onFinal: (String) -> Unit,
        onError: (String) -> Unit
    )

    /** 16kHz / 16bit / mono / little-endian PCM バイト列を送信 */
    fun sendAudioChunk(pcmBytes: ByteArray)

    /** 発話終了を通知し、確定結果を受け取った後に接続を閉じる */
    fun stopAndFinalize()

    /** 即時キャンセル・リソース解放 */
    fun release()
}
