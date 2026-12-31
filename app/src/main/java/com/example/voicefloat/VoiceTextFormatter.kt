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

    // Inline reaction parentheticals spoken WITHOUT "かっこ閉じ"
    // (e.g. 「ありがとうございます括弧汗。」 -> 「ありがとうございます（汗）」, 「それは困りましたね、かっこアセ。」 -> 「それは困りましたね（汗）」).
    // Uses word-level negative lookbehinds (never a character class, so words ending in 「す」「き」 like 「ありがとうございます」 still match!).
    private val REACTION_SHORTHAND_PARENS_REGEX = Regex(
        "[。、 \\t　]*(?<!かぎ)(?<!カギ)(?<!鍵)(?<!すみつき)(?<!隅付き)(?:まる|丸)?(?:かっこ|カッコ|括弧|格好)[、・ \\t　]*(笑い|わらい|ワライ|笑|泣き|なき|ナキ|泣|亡き|無き|鳴き|汗|あせ|アセ|焦|爆|ばく|バク|怒|おこ|オコ)(?:。|(?=$|[\\s、？！!?]))?"
    )

    // Normalize already-parenthesized reaction tags produced directly by ASR/LLM
    // (e.g. 「それは困りましたね、（アセ）。」 -> 「それは困りましたね（汗）」, 「それ楽しいよね。（笑い）」 -> 「それ楽しいよね（笑）」).
    private val PARENS_REACTION_NORMALIZE_REGEX = Regex(
        "[。、 \\t　]*[（(][ \\t　]*(笑い|わらい|ワライ|笑|泣き|なき|ナキ|泣|亡き|無き|鳴き|汗|あせ|アセ|焦|爆|ばく|バク|怒|おこ|オコ)[ \\t　]*[）)](?:。|(?=$|[\\s、？！!?]))?"
    )

    // Common Japanese tag parentheticals spoken WITHOUT saying "かっこ閉じ" (e.g. カッコ仮 -> （仮）)
    private val COMMON_SHORTHAND_PARENS_REGEX = Regex(
        "(?<!かぎ)(?<!カギ)(?<!鍵)(?<!すみつき)(?<!隅付き)(?:まる|丸)?(?:かっこ|カッコ|括弧)[、・ \\t　]*(仮|かり|カリ|注|ちゅう|チュウ|略|りゃく|リャク|済|完|予定|確認中|調整中|重要|参考|補足|未定|要確認)"
    )

    // General closing-less カッコ〇〇 right before punctuation, whitespace, or end-of-text,
    // strictly guarding normal words like かっこいい / かっこよく / かっこつけ / かっこ悪い.
    private val TRAILING_SHORTHAND_PARENS_REGEX = Regex(
        "(?<!かぎ)(?<!カギ)(?<!鍵)(?<!すみつき)(?<!隅付き)(?:まる|丸)?(?:かっこ|カッコ|括弧)[ \\t　]*(?!(?:いい|よく|よ|つけ|悪|わる|イイ|ヨ|ツケ|閉じ|とじ|おわり|終わり))([^()（）「」【】、。？！!?\\s]{1,15})(?=$|[、。？！!?\\s])"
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

    // Bare spoken 「スペース」 / 「すぺーす」 defaults to full-width space 「　」 (0ms local),
    // while strictly protecting normal compound nouns (駐車スペース / 作業スペース / フリースペース /
    // スペースキー / スペースシャトル etc.) and grammatical uses followed by particles.
    private val BARE_SPACE_CMD_REGEX = Regex(
        "(?<!駐車)(?<!作業)(?<!空き)(?<!共有)(?<!収納)(?<!居住)(?<!生活)(?<!休憩)(?<!喫煙)(?<!授乳)" +
            "(?<!展示)(?<!販売)(?<!受付)(?<!待合)(?<!事務)(?<!飲食)(?<!フリー)(?<!キッズ)(?<!オープン)" +
            "(?<!イベント)(?<!ワーク)(?<!オフィス)(?<!パーソナル)(?<!コワーキング)(?<!レンタル)(?<!バック)" +
            "(?<!サイバー)(?<!メタ)(?<!半角)(?<!全角)" +
            "[、 \\t　]*(?:スペース|すぺーす)[、 \\t　]*" +
            "(?!(?:キー|バー|シャトル|シップ|ステーション|コロニー|オペラ|デブリ|グレー|グレイ|マウンテン|" +
            "インベーダー|レンジャー|ラボ|マン|スーツ|を|は|が|の|で|に|も|へ|から|まで|って|だ|です|的))"
    )

    private val TRAILING_LINE_SPACES_REGEX = Regex("[ \\t]+\\n")
    private val EXCESS_NEWLINES_REGEX = Regex("\\n{3,}")

    // Convert half-width ? / ! produced by ASR intonation (e.g. Haas「大丈夫ですか?」) into
    // full-width ？ / ！ after Japanese characters while strictly protecting URLs and English text.
    private val JAPANESE_HALFWIDTH_Q_EX_REGEX = Regex(
        "(?<=[ぁ-んァ-ヶー一-龥々〆ヵヶ」』）)》】〜～…？！])([?!]+)(?![A-Za-z0-9_=&/%])"
    )

    private val SHORTHAND_WORD_CANONICAL = mapOf(
        "笑い" to "笑",
        "わらい" to "笑",
        "ワライ" to "笑",
        "泣き" to "泣",
        "なき" to "泣",
        "ナキ" to "泣",
        "亡き" to "泣",
        "無き" to "泣",
        "鳴き" to "泣",
        "あせ" to "汗",
        "アセ" to "汗",
        "焦" to "汗",
        "ばく" to "爆",
        "バク" to "爆",
        "おこ" to "怒",
        "オコ" to "怒",
        "かり" to "仮",
        "カリ" to "仮",
        "ちゅう" to "注",
        "チュウ" to "注",
        "りゃく" to "略",
        "リャク" to "略"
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
        result = REACTION_SHORTHAND_PARENS_REGEX.replace(result) { match ->
            val rawWord = match.groupValues[1]
            val canonical = SHORTHAND_WORD_CANONICAL[rawWord] ?: rawWord
            "（$canonical）"
        }
        result = PARENS_REACTION_NORMALIZE_REGEX.replace(result) { match ->
            val rawWord = match.groupValues[1]
            val canonical = SHORTHAND_WORD_CANONICAL[rawWord] ?: rawWord
            "（$canonical）"
        }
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
        result = BARE_SPACE_CMD_REGEX.replace(result, "　")
        result = normalizeJapaneseQuestionAndExclamationMarks(result)
        result = inferQuestionMarks(result)
        return normalizeWhitespace(result)
    }

    /**
     * Converts half-width `?` / `!` following Japanese text into full-width `？` / `！`
     * without touching URLs or English sentences.
     */
    fun normalizeJapaneseQuestionAndExclamationMarks(text: String): String {
        if (text.isEmpty() || (!text.contains('?') && !text.contains('!'))) return text
        return JAPANESE_HALFWIDTH_Q_EX_REGEX.replace(text) { match ->
            match.groupValues[1]
                .replace('?', '？')
                .replace('!', '！')
        }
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
