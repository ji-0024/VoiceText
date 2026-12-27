package com.example.voicefloat

/**
 * Common speech-recognition engine abstraction shared by online Gemini Live
 * and offline Haas-ja-v1.5 ONNX backends.
 */
interface AsrEngine {
    val engineId: String            // "gemini_live" | "haas_onnx"
    val displayName: String         // キーボード表示用短縮名 ("Gemini" / "Haas")
    val isOffline: Boolean          // true: 通信不要
    val isReady: Boolean            // モデルDL済み・APIキー設定済みなど

    /** キーボード表示時などの事前準備（モデルロード・WSプリウォーム等） */
    fun prepare(onReady: () -> Unit, onError: (String) -> Unit)

    /** 録音セッション開始 */
    fun startSession(
        customTerms: List<String>,
        contextAppPackage: String?, // アプリ別トーン切替用（パスワード欄は呼出前に除外）
        onPartial: (String) -> Unit,
        onFinal: (String) -> Unit,
        onError: (String) -> Unit
    )

    /** 16kHz / 16bit / モノラル PCM チャンク投入（約50〜100msごと） */
    fun pushAudioChunk(pcm16kMono: ByteArray)

    /** 録音終了・確定テキスト取得 */
    fun finishSession()

    /** 中断・破棄 */
    fun cancelSession()

    /** メモリ解放（Haas等ローカルモデル用） */
    fun release()

    companion object {
        const val ENGINE_GEMINI_LIVE = "gemini_live"
        const val ENGINE_HAAS_ONNX = "haas_onnx"
    }
}
