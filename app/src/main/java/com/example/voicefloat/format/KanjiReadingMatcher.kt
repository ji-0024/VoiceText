package com.example.voicefloat.format

import android.content.Context
import android.util.Log
import java.io.BufferedReader
import java.io.File
import java.io.InputStream
import java.io.InputStreamReader
import java.nio.charset.StandardCharsets

/**
 * 0ms offline Japanese phonetic (kanji, kana, and numeric/time reading) matcher backed by
 * a compact JIS Kanji reading table derived from Unicode UCD Unihan_Readings.txt
 * (Unicode-3.0 License).
 *
 * When a user registers a kana reading rule such as `やまかわしょうじ=>山川商事`, `こーかい=>コーカイ`,
 * or `じゅうじはん=>10:30`, offline ASR engines (e.g. Haas) often output homophone kanji or
 * numeric/time spellings (`山河商事`, `公開`, `10時半`, `10時30分`, `１０時３０分`, etc.).
 * This matcher resolves them in < 1ms completely offline without chaining.
 *
 * False-positive safety guards:
 * - All-kana spans (e.g. Katakana/Hiragana matching a kana rule) are always allowed.
 * - Kanji/digit spans with reading length >= 5 hiragana characters, OR length >= 4 targeting
 *   non-kanji text (Katakana / ASCII / numeric format like `コーカイ` or `2:30`), are matched
 *   by reading (including prolonged vowel `ー` expansion and `30分` <-> `はん`).
 * - Shorter Kanji-target spans (reading length 3..4) are matched ONLY when the span shares
 *   at least one Kanji character with the replacement target, preventing unrelated common
 *   homophones (e.g. 以上 vs 移乗, 正式 vs 清拭, 解除 vs 介助) from ever being falsely replaced.
 */
object KanjiReadingMatcher {

    private const val ASSET_NAME = "kanji_readings.tsv"
    private const val RESOURCE_PATH = "/kanji_readings.tsv"
    private const val MIN_PHONETIC_READING_LEN = 3
    private const val LONG_READING_FREE_MATCH_LEN = 5
    private const val NON_KANJI_TARGET_FREE_MATCH_LEN = 4
    private const val MAX_DFS_STATES_PER_POS = 256
    private const val MAX_SPAN_CHARS = 24

    data class PhoneticRule(
        val reading: String,
        val target: String,
        val targetKanji: Set<Char>,
        val allowAnyKanjiHomophone: Boolean
    )

    class TrieNode {
        var children: HashMap<Char, TrieNode>? = null
        var rule: PhoneticRule? = null

        fun getOrCreateChild(c: Char): TrieNode {
            val map = children ?: HashMap<Char, TrieNode>(4).also { children = it }
            return map.getOrPut(c) { TrieNode() }
        }

        fun getChild(c: Char): TrieNode? = children?.get(c)
    }

    class PhoneticIndex(
        val exactRoot: TrieNode,
        val looseRoot: TrieNode?,
        val maxReadingLen: Int,
        val isEmpty: Boolean
    ) {
        val maxSourceChars: Int
            get() = if (isEmpty) 0 else minOf(MAX_SPAN_CHARS, maxReadingLen + 2)

        companion object {
            val EMPTY = PhoneticIndex(TrieNode(), null, 0, true)
        }
    }

    private val loadLock = Any()
    @Volatile
    private var appContext: Context? = null
    @Volatile
    private var loadedKanjiReadings: Map<Char, Array<String>>? = null

    /**
     * Initializes the matcher with an Android Context so `assets/kanji_readings.tsv` is loaded
     * reliably on all Android versions and packaging modes. Safe to call multiple times.
     */
    fun init(context: Context) {
        appContext = context.applicationContext
        if (loadedKanjiReadings.isNullOrEmpty()) {
            ensureReadingsLoaded()
        }
    }

    /**
     * Non-blocking version of [init] for UI thread startup (`Application.onCreate`,
     * `InputMethodService.onCreate`, `MainActivity.onCreate`) so cold-start keyboard switching
     * never stalls waiting on asset I/O.
     */
    fun initAsync(context: Context) {
        appContext = context.applicationContext
        if (loadedKanjiReadings.isNullOrEmpty()) {
            Thread({ ensureReadingsLoaded() }, "KanjiReadings-Init").apply {
                isDaemon = true
            }.start()
        }
    }

    private fun getKanjiReadings(): Map<Char, Array<String>> {
        val cached = loadedKanjiReadings
        if (cached != null && (cached.isNotEmpty() || appContext == null)) {
            return cached
        }
        return ensureReadingsLoaded()
    }

    private fun ensureReadingsLoaded(): Map<Char, Array<String>> {
        synchronized(loadLock) {
            val existing = loadedKanjiReadings
            if (existing != null && existing.isNotEmpty()) {
                return existing
            }
            val (stream, source) = openReadingsStream()
            val map = if (stream != null) {
                parseKanjiReadings(stream)
            } else {
                emptyMap()
            }
            loadedKanjiReadings = map
            runCatching {
                Log.i("VoiceFloat-Perf", "KanjiReadingMatcher loaded=${map.size} (source=$source)")
            }
            return map
        }
    }

    private fun openReadingsStream(): Pair<InputStream?, String> {
        // 1. Android AssetManager (100% reliable on Android devices)
        val ctx = appContext
        if (ctx != null) {
            runCatching { ctx.assets.open(ASSET_NAME) }.getOrNull()?.let {
                return it to "assets"
            }
        }
        // 2. Classpath resource (JVM unit tests or JAR resources)
        KanjiReadingMatcher::class.java.getResourceAsStream(RESOURCE_PATH)?.let {
            return it to "classpath-abs"
        }
        KanjiReadingMatcher::class.java.classLoader?.getResourceAsStream(ASSET_NAME)?.let {
            return it to "classloader"
        }
        // 3. Direct file fallback for local JVM unit test runners
        val candidates = listOf(
            File("app/src/main/assets/$ASSET_NAME"),
            File("src/main/assets/$ASSET_NAME")
        )
        for (file in candidates) {
            if (file.isFile) {
                runCatching { file.inputStream() }.getOrNull()?.let {
                    return it to "file:${file.path}"
                }
            }
        }
        return null to "missing"
    }

    // Standard Japanese rendaku (voicing) & reverse-voicing lookup for compound kanji boundaries
    private val RENDAKU_MAP: Map<Char, CharArray> = mapOf(
        'か' to charArrayOf('が'), 'き' to charArrayOf('ぎ'), 'く' to charArrayOf('ぐ'),
        'け' to charArrayOf('げ'), 'こ' to charArrayOf('ご'),
        'さ' to charArrayOf('ざ'), 'し' to charArrayOf('じ'), 'す' to charArrayOf('ず'),
        'せ' to charArrayOf('ぜ'), 'そ' to charArrayOf('ぞ'),
        'た' to charArrayOf('だ'), 'ち' to charArrayOf('ぢ', 'じ'), 'つ' to charArrayOf('づ', 'ず'),
        'て' to charArrayOf('で'), 'と' to charArrayOf('ど'),
        'は' to charArrayOf('ば', 'ぱ'), 'ひ' to charArrayOf('び', 'ぴ'), 'ふ' to charArrayOf('ぶ', 'ぷ'),
        'へ' to charArrayOf('べ', 'ぺ'), 'ほ' to charArrayOf('ぼ', 'ぽ'),
        // Reverse voicing (e.g. 防=ぼう -> ほう)
        'が' to charArrayOf('か'), 'ぎ' to charArrayOf('き'), 'ぐ' to charArrayOf('く'),
        'げ' to charArrayOf('け'), 'ご' to charArrayOf('こ'),
        'ざ' to charArrayOf('さ'), 'じ' to charArrayOf('し'), 'ず' to charArrayOf('す'),
        'ぜ' to charArrayOf('せ'), 'ぞ' to charArrayOf('そ'),
        'だ' to charArrayOf('た'), 'で' to charArrayOf('て'), 'ど' to charArrayOf('と'),
        'ば' to charArrayOf('は', 'ぱ'), 'び' to charArrayOf('ひ', 'ぴ'), 'ぶ' to charArrayOf('ふ', 'ぷ'),
        'べ' to charArrayOf('へ', 'ぺ'), 'ぼ' to charArrayOf('ほ', 'ぽ'),
        'ぱ' to charArrayOf('は', 'ば'), 'ぴ' to charArrayOf('ひ', 'び'), 'ぷ' to charArrayOf('ふ', 'ぶ'),
        'ぺ' to charArrayOf('へ', 'べ'), 'ぽ' to charArrayOf('ほ', 'ぼ')
    )

    private const val A_ROW_KANA = "あかさたなはまやらわがざだばぱぁゃ"
    private const val I_ROW_KANA = "いきしちにひみりぎじぢびぴぃ"
    private const val U_ROW_KANA = "うくすつぬふむゆるぐずづぶぷぅゅ"
    private const val E_ROW_KANA = "えけせてねへめれげぜでべぺぇ"
    private const val O_ROW_KANA = "おこそとのほもよろごぞどぼぽぉょ"
    private const val O_U_ROW_KANA =
        "おこそとのほもよろごぞどぼぽょぉうくすつぬふむゆるぐずづぶぷゅぅ"

    /**
     * Compiles a phonetic index from parsed `from -> to` rules.
     * Only kana-only `from` keys of length >= 3 are indexed for phonetic matching.
     */
    fun buildIndex(rules: Map<String, String>): PhoneticIndex {
        if (rules.isEmpty()) return PhoneticIndex.EMPTY

        val exactRoot = TrieNode()
        var looseRoot: TrieNode? = null
        var maxLen = 0
        var count = 0

        for ((from, to) in rules) {
            if (to.isEmpty() || from == to) continue
            if (!isAllKana(from)) continue
            val reading = toHiragana(from)
            if (reading.length < MIN_PHONETIC_READING_LEN) continue

            val expandedReading = expandProlongedSoundMarks(reading)
            val targetKanji = extractKanjiSet(to)
            val allowAnyKanji = reading.length >= LONG_READING_FREE_MATCH_LEN ||
                (reading.length >= NON_KANJI_TARGET_FREE_MATCH_LEN && targetKanji.isEmpty())
            val rule = PhoneticRule(
                reading = reading,
                target = to,
                targetKanji = targetKanji,
                allowAnyKanjiHomophone = allowAnyKanji
            )

            insertIntoTrie(exactRoot, reading, rule)
            if (expandedReading != reading) {
                insertIntoTrie(exactRoot, expandedReading, rule)
            }
            if (reading.length > maxLen) maxLen = reading.length
            count++

            // Long-vowel tolerant index for 5+ mora readings (e.g. こくほうれん <-> こくほれん)
            if (reading.length >= LONG_READING_FREE_MATCH_LEN) {
                val collapsed = collapseLongVowels(expandedReading)
                if (collapsed.length >= 4) {
                    val lr = looseRoot ?: TrieNode().also { looseRoot = it }
                    insertIntoTrie(lr, collapsed, rule)
                }
            }
        }

        return if (count == 0) {
            PhoneticIndex.EMPTY
        } else {
            PhoneticIndex(
                exactRoot = exactRoot,
                looseRoot = looseRoot,
                maxReadingLen = maxLen,
                isEmpty = false
            )
        }
    }

    /**
     * Single-pass left-to-right phonetic replacement. Never re-scans emitted replacement text.
     */
    fun applyPhoneticReplacements(text: String, index: PhoneticIndex): String {
        if (text.isEmpty() || index.isEmpty) return text
        val n = text.length
        var out: StringBuilder? = null
        var i = 0

        while (i < n) {
            val ch = text[i]
            if (!isMatchStartChar(ch)) {
                out?.append(ch)
                i++
                continue
            }

            val match = findBestMatchAt(text, i, index)
            if (match != null) {
                val sb = out ?: StringBuilder(n + 16).apply {
                    append(text, 0, i)
                    out = this
                }
                sb.append(match.rule.target)
                i = match.endExclusive
            } else {
                out?.append(ch)
                i++
            }
        }

        return out?.toString() ?: text
    }

    /**
     * Streaming helper: scans `text` from `start` up to `emitLimit` (never crossing `hardEnd`),
     * writing emitted text into `out` and returning the new cursor index consumed from `text`.
     */
    fun applyPhoneticPrefix(
        text: String,
        start: Int,
        emitLimit: Int,
        hardEnd: Int,
        index: PhoneticIndex,
        out: StringBuilder
    ): Int {
        if (start >= emitLimit) return start
        if (index.isEmpty) {
            out.append(text, start, emitLimit)
            return emitLimit
        }
        val sliceEnd = minOf(hardEnd, text.length)
        var i = start
        while (i < emitLimit) {
            val ch = text[i]
            if (!isMatchStartChar(ch)) {
                out.append(ch)
                i++
                continue
            }
            val match = findBestMatchAt(text, i, sliceEnd, index)
            if (match != null) {
                out.append(match.rule.target)
                i = match.endExclusive
            } else {
                out.append(ch)
                i++
            }
        }
        return i
    }

    internal data class SpanMatch(
        val endExclusive: Int,
        val rule: PhoneticRule
    )

    private class SearchState(
        var bestEnd: Int = -1,
        var bestRule: PhoneticRule? = null,
        var statesVisited: Int = 0
    )

    internal fun findBestMatchAt(
        text: String,
        start: Int,
        index: PhoneticIndex
    ): SpanMatch? = findBestMatchAt(text, start, text.length, index)

    internal fun findBestMatchAt(
        text: String,
        start: Int,
        endLimit: Int,
        index: PhoneticIndex
    ): SpanMatch? {
        if (index.isEmpty || start >= endLimit || !isMatchStartChar(text[start])) return null
        val exactState = SearchState()
        dfs(
            text = text,
            start = start,
            pos = start,
            endLimit = endLimit,
            node = index.exactRoot,
            lastKana = '\u0000',
            looseLongVowels = false,
            state = exactState
        )
        val exactRule = exactState.bestRule
        if (exactRule != null && exactState.bestEnd > start) {
            return SpanMatch(exactState.bestEnd, exactRule)
        }

        val looseRoot = index.looseRoot ?: return null
        val looseState = SearchState()
        dfs(
            text = text,
            start = start,
            pos = start,
            endLimit = endLimit,
            node = looseRoot,
            lastKana = '\u0000',
            looseLongVowels = true,
            state = looseState
        )
        val looseRule = looseState.bestRule
        if (looseRule != null && looseState.bestEnd > start) {
            return SpanMatch(looseState.bestEnd, looseRule)
        }
        return null
    }

    private fun dfs(
        text: String,
        start: Int,
        pos: Int,
        endLimit: Int,
        node: TrieNode,
        lastKana: Char,
        looseLongVowels: Boolean,
        state: SearchState
    ) {
        if (pos > start) {
            val rule = node.rule
            if (rule != null && pos > state.bestEnd) {
                if (isMatchAllowed(text, start, pos, rule)) {
                    state.bestEnd = pos
                    state.bestRule = rule
                }
            }
        }

        if (pos >= endLimit || pos - start >= MAX_SPAN_CHARS) return
        if (state.statesVisited >= MAX_DFS_STATES_PER_POS) return
        if (node.children == null) return

        val ch = text[pos]
        if (isKanaChar(ch)) {
            val hira = toHiraganaChar(ch)
            if (looseLongVowels && (hira == 'ー' || (hira == 'う' && lastKana != '\u0000' && O_U_ROW_KANA.indexOf(lastKana) >= 0))) {
                state.statesVisited++
                dfs(text, start, pos + 1, endLimit, node, lastKana, true, state)
                return
            }
            val next = node.getChild(hira) ?: return
            state.statesVisited++
            dfs(text, start, pos + 1, endLimit, next, hira, looseLongVowels, state)
            return
        }

        if (isDigitChar(ch)) {
            var numEnd = pos
            var num = 0
            while (numEnd < endLimit && numEnd - pos < 4 && isDigitChar(text[numEnd])) {
                num = num * 10 + digitToInt(text[numEnd])
                numEnd++
            }
            // Time equivalence: `30分` / `３０分` also reads `はん` (e.g. `10時30分` <-> `じゅうじはん`)
            if (num == 30 && numEnd < endLimit && text[numEnd] == '分') {
                val hanNode = advanceTrie(node, "はん")
                if (hanNode != null) {
                    state.statesVisited++
                    dfs(text, start, numEnd + 1, endLimit, hanNode, 'ん', looseLongVowels, state)
                }
            }
            for (rawNumReading in numberToJapaneseReadings(num)) {
                if (state.statesVisited >= MAX_DFS_STATES_PER_POS) return
                val reading = if (looseLongVowels) collapseLongVowels(rawNumReading) else rawNumReading
                if (reading.isEmpty()) continue
                val nextNode = advanceTrie(node, reading)
                if (nextNode != null) {
                    state.statesVisited++
                    dfs(text, start, numEnd, endLimit, nextNode, reading.last(), looseLongVowels, state)
                }
            }
            return
        }

        if (!isKanji(ch)) return

        // Time equivalence: `三十分` also reads `はん` (e.g. `十時三十分` <-> `じゅうじはん`)
        if (ch == '三' && pos + 2 < endLimit && text[pos + 1] == '十' && text[pos + 2] == '分') {
            val hanNode = advanceTrie(node, "はん")
            if (hanNode != null) {
                state.statesVisited++
                dfs(text, start, pos + 3, endLimit, hanNode, 'ん', looseLongVowels, state)
            }
        }

        val readings = getKanjiReadings()[ch] ?: return
        val allowRendaku = pos > start

        for (rawReading in readings) {
            if (state.statesVisited >= MAX_DFS_STATES_PER_POS) return
            val reading = if (looseLongVowels) collapseLongVowels(rawReading) else rawReading
            if (reading.isEmpty()) continue

            // 1. Direct reading
            val directNode = advanceTrie(node, reading)
            if (directNode != null) {
                state.statesVisited++
                dfs(text, start, pos + 1, endLimit, directNode, reading.last(), looseLongVowels, state)
            }

            // 2. Compound rendaku (voiced/unvoiced first syllable of non-initial kanji)
            if (allowRendaku) {
                val alts = RENDAKU_MAP[reading[0]]
                if (alts != null) {
                    for (altFirst in alts) {
                        val firstChild = node.getChild(altFirst) ?: continue
                        val altNode = advanceTrie(firstChild, reading, 1)
                        if (altNode != null) {
                            state.statesVisited++
                            val endChar = if (reading.length == 1) altFirst else reading.last()
                            dfs(text, start, pos + 1, endLimit, altNode, endChar, looseLongVowels, state)
                        }
                    }
                }
            }

            // 3. Sokuon assimilation (e.g. く/つ/き/ち -> っ before following consonant in compounds)
            if (reading.length >= 2) {
                val tail = reading.last()
                if (tail == 'く' || tail == 'つ' || tail == 'き' || tail == 'ち') {
                    val prefixNode = advanceTrie(node, reading, 0, reading.length - 1)
                    val sokuonNode = prefixNode?.getChild('っ')
                    if (sokuonNode != null) {
                        state.statesVisited++
                        dfs(text, start, pos + 1, endLimit, sokuonNode, 'っ', looseLongVowels, state)
                    }
                }
            }
        }
    }

    private fun isMatchAllowed(text: String, start: Int, end: Int, rule: PhoneticRule): Boolean {
        val spanLen = end - start
        // Allow already-canonical spans (e.g. `ライフケア`) to match as a longest-match shield
        // so shorter prefix rules (e.g. `ライフ=>LIFE`) cannot corrupt them in unified scanning.
        if (spanLen == rule.target.length && text.regionMatches(start, rule.target, 0, spanLen)) {
            return true
        }

        // Prevent short all-Katakana spans (<= 4 chars, e.g. `ライフ`) from chopping the inside of
        // a longer Katakana compound word (`ライフケア`, `ライフスタイル`, `マイライフ`).
        if (spanLen <= 4 && isAllKatakanaSlice(text, start, end)) {
            val prevIsKata = start > 0 && isKatakanaChar(text[start - 1])
            val nextIsKata = end < text.length && isKatakanaChar(text[end])
            if (prevIsKata || nextIsKata) {
                return false
            }
        }

        var hasKanjiOrDigit = false
        var sharesKanjiWithTarget = false
        for (idx in start until end) {
            val c = text[idx]
            if (isKanji(c)) {
                hasKanjiOrDigit = true
                if (c in rule.targetKanji) {
                    sharesKanjiWithTarget = true
                }
            } else if (isDigitChar(c)) {
                hasKanjiOrDigit = true
            }
        }

        // All-kana spans (e.g. Katakana variant of a Hiragana rule) are always safe to normalize
        if (!hasKanjiOrDigit) return true

        // Long readings (5+ hiragana) or 4+ non-kanji targets match any homophone kanji/numeric spelling
        if (rule.allowAnyKanjiHomophone) return true

        // Short/medium kanji-target readings (3..4 hiragana) require at least one shared kanji
        // with the target so unrelated common homophones (以上 vs 移乗, 正式 vs 清拭) stay protected.
        return sharesKanjiWithTarget
    }

    private fun isKatakanaChar(c: Char): Boolean {
        return (c in '\u30A1'..'\u30F6') || c == 'ー'
    }

    private fun isAllKatakanaSlice(text: String, start: Int, end: Int): Boolean {
        if (start >= end) return false
        for (idx in start until end) {
            if (!isKatakanaChar(text[idx])) return false
        }
        return true
    }

    internal fun numberToJapaneseReadings(n: Int): List<String> {
        if (n < 0 || n > 9999) return emptyList()
        return when (n) {
            0 -> listOf("ぜろ", "れい", "まる")
            1 -> listOf("いち", "いっ")
            2 -> listOf("に")
            3 -> listOf("さん")
            4 -> listOf("よん", "し", "よ")
            5 -> listOf("ご")
            6 -> listOf("ろく", "ろっ")
            7 -> listOf("なな", "しち")
            8 -> listOf("はち", "はっ")
            9 -> listOf("きゅう", "く")
            10 -> listOf("じゅう", "じゅっ", "じっ", "とお")
            else -> buildCompoundNumberReadings(n)
        }
    }

    private fun buildCompoundNumberReadings(n: Int): List<String> {
        val result = ArrayList<String>(4)
        val thousands = n / 1000
        val hundreds = (n % 1000) / 100
        val tens = (n % 100) / 10
        val ones = n % 10

        val prefix = StringBuilder()
        if (thousands > 0) {
            prefix.append(
                when (thousands) {
                    1 -> "せん"
                    3 -> "さんぜん"
                    8 -> "はっせん"
                    else -> baseDigitSingle(thousands) + "せん"
                }
            )
        }
        if (hundreds > 0) {
            prefix.append(
                when (hundreds) {
                    1 -> "ひゃく"
                    3 -> "さんびゃく"
                    6 -> "ろっぴゃく"
                    8 -> "はっぴゃく"
                    else -> baseDigitSingle(hundreds) + "ひゃく"
                }
            )
        }

        val tensPrefix = when (tens) {
            0 -> ""
            1 -> "じゅう"
            else -> baseDigitSingle(tens) + "じゅう"
        }

        if (ones == 0) {
            if (tens > 0) {
                val base = prefix.toString() + tensPrefix
                result.add(base)
                // Sokuon forms for minute counters like 20分/30分/40分 (にじゅっぷん/さんじゅっぷん)
                val stem = if (tens == 1) prefix.toString() else prefix.toString() + baseDigitSingle(tens)
                result.add(stem + "じゅっ")
                result.add(stem + "じっ")
            } else {
                result.add(prefix.toString())
            }
            return result
        }

        val baseBeforeOnes = prefix.toString() + tensPrefix
        val onesReadings = when (ones) {
            1 -> listOf("いち", "いっ")
            4 -> listOf("よん", "し", "よ")
            6 -> listOf("ろく", "ろっ")
            7 -> listOf("なな", "しち")
            8 -> listOf("はち", "はっ")
            9 -> listOf("きゅう", "く")
            else -> listOf(baseDigitSingle(ones))
        }
        for (o in onesReadings) {
            result.add(baseBeforeOnes + o)
        }
        return result
    }

    private fun baseDigitSingle(d: Int): String = when (d) {
        1 -> "いち"
        2 -> "に"
        3 -> "さん"
        4 -> "よん"
        5 -> "ご"
        6 -> "ろく"
        7 -> "なな"
        8 -> "はち"
        9 -> "きゅう"
        else -> ""
    }

    private fun insertIntoTrie(root: TrieNode, key: String, rule: PhoneticRule) {
        var cur = root
        for (c in key) {
            cur = cur.getOrCreateChild(c)
        }
        cur.rule = rule
    }

    private fun advanceTrie(
        startNode: TrieNode,
        s: String,
        fromIndex: Int = 0,
        endIndex: Int = s.length
    ): TrieNode? {
        var cur: TrieNode? = startNode
        for (i in fromIndex until endIndex) {
            cur = cur?.getChild(s[i]) ?: return null
        }
        return cur
    }

    private fun parseKanjiReadings(stream: InputStream): Map<Char, Array<String>> {
        val map = HashMap<Char, Array<String>>(8192)
        BufferedReader(InputStreamReader(stream, StandardCharsets.UTF_8)).use { reader ->
            var line: String?
            while (reader.readLine().also { line = it } != null) {
                val l = line ?: continue
                if (l.isEmpty() || l[0] == '#') continue
                val tab = l.indexOf('\t')
                if (tab != 1 || tab + 1 >= l.length) continue
                val ch = l[0]
                val readings = l.substring(tab + 1).split(' ').filter { it.isNotEmpty() }.toTypedArray()
                if (readings.isNotEmpty()) {
                    map[ch] = readings
                }
            }
        }
        return map
    }

    internal fun expandProlongedSoundMarks(hiragana: String): String {
        if ('ー' !in hiragana) return hiragana
        val sb = StringBuilder(hiragana.length)
        var prev = '\u0000'
        for (c in hiragana) {
            if (c == 'ー' && prev != '\u0000') {
                val expanded = when {
                    O_ROW_KANA.indexOf(prev) >= 0 -> 'う'
                    U_ROW_KANA.indexOf(prev) >= 0 -> 'う'
                    E_ROW_KANA.indexOf(prev) >= 0 -> 'い'
                    I_ROW_KANA.indexOf(prev) >= 0 -> 'い'
                    A_ROW_KANA.indexOf(prev) >= 0 -> 'あ'
                    else -> c
                }
                sb.append(expanded)
                prev = expanded
            } else {
                sb.append(c)
                prev = c
            }
        }
        return sb.toString()
    }

    internal fun collapseLongVowels(hiragana: String): String {
        val sb = StringBuilder(hiragana.length)
        var prev = '\u0000'
        for (c in hiragana) {
            if (c == 'ー') continue
            if (c == 'う' && prev != '\u0000' && O_U_ROW_KANA.indexOf(prev) >= 0) {
                continue
            }
            sb.append(c)
            prev = c
        }
        return sb.toString()
    }

    internal fun toHiragana(text: String): String {
        val sb = StringBuilder(text.length)
        for (c in text) {
            sb.append(toHiraganaChar(c))
        }
        return sb.toString()
    }

    private fun toHiraganaChar(c: Char): Char {
        return if (c in '\u30A1'..'\u30F6') (c.code - 0x60).toChar() else c
    }

    internal fun isAllKana(text: String): Boolean {
        if (text.isEmpty()) return false
        for (c in text) {
            if (!isKanaChar(c)) return false
        }
        return true
    }

    private fun isMatchStartChar(c: Char): Boolean {
        return isKanji(c) || isKanaChar(c) || isDigitChar(c)
    }

    private fun isKanaChar(c: Char): Boolean {
        return (c in '\u3041'..'\u3096') || (c in '\u30A1'..'\u30F6') || c == 'ー'
    }

    private fun isKanji(c: Char): Boolean {
        return (c in '\u4E00'..'\u9FFF') || (c in '\u3400'..'\u4DBF') || c == '々'
    }

    private fun isDigitChar(c: Char): Boolean {
        return (c in '0'..'9') || (c in '０'..'９')
    }

    private fun digitToInt(c: Char): Int {
        return if (c in '0'..'9') c - '0' else c - '０'
    }

    private fun extractKanjiSet(text: String): Set<Char> {
        val set = HashSet<Char>()
        for (c in text) {
            if (isKanji(c)) set.add(c)
        }
        return set
    }
}
