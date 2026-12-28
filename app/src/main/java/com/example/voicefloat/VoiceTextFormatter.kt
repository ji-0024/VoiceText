package com.example.voicefloat

import com.example.voicefloat.format.LocalTextFormatter

enum class LineBreakMode(val prefValue: String) {
    NONE("NONE"),
    SINGLE("SINGLE"),
    BLANK_LINE("BLANK_LINE");

    companion object {
        fun fromPrefValue(value: String?): LineBreakMode {
            return entries.firstOrNull { it.prefValue.equals(value?.trim(), ignoreCase = true) }
                ?: BLANK_LINE
        }
    }
}

/**
 * Lightweight, zero-latency (0ms) deterministic formatter for Japanese voice editing commands
 * (paired & closing-less brackets like カッコ笑い -> （笑い）, explicit ？/！ commands,
 * natural Japanese question-mark inference, space/line-break commands), whitespace normalization,
 * and readability line breaks after Japanese sentence endings (。/？/！).
 */
object VoiceTextFormatter {

    private val FULL_PARENS_REGEX = Regex(
        "(?:まる|丸)?(?:かっこ|カッコ|括弧)\\s*([^()（）「」【】\\n]{1,60}?)\\s*(?:まる|丸)?(?:かっこ|カッコ|括弧)(?:とじ|閉じ|おわり|終わり)"
    )

    private val CORNER_BRACKETS_REGEX = Regex(
        "(?:かぎ|カギ|鍵)(?:かっこ|カッコ|括弧)\\s*([^()（）「」【】\\n]{1,60}?)\\s*(?:かぎ|カギ|鍵)?(?:かっこ|カッコ|括弧)(?:とじ|閉じ|おわり|終わり)"
    )

    private val LENTICULAR_BRACKETS_REGEX = Regex(
        "(?:すみつき|隅付き)(?:かっこ|カッコ|括弧)\\s*([^()（）「」【】\\n]{1,60}?)\\s*(?:すみつき|隅付き)?(?:かっこ|カッコ|括弧)(?:とじ|閉じ|おわり|終わり)"
    )

    // Common Japanese parenthetical reactions/tags spoken WITHOUT saying "かっこ閉じ" (e.g. カッコ笑い -> （笑い）)
    private val COMMON_SHORTHAND_PARENS_REGEX = Regex(
        "(?<![かぎカギ鍵すみつき隅付き])(?:まる|丸)?(?:かっこ|カッコ|括弧)[ \\t　]*(笑い|わらい|笑|泣き|なき|泣|汗|あせ|爆|怒|仮|かり|注|ちゅう|略|りゃく|済|完|予定|確認中|調整中|重要|参考|補足|未定|要確認)"
    )

    // General closing-less カッコ〇〇 right before punctuation, whitespace, or end-of-text,
    // strictly guarding normal words like かっこいい / かっこよく / かっこつけ / かっこ悪い.
    private val TRAILING_SHORTHAND_PARENS_REGEX = Regex(
        "(?<![かぎカギ鍵すみつき隅付き])(?:まる|丸)?(?:かっこ|カッコ|括弧)[ \\t　]*(?!(?:いい|よく|よ|つけ|悪|わる|イイ|ヨ|ツケ|閉じ|とじ|おわり|終わり))([^()（）「」【】、。？！!?\\s]{1,15})(?=$|[、。？！!?\\s])"
    )

    private val QUESTION_CMD_REGEX = Regex(
        "[。、\\s]*(?:はてなマーク|ハテナマーク|はてな|ハテナ|クエスチョンマーク|クエスチョン)(?![ぁ-んァ-ヶ一-龥A-Za-z0-9])"
    )

    private val EXCLAMATION_CMD_REGEX = Regex(
        "[。、\\s]*(?:びっくりマーク|ビックリマーク|エクスクラメーションマーク|エクスクラメーション)"
    )

    // 0ms deterministic Japanese question-mark inference for unambiguous question endings
    private val QUESTION_ENDING_REGEX = Regex(
        "(" +
            "ですか|でしょうか|ますか|ましたか|でしたか|ませんか|ましょうか|だろうか|かしら|" +
            "(?<!な)んか|" +
            "(?:大丈夫|だいじょうぶ|いい|よい|良い|ある|いる|くる|来る|いく|行く|できる|出来る|なる|する|てる|でる|の|ん|そう|どう|いつ|どこ|だれ|誰|なに|何)かな|" +
            "(?:ある|いる|くる|来る|いく|行く|できる|出来る|する|してる|した|ない|いい|よい|良い|どう|いつ|どこ|だれ|誰|なに|何)のか|" +
            "(?:だ|た|だっ|でし)っけ" +
            ")(?:。|(?=$|\\n|[」』]))"
    )

    private val DUPLICATE_END_PUNCT_REGEX = Regex("([？！])。")

    private val DOUBLE_NEWLINE_CMD_REGEX = Regex(
        "(?:[ \\t]+|(?<=^|[、。！？\\n]))(?:二回改行|2回改行|２回改行|空行)(?:[ \\t、]+|(?=$|[。！？\\n]))"
    )

    private val SINGLE_NEWLINE_CMD_REGEX = Regex(
        "(?:[ \\t]+|(?<=^|[、。！？\\n]))改行(?:[ \\t、]+|(?=$|[。！？\\n]))"
    )

    private val HALF_SPACE_CMD_REGEX = Regex(
        "\\s*半角スペース\\s*(?![をはがのでに])"
    )

    private val FULL_SPACE_CMD_REGEX = Regex(
        "\\s*全角スペース\\s*(?![をはがのでに])"
    )

    private val TRAILING_LINE_SPACES_REGEX = Regex("[ \\t]+\\n")
    private val EXCESS_NEWLINES_REGEX = Regex("\\n{3,}")

    private val SHORTHAND_WORD_CANONICAL = mapOf(
        "わらい" to "笑い",
        "なき" to "泣き",
        "あせ" to "汗",
        "かり" to "仮",
        "ちゅう" to "注",
        "りゃく" to "略"
    )

    fun formatReadability(rawText: String, mode: LineBreakMode): String {
        return LocalTextFormatter.formatReadability(rawText, mode)
    }

    /**
     * Applies 0ms local voice commands (paired & shorthand brackets, explicit ？/！,
     * automatic Japanese question-mark inference, space/newline commands).
     */
    fun applyBasicCommands(text: String): String {
        if (text.isBlank()) return ""
        var result = text
        result = CORNER_BRACKETS_REGEX.replace(result) { "「${it.groupValues[1].trim()}」" }
        result = LENTICULAR_BRACKETS_REGEX.replace(result) { "【${it.groupValues[1].trim()}】" }
        result = FULL_PARENS_REGEX.replace(result) { "（${it.groupValues[1].trim()}）" }
        result = COMMON_SHORTHAND_PARENS_REGEX.replace(result) { match ->
            val rawWord = match.groupValues[1]
            val canonical = SHORTHAND_WORD_CANONICAL[rawWord] ?: rawWord
            "（$canonical）"
        }
        result = TRAILING_SHORTHAND_PARENS_REGEX.replace(result) { match ->
            "（${match.groupValues[1].trim()}）"
        }
        result = QUESTION_CMD_REGEX.replace(result, "？")
        result = EXCLAMATION_CMD_REGEX.replace(result, "！")
        result = DOUBLE_NEWLINE_CMD_REGEX.replace(result, "\n\n")
        result = SINGLE_NEWLINE_CMD_REGEX.replace(result, "\n")
        result = HALF_SPACE_CMD_REGEX.replace(result, " ")
        result = FULL_SPACE_CMD_REGEX.replace(result, "　")
        result = inferQuestionMarks(result)
        return normalizeWhitespace(result)
    }

    /**
     * Deterministic 0ms Japanese question-mark inference (e.g. 「大丈夫ですか。」 -> 「大丈夫ですか？」).
     * Leaves statements like 「〜かと思います。」「〜かもしれません。」「なんか。」 untouched.
     */
    fun inferQuestionMarks(text: String): String {
        if (text.isBlank()) return text
        return QUESTION_ENDING_REGEX.replace(text) { match ->
            "${match.groupValues[1]}？"
        }.replace(DUPLICATE_END_PUNCT_REGEX, "$1")
    }

    fun normalizeWhitespace(text: String): String {
        if (text.isBlank()) return ""
        return text
            .replace("\r\n", "\n")
            .replace('\r', '\n')
            .replace(TRAILING_LINE_SPACES_REGEX, "\n")
            .replace(EXCESS_NEWLINES_REGEX, "\n\n")
            .trim()
    }
}
