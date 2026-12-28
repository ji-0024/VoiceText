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

    // Short / context-sensitive fillers removed ONLY when explicitly separated by pause punctuation or space
    private val PUNCTUATED_FILLER_REGEX = Regex(
        "(?:^|(?<=[、。？！!?\\s]))(?:えー+|あー+|まあ|えっ|んー+|あの|その)[、,]+[ \\t　]*"
    )

    private val DUPLICATE_COMMA_REGEX = Regex("、{2,}")
    private val LEADING_COMMA_REGEX = Regex("^[、,\\s　]+")
    private val MULTI_SPACE_REGEX = Regex("[ \\t]{2,}")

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
}
