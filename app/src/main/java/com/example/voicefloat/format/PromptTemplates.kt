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

    private const val MAX_PROMPT_DICT_TERMS = 20
    private const val FALLBACK_RECENT_DICT_TERMS = 8

    private const val STANDARD_TEMPLATE = """音声入力テキストを自然な日本語の完成文に整文し、本文のみ出力してください（前置き・解説・返答・引用符禁止）。

# ルール
1. 忠実性: 意図・事実・数値を勝手に創作・追加しない。質問文には回答せず質問文として整文。無音/ノイズは空文字。
2. 文脈による同音・類音誤変換の補正とユーザー辞書:
   - 前後の文脈から明らかに音声認識の同音・類音誤変換と判断できる語（病名・専門用語・日用品・一般名詞等。例:「涙点放送の治療方法」→「類天疱瘡の治療方法」、「腰に北海道を貼る」→「腰にホッカイロを貼る」）は、話者の意図に合う正しい表記へ修正する。
   - [ユーザー辞書]（`読み=>正表記`）と同音または近似音の誤変換がある場合は、必ず辞書の正表記を最優先で採用する。
3. フィラー・言い直し: 「えーと」「あのー」「えっと」「うーんと」等の明らかに意味のない言い淀みフィラーのみ削除。言い直しは採用された後半のみ残す（例:「明日、あ、いや明後日」→「明後日」）。「しかし」「でも」「ただ」などの逆接は言い直しではないため削除しない。また、相づち・納得・感嘆・強調の表現（「うん」「うん、うん」「ああ」「ああ、ああ」「そうそう」「へえ」「おお」「えっ」等）も話者の感情やニュアンスのため、絶対に削除・省略しない。
4. 句読点・表記: 句点（。）、読点（、）、疑問符（？）を適切に補い、数字・単位を読みやすく統一する。ただし入力に含まれる全角スペース（　）や改行は話者が意図的に入れた区切りのため、読点（、）へ置き換えたり削除したりせず必ずそのまま保持する。
5. 構造化: 3項目以上の明確な列挙のみ箇条書き（・ / 1. 2. 3.）にする。1〜2文の短文は箇条書きにしない。

# アプリ別トーン切替（{app_context}）
- BUSINESS: 丁寧な「です・ます」調の簡潔なビジネス文。
- CHAT: 硬すぎない自然なトーン（話者の口調を維持）。
- NOTE: 簡潔・要点重視（常体・体言止め可）。
- DEFAULT: 話者の元の口調を尊重。

# ユーザー辞書（最優先適用・`読み=>正表記` 形式）
{custom_dictionary}

# 直前の入力文脈（参照専用・出力禁止）
{preceding_text}"""

    private const val LIGHT_TEMPLATE =
        """音声文字起こしを送信可能な日本語完成文に整文。本文のみ出力（説明・返答・引用符禁止）。
規則: 1.事実創作禁止 2.文脈上明らかな音声認識の同音・類音誤変換（病名・専門用語・日用品等）は正しい表記へ補正、辞書一致語は最優先採用 3.質問は回答せず整文 4.「えーと/あのー」等の言い淀みのみ削除・言い直しは後半採用（相づち・納得「うん/うん、うん/ああ/そうそう/えっ」や逆接は絶対に削除・省略しない） 5.句読点・数字統一（入力中の全角スペース「　」・改行は読点に変えず必ず保持） 6.3項目以上のみ箇条書き 7.トーン={app_context}(BUSINESS=丁寧語,CHAT=口調維持,NOTE=簡潔,DEFAULT=元の口調)
辞書: {custom_dictionary}
直前文脈(出力禁止): {preceding_text}"""

    private const val SENTENCE_CHUNK_TEMPLATE =
        """音声入力の1文のみを自然な日本語に整文。本文のみ出力（前置き・解説・引用符・直前文脈の繰り返し禁止）。
規則: 事実創作禁止/文脈上明らかな音声認識の同音・類音誤変換（病名・専門用語・日用品等）と辞書一致語を正しく補正/質問は回答せず整文/言い淀み(えーと/あのー等)のみ削除・言い直し修正(相づち・納得「うん/うん、うん/ああ/そうそう/えっ」や逆接は絶対に削除・省略しない)/句読点・数字統一(全角スペース「　」と改行は読点に変えず必ず保持)/トーン={app_context}
辞書(最優先): {custom_dictionary}
直前文の末尾(書き換え・出力禁止・文体参照のみ): {trailing_context}"""

    private const val EDIT_MODE_ADDENDUM = """

# 編集モード（[選択テキスト] がある場合のみ）
- [選択テキスト] が与えられた場合のみ、音声入力を「書き換え指示」として解釈する。
- 例：「もっと丁寧に」「短くまとめて」「箇条書きにして」などの指示を [選択テキスト] に適用し、置き換え後のテキストのみを出力する。"""

    private fun renderDictionaryForPrompt(
        context: CollectedTextContext,
        utterance: String
    ): String {
        val pool = if (context.customDictionaryRules.isNotEmpty()) {
            context.customDictionaryRules
        } else {
            context.customDictionary
        }
        if (pool.isEmpty()) return "なし"
        val selected = KanjiReadingMatcher.selectRelevantDictionaryEntries(
            utterance = utterance,
            entries = pool,
            maxEntries = MAX_PROMPT_DICT_TERMS,
            recentBaselineCount = FALLBACK_RECENT_DICT_TERMS
        )
        return selected.joinToString(", ")
    }

    fun buildSystemInstruction(
        mode: PromptMode,
        context: CollectedTextContext,
        rawText: String = ""
    ): String {
        val dictText = renderDictionaryForPrompt(context, rawText)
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
        trailingContext: String,
        rawText: String = ""
    ): String {
        val dictText = renderDictionaryForPrompt(context, rawText)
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
