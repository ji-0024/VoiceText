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
 * Lightweight, zero-latency deterministic formatter for unambiguous Japanese voice editing
 * commands (explicit bracket pairs, explicit half/full-width space, standalone line break),
 * whitespace normalization, and readability line breaks after Japanese periods (。).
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

    fun formatReadability(rawText: String, mode: LineBreakMode): String {
        return LocalTextFormatter.formatReadability(rawText, mode)
    }

    fun applyBasicCommands(text: String): String {
        if (text.isBlank()) return ""
        var result = text
        result = CORNER_BRACKETS_REGEX.replace(result) { "「${it.groupValues[1].trim()}」" }
        result = LENTICULAR_BRACKETS_REGEX.replace(result) { "【${it.groupValues[1].trim()}】" }
        result = FULL_PARENS_REGEX.replace(result) { "（${it.groupValues[1].trim()}）" }
        result = DOUBLE_NEWLINE_CMD_REGEX.replace(result, "\n\n")
        result = SINGLE_NEWLINE_CMD_REGEX.replace(result, "\n")
        result = HALF_SPACE_CMD_REGEX.replace(result, " ")
        result = FULL_SPACE_CMD_REGEX.replace(result, "　")
        return normalizeWhitespace(result)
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
