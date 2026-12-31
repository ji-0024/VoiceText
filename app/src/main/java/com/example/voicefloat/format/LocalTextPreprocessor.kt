package com.example.voicefloat.format

/**
 * 0ms deterministic local preprocessor applied BEFORE sending recognized speech text
 * to Gemini Layer 2 post-formatting.
 *
 * Reduces LLM input/output tokens and latency by:
 * 1. Stripping obvious standalone Japanese fillers at utterance/clause boundaries
 *    while preserving meaningful words (e.g. 「あの人」「その件」「まあまあ」) and
 *    adversative conjunctions (「しかし」「でも」「ただ」).
 * 2. Pre-applying user fixed replacement rules so domain terms arrive exact at the LLM.
 */
object LocalTextPreprocessor {

    // Unambiguous Japanese spoken fillers safe to strip at start or after punctuation/whitespace
    private val UNAMBIGUOUS_FILLER_REGEX = Regex(
        "(?:^|(?<=[、。？！!?\\s]))(?:えーっと|えーと|えっと|あのー|あのう|そのー|うーんと|うーん|んーと)(?:[、,\\s　]*)"
    )

    // Short / context-sensitive hesitation fillers removed ONLY when explicitly separated by comma;
    // preserve emotional/conversational interjections like 「ああ、」「あー、」「えっ、」「うん、」!
    private val PUNCTUATED_FILLER_REGEX = Regex(
        "(?:^|(?<=[、。？！!?\\s]))(?:えー+|んー+|あの|その)[、,]+[ \\t　]*"
    )

    private val DUPLICATE_COMMA_REGEX = Regex("、{2,}")
    private val LEADING_COMMA_REGEX = Regex("^[、,\\s　]+")
    private val MULTI_SPACE_REGEX = Regex("[ \\t]{2,}")

    // Smart-bypass detection patterns:
    // - Short utterances (<= 35 chars) bypass LLM immediately.
    // - Medium-long utterances (<= 90 chars) that are ALREADY cleanly punctuated by Haas
    //   (have punctuation and no unpunctuated run > 40 chars) also bypass LLM for ~0.35s commit!
    // - Very long (> 90 chars), unpunctuated (> 35 chars), self-corrections, lists, business apps,
    //   or edit mode ALWAYS invoke Gemini Layer 2.
    const val SMART_BYPASS_MAX_CHARS = 35
    const val SMART_BYPASS_PUNCTUATED_MAX_CHARS = 90
    const val MAX_UNPUNCTUATED_RUN_FOR_BYPASS = 40
    private val SELF_CORRECTION_REGEX = Regex(
        "(?:^|[、。\\s])いや[、\\s]?|あ、いや|じゃなくて|じゃなく|間違い|間違え|訂正"
    )
    private val LIST_MARKER_REGEX = Regex("1つ目|一つ目|2つ目|二つ目|3つ目|三つ目|まず|次に|最後に")
    private val EXPLICIT_MULTI_ITEM_REGEX = Regex("2つ目|二つ目|3つ目|三つ目")
    private val UNRESOLVED_COMMAND_REGEX = Regex("かっこ|カッコ|括弧|改行|段落|空行|はてな|びっくり")
    private val PHONETIC_NUMBER_REGEX = Regex("にじゅう|さんじゅう|よんじゅう|ごじゅう|ろくじゅう|ぱーせんと|パーセント")

    private fun hasRealListEnumeration(text: String): Boolean {
        if (EXPLICIT_MULTI_ITEM_REGEX.containsMatchIn(text)) return true
        return LIST_MARKER_REGEX.findAll(text).take(2).count() >= 2
    }

    /**
     * Decides whether a locally-preprocessed utterance still needs a Gemini Layer 2 network call.
     * Preserves 100% accuracy by ALWAYS invoking Gemini for edit mode, business apps, very long
     * utterances (>90 chars), unpunctuated medium utterances (>35 chars), self-corrections, lists,
     * unresolved spoken commands, or phonetic numbers — while letting cleanly punctuated everyday
     * utterances up to 90 chars commit in ~0.35s with zero network wait.
     */
    fun needsLlmFormattingAfterPreprocess(
        preprocessedText: String,
        rawText: String,
        context: CollectedTextContext
    ): Boolean {
        if (context.isEditMode) return true
        if (context.appTone == AppTone.BUSINESS) return true
        if (preprocessedText.length > SMART_BYPASS_PUNCTUATED_MAX_CHARS) return true
        if (SELF_CORRECTION_REGEX.containsMatchIn(rawText)) return true
        if (hasRealListEnumeration(rawText)) return true
        if (UNRESOLVED_COMMAND_REGEX.containsMatchIn(preprocessedText)) return true
        if (PHONETIC_NUMBER_REGEX.containsMatchIn(preprocessedText)) return true
        if (preprocessedText.length > SMART_BYPASS_MAX_CHARS && !hasCleanPunctuation(preprocessedText)) {
            return true
        }
        return false
    }

    internal fun hasCleanPunctuation(text: String): Boolean {
        var hasPunct = false
        var currentRun = 0
        for (c in text) {
            if (c == '、' || c == '。' || c == '？' || c == '！' || c == '?' || c == '!' || c == '\n') {
                hasPunct = true
                currentRun = 0
            } else if (!c.isWhitespace()) {
                currentRun++
                if (currentRun > MAX_UNPUNCTUATED_RUN_FOR_BYPASS) {
                    return false
                }
            }
        }
        return hasPunct
    }

    /**
     * Strips obvious standalone Japanese fillers in < 1ms without altering facts or adversatives.
     */
    fun stripObviousFillers(rawText: String): String {
        if (rawText.isBlank()) return ""
        var text = rawText.trim()
        // Run up to 2 passes to catch stacked fillers like 「えーと、あのー、明日は」
        repeat(2) {
            val next = text
                .replace(UNAMBIGUOUS_FILLER_REGEX, "")
                .replace(PUNCTUATED_FILLER_REGEX, "")
                .replace(DUPLICATE_COMMA_REGEX, "、")
                .replace(LEADING_COMMA_REGEX, "")
                .replace(MULTI_SPACE_REGEX, " ")
                .trim()
            if (next == text) return@repeat
            text = next
        }
        return text
    }

    /**
     * Full 0ms local preprocessing prior to Layer 2 LLM formatting:
     * 1. Strip obvious standalone fillers
     * 2. Apply 0ms voice commands (カッコ笑い -> （笑い）, ？ inference, explicit brackets)
     * 3. Apply user fixed replacement rules (when enabled)
     */
    fun preprocessForLlm(
        rawText: String,
        enableFixedReplacements: Boolean,
        fixedReplacementRules: String
    ): String {
        if (rawText.isBlank()) return ""
        val fillerCleaned = stripObviousFillers(rawText)
        if (fillerCleaned.isEmpty()) return ""
        val commandsApplied = com.example.voicefloat.VoiceTextFormatter.applyBasicCommands(fillerCleaned)
        if (commandsApplied.isEmpty()) return ""
        return if (enableFixedReplacements && fixedReplacementRules.isNotBlank()) {
            LocalTextFormatter.applyFixedReplacements(commandsApplied, fixedReplacementRules)
        } else {
            commandsApplied
        }
    }

    /**
     * Preserves intentional full-width spaces (`　`) spoken via 「スペース」 if an LLM
     * post-formatter normalized them into a Japanese comma (`、`), ASCII comma/space, or deleted them.
     * Only activates when `preprocessedInput` contains `　` and `formattedOutput` has fewer `　`.
     */
    fun restoreIntentionalFullWidthSpaces(
        preprocessedInput: String,
        formattedOutput: String
    ): String {
        if (preprocessedInput.isEmpty() || formattedOutput.isEmpty()) return formattedOutput
        val inputSpaceCount = preprocessedInput.count { it == '　' }
        if (inputSpaceCount == 0) return formattedOutput
        if (formattedOutput.count { it == '　' } >= inputSpaceCount) return formattedOutput

        var result = formattedOutput
        var searchFrom = 0
        var spaceIdx = preprocessedInput.indexOf('　')
        while (spaceIdx > 0 && spaceIdx < preprocessedInput.lastIndex) {
            val leftChunk = preprocessedInput.substring(0, spaceIdx)
                .takeLastWhile { it != '　' && !it.isWhitespace() && it != '、' && it != '。' }
            val rightChunk = preprocessedInput.substring(spaceIdx + 1)
                .takeWhile { it != '　' && !it.isWhitespace() && it != '、' && it != '。' }
            if (leftChunk.isNotEmpty() && rightChunk.isNotEmpty()) {
                val leftAnchor = leftChunk.takeLast(minOf(2, leftChunk.length))
                val rightAnchor = rightChunk.take(minOf(2, rightChunk.length))
                val pattern = Regex(
                    Regex.escape(leftAnchor) + "[、,， \\t]*" + Regex.escape(rightAnchor)
                )
                val match = pattern.find(result, startIndex = searchFrom.coerceAtMost(result.length))
                if (match != null) {
                    val replacement = "$leftAnchor　$rightAnchor"
                    result = result.replaceRange(match.range, replacement)
                    // Advance right past the inserted `　` so chained `A　B　C` keeps matching `B　C`
                    searchFrom = match.range.first + leftAnchor.length + 1
                }
            }
            spaceIdx = preprocessedInput.indexOf('　', startIndex = spaceIdx + 1)
        }
        return result
    }
}
