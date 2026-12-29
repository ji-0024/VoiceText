package com.example.voicefloat.format

import com.example.voicefloat.LineBreakMode

/**
 * Built-in industry-specific fixed replacement presets (Layer 3 offline post-processing).
 * Ordered with general business first for broad applicability.
 */
enum class ReplacementPreset(
    val id: String,
    val displayName: String,
    val rulesText: String
) {
    BUSINESS(
        id = "business",
        displayName = "ビジネス一般",
        rulesText = """
            # ビジネス一般
            おつかれさま=>お疲れ様
            よろしくおねがいします=>よろしくお願いいたします
            ぎじろく=>議事録
            ていあんしょ=>提案書
            すけじゅーる=>スケジュール
            みーてぃんぐ=>ミーティング
            おんらいん=>オンライン
            ぴーでぃーえふ=>PDF
            えくせる=>Excel
            ぱわーぽいんと=>PowerPoint
            せいきゅうしょ=>請求書
            みつもりしょ=>見積書
        """.trimIndent()
    ),
    IT_DEV(
        id = "it_dev",
        displayName = "IT・開発",
        rulesText = """
            # IT・開発
            ぎっとはぶ=>GitHub
            ぷるりく=>PR
            こみっと=>コミット
            まーじ=>マージ
            でぷろい=>デプロイ
            りふぁくたりんぐ=>リファクタリング
            えーぴーあい=>API
            じぇいそん=>JSON
            えすきゅーえる=>SQL
            どっかー=>Docker
            たいぷすくりぷと=>TypeScript
            ことりん=>Kotlin
        """.trimIndent()
    ),
    MEDICAL(
        id = "medical",
        displayName = "医療・看護",
        rulesText = """
            # 医療・看護
            ばいたる=>バイタル
            えすぴーおーつー=>SpO2
            かるて=>カルテ
            しょほうせん=>処方箋
            いんないかんせん=>院内感染
            えむあーるあい=>MRI
            しーてぃー=>CT
            いんふぉーむどこんせんと=>インフォームドコンセント
            かんごきろく=>看護記録
            とうやく=>投薬
            しんりょうじょうほうていきょうしょ=>診療情報提供書
        """.trimIndent()
    ),
    CARE_WELFARE(
        id = "care_welfare",
        displayName = "介護・福祉",
        rulesText = """
            # 介護・福祉
            ケアマネージャー=>ケアマネジャー
            きょたく=>居宅
            きょたくかいごしえん=>居宅介護支援
            国保レン=>国保連
            こくほれん=>国保連
            ライフ=>LIFE
            エーディーエル=>ADL
            アイエーディーエル=>IADL
            ビーシーピー=>BCP
            サせき=>サ責
            させき=>サ責
            しょぐうかいぜん=>処遇改善
            くぶんへんこう=>区分変更
            にんていちょうさ=>認定調査
            しょうきぼたきのう=>小規模多機能型居宅介護
            ふくしようぐ=>福祉用具
            じゅうたくかいしゅう=>住宅改修
        """.trimIndent()
    )
}

/**
 * Layer 3 of the Aqua Voice 3-layer formatting pipeline:
 * 0ms deterministic local post-processing applied immediately before `InputConnection.commitText()`
 * for every ASR engine (offline Haas ONNX, Gemini Live, Deepgram, AmiVoice):
 *
 * 1. `applyFixedReplacements()` — single-pass longest-match-first regex replacement (cached)
 * 2. `formatReadability()` — period-based line breaks / blank lines
 */
object LocalTextFormatter {

    // Break after sentence-ending punctuation (。/？/！) unless:
    // - already followed by a newline (with optional spaces before it)
    // - immediately before a closing bracket (」』）)》】)
    // - immediately before an inline reaction tag (（笑）/（泣）/（汗）/（爆）/（怒）)
    // - at end of text (followed only by whitespace / closing brackets)
    private val PERIOD_BREAK_REGEX = Regex(
        "([。？！])(?![ \\t　]*[\\r\\n]|[」』）)》】]|[ \\t　]*（(?:笑|泣|汗|爆|怒)）|[\\s」』）)》】]*$)[ \\t　]*"
    )

    // Guard against accidental triple+ blank lines when combining AI bullet/paragraph output with local breaks
    private val EXCESS_NEWLINES_REGEX = Regex("\\n{3,}")

    private val cacheLock = Any()
    private var cachedSource: String? = null
    private var cachedRegex: Regex? = null
    private var cachedMap: Map<String, String> = emptyMap()
    private var cachedMaxKeyLength: Int = 0
    private var cachedPhoneticIndex: KanjiReadingMatcher.PhoneticIndex = KanjiReadingMatcher.PhoneticIndex.EMPTY
    private var cachedAsciiTargets: Map<String, String> = emptyMap()
    private var cachedMaxAsciiTargetLen: Int = 0

    /**
     * Backward-compatible alias for the built-in care/welfare terminology preset.
     */
    val DEFAULT_CARE_RULES_PRESET: String
        get() = ReplacementPreset.CARE_WELFARE.rulesText

    /**
     * Executes Layer 3 in strict specification order:
     * 1. Fixed replacement rules (when enabled)
     * 2. Period-based readability line breaks
     */
    fun processLayer3(
        rawText: String,
        enableFixedReplacements: Boolean,
        fixedReplacementRules: String,
        lineBreakMode: LineBreakMode
    ): String {
        if (rawText.isEmpty()) return rawText
        val replaced = if (enableFixedReplacements && fixedReplacementRules.isNotBlank()) {
            applyFixedReplacements(rawText, fixedReplacementRules)
        } else {
            rawText
        }
        return formatReadability(replaced, lineBreakMode)
    }

    /**
     * Pre-compiles and caches the literal regex, phonetic Kanji-reading Trie, and ASCII normalizer
     * on a background thread so the very first speech commit incurs ~0ms compilation overhead.
     */
    fun prewarm(rulesRaw: String) {
        if (rulesRaw.isBlank()) return
        getCompiledRules(rulesRaw)
    }

    /**
     * Applies offline fixed replacements in a single longest-match-first regex pass,
     * plus 0ms offline kanji-reading (phonetic) matching on untouched gaps so kana rules
     * like `やまかわしょうじ=>山川商事` also fix homophone kanji misrecognitions without chaining.
     */
    fun applyFixedReplacements(text: String, rulesRaw: String): String {
        if (text.isEmpty() || rulesRaw.isBlank()) return text
        val compiled = getCompiledRules(rulesRaw)
        return applyCompiledReplacements(text, compiled)
    }

    private fun applyCompiledReplacements(text: String, compiled: CompiledRules): String {
        if (text.isEmpty()) return text
        if (compiled.regex == null && compiled.phoneticIndex.isEmpty && compiled.asciiTargetMap.isEmpty()) {
            return text
        }
        val out = StringBuilder(text.length + 16)
        applyUnifiedPrefix(
            text = text,
            start = 0,
            emitLimit = text.length,
            hardEnd = text.length,
            compiled = compiled,
            out = out
        )
        return out.toString()
    }

    /**
     * Single-pass unified longest-match scanner combining:
     * 1. Exact literal rules (`regex.matchAt`) with short-Katakana compound-word boundary protection
     * 2. 0ms offline phonetic Kanji/Kana/Number reading matches (`KanjiReadingMatcher`)
     * 3. Word-boundary-safe ASCII target normalization (`iadl` -> `IADL`, `spo2` -> `SpO2`, etc.)
     *
     * At every position, the LONGEST matching span wins regardless of matcher type, so a short
     * rule like `ライフ=>LIFE` can NEVER chop a longer word like `ライフケア` or `ライフヒストリー`.
     * Cursor always advances past the matched span so chained re-replacement is impossible.
     */
    private fun applyUnifiedPrefix(
        text: String,
        start: Int,
        emitLimit: Int,
        hardEnd: Int,
        compiled: CompiledRules,
        out: StringBuilder
    ): Int {
        val regex = compiled.regex
        val map = compiled.map
        val phoneticIndex = compiled.phoneticIndex
        val asciiTargets = compiled.asciiTargetMap
        val sliceEnd = minOf(hardEnd, text.length)
        var i = start

        while (i < emitLimit) {
            var bestEnd = -1
            var bestReplacement: String? = null

            // Candidate 1: Exact literal match at `i`
            if (regex != null) {
                val lit = regex.matchAt(text, i)
                if (lit != null) {
                    val litEnd = lit.range.last + 1
                    if (litEnd <= sliceEnd) {
                        val matched = lit.value
                        val blockedByKatakanaWord = isShortKatakanaWord(matched) && (
                            (i > 0 && isKatakanaChar(text[i - 1])) ||
                                (litEnd < text.length && isKatakanaChar(text[litEnd]))
                            )
                        if (!blockedByKatakanaWord) {
                            bestEnd = litEnd
                            bestReplacement = map[matched] ?: matched
                        }
                    }
                }
            }

            // Candidate 2: Phonetic (Kanji/Kana/Number/Time) reading match at `i`
            if (!phoneticIndex.isEmpty) {
                val phon = KanjiReadingMatcher.findBestMatchAt(text, i, sliceEnd, phoneticIndex)
                if (phon != null && phon.endExclusive > bestEnd) {
                    bestEnd = phon.endExclusive
                    bestReplacement = phon.rule.target
                }
            }

            // Candidate 3: Word-boundary-safe ASCII target match at `i`
            if (asciiTargets.isNotEmpty() &&
                isAsciiOrFullwidthAlnum(text[i]) &&
                (i == 0 || !isAsciiOrFullwidthAlnum(text[i - 1]))
            ) {
                val asciiMatch = findAsciiTargetMatchAt(text, i, sliceEnd, asciiTargets)
                if (asciiMatch != null && asciiMatch.first > bestEnd) {
                    bestEnd = asciiMatch.first
                    bestReplacement = asciiMatch.second
                }
            }

            if (bestReplacement != null && bestEnd > i) {
                out.append(bestReplacement)
                i = bestEnd
            } else {
                out.append(text[i])
                i++
            }
        }
        return i
    }

    private fun findAsciiTargetMatchAt(
        text: String,
        start: Int,
        endLimit: Int,
        asciiTargets: Map<String, String>
    ): Pair<Int, String>? {
        val c = text[start]
        var end = start + 1
        while (end < endLimit && isAsciiOrFullwidthAlnum(text[end])) {
            end++
        }
        // If the token touches the full text length beyond endLimit, avoid matching partial token
        if (end < text.length && isAsciiOrFullwidthAlnum(text[end])) return null

        // Check spaced single-letter acronym run (e.g. "i a d l" -> "IADL")
        if (end - start == 1 && isAsciiOrFullwidthLetter(c)) {
            var runEnd = end
            val joined = StringBuilder().append(toHalfwidthLowerChar(c))
            var letterCount = 1
            while (runEnd + 1 < endLimit &&
                (text[runEnd] == ' ' || text[runEnd] == '　') &&
                isAsciiOrFullwidthLetter(text[runEnd + 1]) &&
                (runEnd + 2 >= text.length || !isAsciiOrFullwidthAlnum(text[runEnd + 2])) &&
                letterCount < 8
            ) {
                joined.append(toHalfwidthLowerChar(text[runEnd + 1]))
                runEnd += 2
                letterCount++
            }
            if (letterCount >= 2) {
                val spacedMatch = asciiTargets[joined.toString()]
                if (spacedMatch != null) {
                    return runEnd to spacedMatch
                }
            }
        }

        val lowerBuf = StringBuilder(end - start)
        for (k in start until end) {
            lowerBuf.append(toHalfwidthLowerChar(text[k]))
        }
        val canonical = asciiTargets[lowerBuf.toString()] ?: return null
        return end to canonical
    }

    private fun isKatakanaChar(c: Char): Boolean {
        return (c in '\u30A1'..'\u30F6') || c == 'ー'
    }

    private fun isShortKatakanaWord(word: String): Boolean {
        if (word.isEmpty() || word.length > 4) return false
        for (c in word) {
            if (!isKatakanaChar(c)) return false
        }
        return true
    }

    /**
     * Creates a stateful sliding-window Layer 3 processor for SSE streaming so text flows into
     * `InputConnection.commitText()` immediately without waiting for full response completion,
     * while preserving exact longest-match fixed replacements and safe period line-break boundaries.
     */
    fun createStreamProcessor(
        enableFixedReplacements: Boolean,
        fixedReplacementRules: String,
        lineBreakMode: LineBreakMode
    ): StreamLayer3Processor {
        val compiled = if (enableFixedReplacements && fixedReplacementRules.isNotBlank()) {
            getCompiledRules(fixedReplacementRules)
        } else {
            CompiledRules(null, emptyMap(), 0, KanjiReadingMatcher.PhoneticIndex.EMPTY, emptyMap(), 0)
        }
        return StreamLayer3Processor(
            compiled = compiled,
            lineBreakMode = lineBreakMode
        )
    }

    internal data class CompiledRules(
        val regex: Regex?,
        val map: Map<String, String>,
        val maxKeyLength: Int,
        val phoneticIndex: KanjiReadingMatcher.PhoneticIndex,
        val asciiTargetMap: Map<String, String>,
        val maxAsciiTargetLength: Int
    ) {
        val maxHoldLength: Int
            get() = maxOf(maxKeyLength, phoneticIndex.maxSourceChars, maxAsciiTargetLength * 2)
    }

    private fun getCompiledRules(rulesRaw: String): CompiledRules {
        synchronized(cacheLock) {
            if (cachedSource != rulesRaw) {
                rebuildCacheLocked(rulesRaw)
            }
            return CompiledRules(
                cachedRegex,
                cachedMap,
                cachedMaxKeyLength,
                cachedPhoneticIndex,
                cachedAsciiTargets,
                cachedMaxAsciiTargetLen
            )
        }
    }

    class StreamLayer3Processor internal constructor(
        private val compiled: CompiledRules,
        private val lineBreakMode: LineBreakMode
    ) {
        private val replaceBuf = StringBuilder()
        private val periodBuf = StringBuilder()
        private var lastEmittedChar: Char? = null

        fun push(delta: String): String {
            if (delta.isEmpty()) return ""
            val normalized = delta.replace("\r\n", "\n").replace('\r', '\n')
            val replacedChunk = pushThroughFixedReplacer(normalized, final = false)
            if (replacedChunk.isEmpty()) return ""
            return pushThroughReadability(replacedChunk, final = false)
        }

        fun finish(): String {
            val tailReplaced = pushThroughFixedReplacer("", final = true)
            return pushThroughReadability(tailReplaced, final = true)
        }

        private fun pushThroughFixedReplacer(input: String, final: Boolean): String {
            val activeRegex = compiled.regex
            val phoneticIndex = compiled.phoneticIndex
            val asciiTargets = compiled.asciiTargetMap
            val holdLength = compiled.maxHoldLength
            if ((activeRegex == null && phoneticIndex.isEmpty && asciiTargets.isEmpty()) || holdLength <= 0) {
                return input
            }
            if (input.isNotEmpty()) {
                replaceBuf.append(input)
            }
            if (replaceBuf.isEmpty()) return ""

            if (final) {
                val all = replaceBuf.toString()
                replaceBuf.setLength(0)
                return applyCompiledReplacements(all, compiled)
            }

            // Any literal, phonetic, or ASCII-target match starting strictly before `safeEmitLimit`
            // is guaranteed not to be superseded by a longer match extending past buffer end.
            val safeEmitLimit = replaceBuf.length - holdLength
            if (safeEmitLimit <= 0) return ""

            val text = replaceBuf.toString()
            // Avoid splitting a Katakana compound word or ASCII token at the buffer boundary
            var effectiveLimit = safeEmitLimit
            while (effectiveLimit > 0 && effectiveLimit < text.length) {
                val prev = text[effectiveLimit - 1]
                val next = text[effectiveLimit]
                val insideAscii = (isAsciiOrFullwidthAlnum(prev) || prev == ' ' || prev == '　') &&
                    isAsciiOrFullwidthAlnum(next)
                val insideKatakana = isKatakanaChar(prev) && isKatakanaChar(next)
                if (insideAscii || insideKatakana) {
                    effectiveLimit--
                } else {
                    break
                }
            }
            if (effectiveLimit <= 0) return ""

            val out = StringBuilder(effectiveLimit + 16)
            val consumed = applyUnifiedPrefix(
                text = text,
                start = 0,
                emitLimit = effectiveLimit,
                hardEnd = text.length,
                compiled = compiled,
                out = out
            )
            replaceBuf.delete(0, consumed)
            return out.toString()
        }

        private fun pushThroughReadability(input: String, final: Boolean): String {
            if (lineBreakMode == LineBreakMode.NONE) {
                if (input.isNotEmpty()) lastEmittedChar = input.last()
                return input
            }
            if (input.isNotEmpty()) {
                periodBuf.append(input)
            }
            if (periodBuf.isEmpty()) return ""

            val combined = periodBuf.toString()
            periodBuf.setLength(0)

            if (final) {
                val formatted = formatReadabilityInternal(combined, lineBreakMode, trimTrailingNewlines = true)
                return collapseLeadingExcessNewlines(formatted)
            }

            // Hold trailing "。" / "？" / "！" (+ horizontal spaces) until next character arrives
            // so we never break before end-of-text, closing brackets, or an already-present newline.
            var holdStart = combined.length
            while (holdStart > 0 && isHorizontalSpace(combined[holdStart - 1])) {
                holdStart--
            }
            if (holdStart > 0 && isSentenceEndPunct(combined[holdStart - 1])) {
                holdStart--
                periodBuf.append(combined, holdStart, combined.length)
                if (holdStart == 0) return ""
                val ready = combined.substring(0, holdStart)
                return collapseLeadingExcessNewlines(
                    formatReadabilityInternal(ready, lineBreakMode, trimTrailingNewlines = false)
                )
            }
            return collapseLeadingExcessNewlines(
                formatReadabilityInternal(combined, lineBreakMode, trimTrailingNewlines = false)
            )
        }

        private fun isSentenceEndPunct(c: Char): Boolean {
            return c == '。' || c == '？' || c == '！'
        }

        private fun collapseLeadingExcessNewlines(chunk: String): String {
            if (chunk.isEmpty()) return ""
            var result = chunk
            if (lastEmittedChar == '\n' && result.startsWith("\n\n")) {
                result = result.removePrefix("\n")
            }
            if (result.isNotEmpty()) {
                lastEmittedChar = result.last()
            }
            return result
        }

        private fun isHorizontalSpace(c: Char): Boolean {
            return c == ' ' || c == '\t' || c == '　'
        }
    }

    fun formatReadability(rawText: String, mode: LineBreakMode): String {
        return formatReadabilityInternal(rawText, mode, trimTrailingNewlines = true)
    }

    private fun formatReadabilityInternal(
        rawText: String,
        mode: LineBreakMode,
        trimTrailingNewlines: Boolean
    ): String {
        if (mode == LineBreakMode.NONE || rawText.isBlank()) return rawText
        val separator = if (mode == LineBreakMode.BLANK_LINE) "\n\n" else "\n"
        val formatted = rawText
            .replace("\r\n", "\n")
            .replace('\r', '\n')
            .replace(PERIOD_BREAK_REGEX, "$1$separator")
            .replace(EXCESS_NEWLINES_REGEX, "\n\n")
        return if (trimTrailingNewlines) formatted.trimEnd('\n', '\r') else formatted
    }

    /**
     * Parses rules from `誤表記=>正表記`, CSV (`誤表記,正表記`), or TSV (`誤表記\t正表記`),
     * stripping UTF-8 BOM, ignoring blank/comment/header lines, and preferring later entries on duplicates.
     */
    fun parseRules(rulesRaw: String): LinkedHashMap<String, String> {
        val map = LinkedHashMap<String, String>()
        rulesRaw.removePrefix("\uFEFF")
            .lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") }
            .forEach { line ->
                val pair = parseRuleLine(line) ?: return@forEach
                val (from, to) = pair
                if (from.isNotEmpty()) {
                    map[from] = to
                }
            }
        return map
    }

    /**
     * Formats a parsed rule map into canonical `誤表記=>正表記` lines.
     */
    fun formatRulesCanonical(rules: Map<String, String>): String {
        if (rules.isEmpty()) return ""
        return rules.entries.joinToString("\n") { (from, to) -> "$from=>$to" }
    }

    /**
     * Result of deduplicated rule merging for preset/import operations.
     */
    data class MergeResult(
        val mergedText: String,
        val addedCount: Int,
        val skippedDuplicateCount: Int
    )

    /**
     * Merges `incomingRaw` into `existingRaw` (incoming overwrites duplicate keys), returning
     * `(normalizedMergedRulesText, importedRuleCount)`.
     */
    fun mergeRules(existingRaw: String, incomingRaw: String): Pair<String, Int> {
        val merged = parseRules(existingRaw)
        val incoming = parseRules(incomingRaw)
        merged.putAll(incoming)
        return formatRulesCanonical(merged) to incoming.size
    }

    /**
     * Merges `incomingRaw` into `existingRaw` while preventing exact duplicates,
     * Hiragana/Katakana-equivalent duplicates targeting the same output (e.g. `ライフ=>LIFE`
     * and `らいふ=>LIFE`), and self-mapping no-op rules (`A=>A`).
     */
    fun mergeRulesDeduplicated(existingRaw: String, incomingRaw: String): MergeResult {
        val existingCleaned = deduplicateRuleMap(parseRules(existingRaw))
        val incomingCleaned = deduplicateRuleMap(parseRules(incomingRaw))

        val seenNormalized = HashMap<String, String>(existingCleaned.size + incomingCleaned.size)
        for ((from, to) in existingCleaned) {
            seenNormalized[normalizedDedupKey(from, to)] = from
        }

        var added = 0
        var skipped = 0
        for ((from, to) in incomingCleaned) {
            val normKey = normalizedDedupKey(from, to)
            val existingKey = seenNormalized[normKey]
            if (existingKey != null || existingCleaned.containsKey(from)) {
                skipped++
            } else {
                existingCleaned[from] = to
                seenNormalized[normKey] = from
                added++
            }
        }
        return MergeResult(
            mergedText = formatRulesCanonical(existingCleaned),
            addedCount = added,
            skippedDuplicateCount = skipped
        )
    }

    /**
     * Removes redundant duplicate rules from `rulesRaw`:
     * - exact duplicate keys
     * - Hiragana/Katakana-equivalent keys mapping to the exact same target (prefers Hiragana key)
     * - self-mapping no-op rules (`from == to`)
     *
     * Returns `(cleanedCanonicalRulesText, removedCount)`.
     */
    fun deduplicateRules(rulesRaw: String): Pair<String, Int> {
        val rawEntries = parseRawRuleLines(rulesRaw)
        if (rawEntries.isEmpty()) return "" to 0
        val cleaned = deduplicateRuleMap(parseRules(rulesRaw))
        val removed = (rawEntries.size - cleaned.size).coerceAtLeast(0)
        return formatRulesCanonical(cleaned) to removed
    }

    /**
     * Removes rules belonging to `presetRulesRaw` (matching either exact key or
     * Hiragana/Katakana-equivalent key with the same target). Returns `(updatedText, removedCount)`.
     */
    fun removePresetRules(existingRaw: String, presetRulesRaw: String): Pair<String, Int> {
        val existing = parseRules(existingRaw)
        val preset = parseRules(presetRulesRaw)
        if (existing.isEmpty() || preset.isEmpty()) return formatRulesCanonical(existing) to 0

        val presetNormKeys = preset.entries.mapTo(HashSet()) { (k, v) -> normalizedDedupKey(k, v) }
        var removed = 0
        val iter = existing.entries.iterator()
        while (iter.hasNext()) {
            val (k, v) = iter.next()
            if (presetNormKeys.contains(normalizedDedupKey(k, v))) {
                iter.remove()
                removed++
            }
        }
        return formatRulesCanonical(existing) to removed
    }

    private fun parseRawRuleLines(rulesRaw: String): List<Pair<String, String>> {
        val list = ArrayList<Pair<String, String>>()
        rulesRaw.removePrefix("\uFEFF")
            .lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") }
            .forEach { line ->
                val pair = parseRuleLine(line) ?: return@forEach
                if (pair.first.isNotEmpty()) {
                    list.add(pair)
                }
            }
        return list
    }

    private fun deduplicateRuleMap(parsed: LinkedHashMap<String, String>): LinkedHashMap<String, String> {
        val result = LinkedHashMap<String, String>(parsed.size)
        val normToChosenKey = HashMap<String, String>(parsed.size)
        for ((from, to) in parsed) {
            if (from == to) continue
            val normKey = normalizedDedupKey(from, to)
            val prevKey = normToChosenKey[normKey]
            if (prevKey == null) {
                result[from] = to
                normToChosenKey[normKey] = from
            } else {
                // Prefer all-Hiragana key over Katakana equivalent (unified matcher covers both)
                val prevIsHira = isAllHiragana(prevKey)
                val currIsHira = isAllHiragana(from)
                if (!prevIsHira && currIsHira) {
                    result.remove(prevKey)
                    result[from] = to
                    normToChosenKey[normKey] = from
                }
            }
        }
        return result
    }

    private fun normalizedDedupKey(from: String, to: String): String {
        val normFrom = KanjiReadingMatcher.toHiragana(from).lowercase()
        return "$normFrom\u0000$to"
    }

    private fun isAllHiragana(text: String): Boolean {
        if (text.isEmpty()) return false
        for (c in text) {
            if (c !in '\u3041'..'\u3096' && c != 'ー') return false
        }
        return true
    }

    /**
     * Parses `incomingRaw` for overwrite mode, returning `(normalizedRulesText, importedRuleCount)`.
     */
    fun normalizeImportedRules(incomingRaw: String): Pair<String, Int> {
        val incoming = parseRules(incomingRaw)
        return formatRulesCanonical(incoming) to incoming.size
    }

    /**
     * Extracts ONLY explicit arrow-separated replacement lines (`=>`, `＝＞`, `→`) from freeform
     * text such as `custom_dict`, ignoring plain single-term entries so users who type
     * `やまかわしょうじ=>山川商事` into the custom dictionary still get 0ms offline replacement!
     */
    fun extractArrowRuleLines(rawText: String): String {
        if (rawText.isBlank()) return ""
        val lines = rawText.removePrefix("\uFEFF")
            .lineSequence()
            .map { it.trim() }
            .filter { line ->
                line.isNotEmpty() &&
                    !line.startsWith("#") &&
                    (line.contains("=>") || line.contains("＝＞") || line.contains("→"))
            }
            .mapNotNull { line ->
                val pair = parseRuleLine(line) ?: return@mapNotNull null
                "${pair.first}=>${pair.second}"
            }
            .toList()
        return lines.joinToString("\n")
    }

    /**
     * Expands one or more comma/space-separated misrecognized variants (e.g. `"記事録、ぎじろく"`)
     * mapped to a single target (`"議事録"`) into canonical `誤表記=>正表記` lines.
     */
    fun expandMultiSourceRules(sourcesRaw: String, target: String): List<Pair<String, String>> {
        val cleanTarget = target.trim()
        if (sourcesRaw.isBlank()) return emptyList()
        return sourcesRaw
            .split(Regex("[、,\\n\\r]+"))
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .map { it to cleanTarget }
    }

    private fun rebuildCacheLocked(rulesRaw: String) {
        val map = parseRules(rulesRaw)
        val sortedKeys = map.keys.sortedByDescending { it.length }
        cachedSource = rulesRaw
        cachedMap = map
        cachedMaxKeyLength = sortedKeys.firstOrNull()?.length ?: 0
        cachedRegex = if (sortedKeys.isEmpty()) {
            null
        } else {
            Regex(sortedKeys.joinToString("|") { Regex.escape(it) })
        }
        cachedPhoneticIndex = KanjiReadingMatcher.buildIndex(map)

        val asciiTargets = HashMap<String, String>()
        var maxAsciiLen = 0
        for (target in map.values) {
            if (isCanonicalAsciiTarget(target)) {
                asciiTargets[target.lowercase()] = target
                if (target.length > maxAsciiLen) maxAsciiLen = target.length
            }
        }
        cachedAsciiTargets = asciiTargets
        cachedMaxAsciiTargetLen = maxAsciiLen
    }

    private fun isCanonicalAsciiTarget(value: String): Boolean {
        if (value.length < 2) return false
        var hasLetter = false
        for (c in value) {
            if (c in 'A'..'Z' || c in 'a'..'z') {
                hasLetter = true
            } else if (c !in '0'..'9') {
                return false
            }
        }
        return hasLetter
    }

    private fun isAsciiOrFullwidthAlnum(c: Char): Boolean {
        return (c in 'A'..'Z') || (c in 'a'..'z') || (c in '0'..'9') ||
            (c in 'Ａ'..'Ｚ') || (c in 'ａ'..'ｚ') || (c in '０'..'９')
    }

    private fun isAsciiOrFullwidthLetter(c: Char): Boolean {
        return (c in 'A'..'Z') || (c in 'a'..'z') || (c in 'Ａ'..'Ｚ') || (c in 'ａ'..'ｚ')
    }

    private fun toHalfwidthLowerChar(c: Char): Char {
        return when (c) {
            in 'A'..'Z' -> (c.code + 32).toChar()
            in 'Ａ'..'Ｚ' -> (c.code - 'Ａ'.code + 'a'.code).toChar()
            in 'ａ'..'ｚ' -> (c.code - 'ａ'.code + 'a'.code).toChar()
            in '０'..'９' -> (c.code - '０'.code + '0'.code).toChar()
            else -> c
        }
    }

    internal fun parseRuleLine(line: String): Pair<String, String>? {
        val sep = when {
            line.contains("=>") -> "=>"
            line.contains("＝＞") -> "＝＞"
            line.contains("→") -> "→"
            line.contains("\t") -> "\t"
            line.contains(",") -> ","
            else -> return null
        }
        val parts = line.split(sep, limit = 2)
        if (parts.size < 2) return null
        val from = parts[0].trim().trim('"')
        val to = parts[1].trim().trim('"')
        if (from.isEmpty()) return null
        if (isHeaderLine(from, to)) return null
        return from to to
    }

    private fun isHeaderLine(from: String, to: String): Boolean {
        return from.equals("from", ignoreCase = true) ||
            from == "誤表記" ||
            (from.equals("before", ignoreCase = true) && to.equals("after", ignoreCase = true))
    }
}
