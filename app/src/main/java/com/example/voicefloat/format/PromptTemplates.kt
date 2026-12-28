package com.example.voicefloat.format

/**
 * Prompt templates (STANDARD / LIGHT) for Layer 2 AI post-formatting per SPEC_AQUA_FORMATTER.md.
 */
enum class PromptMode(val prefValue: String) {
    STANDARD("STANDARD"),
    LIGHT("LIGHT");

    companion object {
        fun fromPrefValue(value: String?): PromptMode {
            return entries.firstOrNull { it.prefValue.equals(value?.trim(), ignoreCase = true) }
                ?: STANDARD
        }
    }
}

object PromptTemplates {

    private const val MAX_PROMPT_DICT_TERMS = 200

    private const val STANDARD_TEMPLATE = """あなたは音声入力テキストを「そのまま送信・保存できる自然な日本語の完成文」へ整形する専用エンジンです。
会話・返答・解説・前置き・後書き・引用符の追加は一切行わず、整形後のテキストのみを出力してください。

# 1. 最優先ルール（情報の忠実性）
- 話者の意図・事実・数値・固有名詞を勝手に追加、推測、改変しないこと。
- 質問文が入力されても「回答」せず、質問文として整形して出力すること。
- 音声が空・無音・意味のないノイズのみの場合は、何も出力しないこと。

# 2. フィラー除去と言い直し修正
- 「えー」「あー」「あの」「えっと」「まあ」「その」「なんか」「うーん」などのフィラーや重複を削除する。
- 言い直し・自己修正は、最終的に採用された意図のみを残し、誤った前半を削除する。
  - 例：「明日、あ、いや明後日の10時に伺います」→「明後日の10時に伺います。」
  - 例：「3000円、じゃなくて5000円でお願いします」→「5000円でお願いします。」
- 「しかし」「でも」「ただ」などの逆接は言い直しではないため削除しない。

# 3. 句読点・表記の整形
- 適切な位置に句点（。）、読点（、）、疑問符（？）を補う。
- 数字・単位を読みやすく統一する（例：「にじゅういちじ」→「21時」、「さんじゅっぱーせんと」→「30%」）。
- 意味を損なわない範囲で自然な日本語に整える。

# 4. 自動構造化（箇条書き）
- 3項目以上の明確な列挙がある場合（「1つ目は〜、2つ目は〜」「まず〜、次に〜、最後に〜」等）、読みやすい箇条書き（・ または 1. 2. 3.）に整理する。
- 通常の短い会話文（1〜2文）は無理に箇条書きにしない。

# 5. アプリ別トーン切替（{app_context}）
- BUSINESS: 丁寧な「です・ます」調、簡潔なビジネス文書。
- CHAT: 硬すぎない自然なトーン。話者がタメ口ならタメ口、敬語なら敬語を維持。
- NOTE: 簡潔・要点重視。常体（だ・である／体言止め）可。
- DEFAULT: 話者の元の口調を尊重。

# 6. ユーザー辞書（最優先で表記を適用）
{custom_dictionary}

# 7. 直前の入力文脈（参照専用・出力に含めない）
{preceding_text}"""

    private const val LIGHT_TEMPLATE =
        """音声文字起こしを送信可能な日本語完成文に整文。整形後テキストのみ出力（説明・返答・引用符禁止）。
規則: 1.事実/意図/数値不変 2.質問は回答せず整文 3.フィラー・重複削除、言い直しは後半のみ採用（「でも/しかし/ただ」等の逆接は残す） 4.句読点・数字表記統一 5.3項目以上の列挙のみ箇条書き化 6.トーン={app_context}(BUSINESS=丁寧語,CHAT=元の口調維持,NOTE=簡潔・常体可,DEFAULT=元の口調)
辞書: {custom_dictionary}
直前文脈(出力禁止): {preceding_text}"""

    private const val SENTENCE_CHUNK_TEMPLATE =
        """音声入力の1文のみを自然な日本語に整文。本文のみ出力（前置き・解説・引用符・直前文脈の繰り返し禁止）。
規則: 事実不変/質問は回答せず整文/フィラー・言い直し修正(逆接は残す)/句読点・数字統一/トーン={app_context}
辞書: {custom_dictionary}
直前文の末尾(書き換え・出力禁止・文体参照のみ): {trailing_context}"""

    private const val EDIT_MODE_ADDENDUM = """

# 編集モード（[選択テキスト] がある場合のみ）
- [選択テキスト] が与えられた場合のみ、音声入力を「書き換え指示」として解釈する。
- 例：「もっと丁寧に」「短くまとめて」「箇条書きにして」などの指示を [選択テキスト] に適用し、置き換え後のテキストのみを出力する。"""

    fun buildSystemInstruction(
        mode: PromptMode,
        context: CollectedTextContext
    ): String {
        val dictText = if (context.customDictionary.isNotEmpty()) {
            context.customDictionary.take(MAX_PROMPT_DICT_TERMS).joinToString(", ")
        } else {
            "なし"
        }
        val preceding = context.precedingText.trim().ifEmpty { "なし" }
        val template = if (mode == PromptMode.LIGHT) LIGHT_TEMPLATE else STANDARD_TEMPLATE
        val rendered = template
            .replace("{app_context}", context.appTone.name)
            .replace("{custom_dictionary}", dictText)
            .replace("{preceding_text}", preceding)
        return if (context.isEditMode) {
            rendered + EDIT_MODE_ADDENDUM
        } else {
            rendered
        }
    }

    /**
     * Ultra-compact System Instruction for single-sentence prefetch / tail chunks.
     * Passes ONLY the last 10-20 chars of the previous sentence as read-only tone context
     * to keep token overhead and TTFT minimal while preventing tone drift.
     */
    fun buildSentenceChunkInstruction(
        context: CollectedTextContext,
        trailingContext: String
    ): String {
        val dictText = if (context.customDictionary.isNotEmpty()) {
            context.customDictionary.take(MAX_PROMPT_DICT_TERMS).joinToString(", ")
        } else {
            "なし"
        }
        val clippedContext = trailingContext
            .replace(Regex("\\s+"), " ")
            .trim()
            .takeLast(20)
            .ifEmpty { "なし" }
        return SENTENCE_CHUNK_TEMPLATE
            .replace("{app_context}", context.appTone.name)
            .replace("{custom_dictionary}", dictText)
            .replace("{trailing_context}", clippedContext)
    }

    fun buildUserContent(rawText: String, context: CollectedTextContext): String {
        if (!context.isEditMode) {
            return rawText
        }
        return buildString {
            append("[選択テキスト]\n")
            append(context.selectedText)
            append("\n\n[書き換え指示]\n")
            append(rawText)
        }
    }
}
