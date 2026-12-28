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
    // - at end of text (followed only by whitespace / closing brackets)
    private val PERIOD_BREAK_REGEX = Regex(
        "([。？！])(?![ \\t　]*[\\r\\n]|[」』）)》】]|[\\s」』）)》】]*$)[ \\t　]*"
    )

    // Guard against accidental triple+ blank lines when combining AI bullet/paragraph output with local breaks
    private val EXCESS_NEWLINES_REGEX = Regex("\\n{3,}")

    private val cacheLock = Any()
    private var cachedSource: String? = null
    private var cachedRegex: Regex? = null
    private var cachedMap: Map<String, String> = emptyMap()
    private var cachedMaxKeyLength: Int = 0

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
     * Applies offline fixed replacements in a single longest-match-first regex pass,
     * preventing shorter keys from corrupting longer phrases and preventing chained re-replacements.
     */
    fun applyFixedReplacements(text: String, rulesRaw: String): String {
        if (text.isEmpty() || rulesRaw.isBlank()) return text
        val (regex, map, _) = getCompiledRules(rulesRaw)
        if (regex == null) return text
        return regex.replace(text) { match ->
            map[match.value] ?: match.value
        }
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
            CompiledRules(null, emptyMap(), 0)
        }
        return StreamLayer3Processor(
            regex = compiled.regex,
            map = compiled.map,
            maxKeyLength = compiled.maxKeyLength,
            lineBreakMode = lineBreakMode
        )
    }

    private data class CompiledRules(
        val regex: Regex?,
        val map: Map<String, String>,
        val maxKeyLength: Int
    )

    private fun getCompiledRules(rulesRaw: String): CompiledRules {
        synchronized(cacheLock) {
            if (cachedSource != rulesRaw) {
                rebuildCacheLocked(rulesRaw)
            }
            return CompiledRules(cachedRegex, cachedMap, cachedMaxKeyLength)
        }
    }

    class StreamLayer3Processor internal constructor(
        private val regex: Regex?,
        private val map: Map<String, String>,
        private val maxKeyLength: Int,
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
            val activeRegex = regex
            if (activeRegex == null || maxKeyLength <= 0) {
                return input
            }
            if (input.isNotEmpty()) {
                replaceBuf.append(input)
            }
            if (replaceBuf.isEmpty()) return ""

            if (final) {
                val all = replaceBuf.toString()
                replaceBuf.setLength(0)
                return activeRegex.replace(all) { m -> map[m.value] ?: m.value }
            }

            // Any match starting strictly before `safeEmitLimit` is guaranteed not to be
            // superseded by a longer key extending past the current buffer end.
            val safeEmitLimit = replaceBuf.length - maxKeyLength
            if (safeEmitLimit <= 0) return ""

            val text = replaceBuf.toString()
            val out = StringBuilder(safeEmitLimit)
            var cursor = 0
            while (cursor < safeEmitLimit) {
                val match = activeRegex.find(text, cursor)
                if (match == null || match.range.first >= safeEmitLimit) {
                    out.append(text, cursor, safeEmitLimit)
                    cursor = safeEmitLimit
                    break
                }
                if (match.range.first > cursor) {
                    out.append(text, cursor, match.range.first)
                }
                out.append(map[match.value] ?: match.value)
                cursor = match.range.last + 1
            }
            replaceBuf.delete(0, cursor)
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
     * Parses `incomingRaw` for overwrite mode, returning `(normalizedRulesText, importedRuleCount)`.
     */
    fun normalizeImportedRules(incomingRaw: String): Pair<String, Int> {
        val incoming = parseRules(incomingRaw)
        return formatRulesCanonical(incoming) to incoming.size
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
