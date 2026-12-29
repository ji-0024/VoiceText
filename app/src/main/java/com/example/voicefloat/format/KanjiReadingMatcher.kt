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
 * - Canonical long-vowel normalization (`とーかい` <-> `とうかい` <-> `とおかい`, `せーきゅー` <-> `せいきゅう`)
 *   runs for ALL readings >= 3 without collapsing into short-vowel words (`とかい`).
 * - User-registered 3..4 char kana rules are prioritized for homophone kanji spans, while protecting
 *   a curated list of high-frequency everyday Japanese words (`以上`, `正式`, `解除`, `帰宅`, etc.)
 *   when the span shares no Kanji with the target.
 * - Long proper-noun rules (reading length >= 5) also support long-vowel-collapsed matching and
 *   unambiguous 1-mora fuzzy matching (voicing confusion / 1-kana substitution) in < 0.1ms offline.
 */
object KanjiReadingMatcher {

    private const val ASSET_NAME = "kanji_readings.tsv"
    private const val RESOURCE_PATH = "/kanji_readings.tsv"
    private const val MIN_PHONETIC_READING_LEN = 3
    private const val LONG_READING_FREE_MATCH_LEN = 5
    private const val NON_KANJI_TARGET_FREE_MATCH_LEN = 4
    private const val MAX_DFS_STATES_PER_POS = 512
    private const val MAX_FUZZY_DFS_STATES_PER_POS = 256
    private const val MAX_SPAN_CHARS = 24

    // High-frequency everyday Japanese words protected from 3..4 char kanji-target phonetic
    // replacement (when sharing 0 kanji with the target) and from 1-mora fuzzy replacement.
    // Users who want to override one of these explicitly can still register the literal kanji rule.
    private val COMMON_WORD_PROTECT_SET: Set<String> = setOf(
        "以上", "以下", "以外", "以後", "以前", "異常", "正式", "解除", "帰宅", "外出",
        "開始", "終了", "確認", "連絡", "対応", "利用", "予定", "時間", "場所", "状態",
        "内容", "方法", "場合", "必要", "可能", "問題", "結果", "理由", "意味", "説明",
        "変更", "追加", "削除", "保存", "設定", "入力", "出力", "送信", "受信", "登録",
        "完了", "中止", "普通", "一般", "全部", "合計", "最初", "最後", "今回", "次回",
        "前回", "昨日", "今日", "明日", "午前", "午後", "現在", "最近", "今後", "自然",
        "当然", "本当", "実際", "直接", "同時", "会社", "仕事", "電話", "部屋", "病院",
        "施設", "家族", "本人", "担当", "職員", "先生", "移動", "介護", "看護", "医療",
        "支援", "相談", "訪問", "記録", "報告", "計画", "実施", "評価", "改善", "準備",
        "整理", "注意", "安全", "安心", "健康", "食事", "入浴", "排泄", "服薬", "睡眠",
        "運動", "案内", "受付", "会計", "支払", "請求", "契約", "更新", "申請", "承認",
        "許可", "禁止", "対象", "目的", "条件", "基準", "金額", "人数", "回数", "期間",
        "期限", "日時", "天気", "体温", "血圧", "体重", "薬局", "医師", "砂糖", "都会",
        "紹介", "詳細", "症状", "障害", "生活", "成長", "成功", "製品", "清掃", "清潔",
        "精神", "正常", "絶対", "全体", "全国", "全員", "専門", "選択", "洗濯", "先月",
        "先週", "先日", "情報", "交換"
    )

    private val COMMON_KANJI_SUFFIXES: Set<Char> = setOf(
        '様', '氏', '殿', '君', '宛', '宅', '家', '側', '内', '外', '中', '前', '後',
        '用', '行', '発', '着', '便', '号', '等', '的', '化', '性', '支', '会'
    )

    private val SMALL_LARGE_KANA_MAP: Map<Char, Char> = mapOf(
        'ゃ' to 'や', 'や' to 'ゃ',
        'ゅ' to 'ゆ', 'ゆ' to 'ゅ',
        'ょ' to 'よ', 'よ' to 'ょ',
        'っ' to 'つ', 'つ' to 'っ',
        'ぁ' to 'あ', 'あ' to 'ぁ',
        'ぃ' to 'い', 'い' to 'ぃ',
        'ぅ' to 'う', 'う' to 'ぅ',
        'ぇ' to 'え', 'え' to 'ぇ',
        'ぉ' to 'お', 'お' to 'ぉ'
    )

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
        val normLongRoot: TrieNode?,
        val looseRoot: TrieNode?,
        val canonicalTargets: Set<String>,
        val maxReadingLen: Int,
        val isEmpty: Boolean
    ) {
        val maxSourceChars: Int
            get() = if (isEmpty) 0 else minOf(MAX_SPAN_CHARS, maxReadingLen + 2)

        companion object {
            val EMPTY = PhoneticIndex(TrieNode(), null, null, emptySet(), 0, true)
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
        val normLongRoot = TrieNode()
        var looseRoot: TrieNode? = null
        val canonicalTargets = HashSet<String>(rules.size)
        var maxLen = 0
        var count = 0

        for ((from, to) in rules) {
            if (to.isNotEmpty()) canonicalTargets.add(to)
            if (to.isEmpty() || from == to) continue
            if (!isAllKana(from)) continue
            val reading = toHiragana(from)
            if (reading.length < MIN_PHONETIC_READING_LEN) continue

            val expandedReading = expandProlongedSoundMarks(reading)
            val normLongReading = normalizeLongVowels(reading)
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
            insertIntoTrie(normLongRoot, normLongReading, rule)
            if (reading.length > maxLen) maxLen = reading.length
            count++

            // Long-vowel collapsed index for 5+ mora readings (e.g. こくほうれん <-> こくほれん)
            // Also powers unambiguous 1-mora fuzzy matching for 5+ mora proper nouns.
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
                normLongRoot = normLongRoot,
                looseRoot = looseRoot,
                canonicalTargets = canonicalTargets,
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
        var bestScore: Int = Int.MIN_VALUE,
        var bestRule: PhoneticRule? = null,
        var statesVisited: Int = 0
    )

    private enum class MatchMode {
        EXACT,
        NORM_LONG,
        LOOSE_COLLAPSED
    }

    private class FuzzySearchState(
        var bestEnd: Int = -1,
        var bestRule: PhoneticRule? = null,
        var ambiguous: Boolean = false,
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

        // Pass 1: Exact phonetic match
        val exactState = SearchState()
        dfs(
            text = text,
            start = start,
            pos = start,
            endLimit = endLimit,
            node = index.exactRoot,
            lastKana = '\u0000',
            mode = MatchMode.EXACT,
            state = exactState
        )
        val exactRule = exactState.bestRule
        if (exactRule != null && exactState.bestEnd > start) {
            return SpanMatch(exactState.bestEnd, exactRule)
        }

        // Pass 2: Canonical long-vowel match (all lengths >= 3; e.g. `とーかい` <-> `とうかい` <-> `とおかい`,
        // `せーきゅー` <-> `せいきゅう`, without falsely collapsing into short-vowel words like `都会`)
        val normRoot = index.normLongRoot
        if (normRoot != null) {
            val normState = SearchState()
            dfs(
                text = text,
                start = start,
                pos = start,
                endLimit = endLimit,
                node = normRoot,
                lastKana = '\u0000',
                mode = MatchMode.NORM_LONG,
                state = normState
            )
            val normRule = normState.bestRule
            if (normRule != null && normState.bestEnd > start) {
                return SpanMatch(normState.bestEnd, normRule)
            }
        }

        // Pass 3: Long-vowel collapsed match for 5+ mora rules (e.g. `こくほれん` <-> `こくほうれん`)
        val looseRoot = index.looseRoot ?: return null
        val looseState = SearchState()
        dfs(
            text = text,
            start = start,
            pos = start,
            endLimit = endLimit,
            node = looseRoot,
            lastKana = '\u0000',
            mode = MatchMode.LOOSE_COLLAPSED,
            state = looseState
        )
        val looseRule = looseState.bestRule
        if (looseRule != null && looseState.bestEnd > start) {
            return SpanMatch(looseState.bestEnd, looseRule)
        }

        // Pass 4: Unambiguous 1-mora fuzzy match (voicing confusion / 1-kana substitution)
        // for 5+ mora proper nouns starting with Kanji or Katakana.
        val firstCh = text[start]
        if (isKanji(firstCh) || isKatakanaChar(firstCh)) {
            val fuzzyState = FuzzySearchState()
            dfsFuzzy(
                text = text,
                start = start,
                pos = start,
                endLimit = endLimit,
                node = looseRoot,
                trieDepth = 0,
                lastKana = '\u0000',
                editsUsed = 0,
                index = index,
                state = fuzzyState
            )
            val fuzzyRule = fuzzyState.bestRule
            if (fuzzyRule != null && !fuzzyState.ambiguous && fuzzyState.bestEnd > start) {
                return SpanMatch(fuzzyState.bestEnd, fuzzyRule)
            }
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
        mode: MatchMode,
        state: SearchState
    ) {
        if (pos > start && text[pos - 1] != ' ' && text[pos - 1] != '　') {
            val rule = node.rule
            if (rule != null && pos >= state.bestEnd && isMatchAllowed(text, start, pos, rule)) {
                val score = scoreMatch(text, start, pos, rule)
                if (pos > state.bestEnd || score > state.bestScore) {
                    state.bestEnd = pos
                    state.bestScore = score
                    state.bestRule = rule
                }
            }
        }

        if (pos >= endLimit || pos - start >= MAX_SPAN_CHARS) return
        if (state.statesVisited >= MAX_DFS_STATES_PER_POS) return
        if (node.children == null) return

        val ch = text[pos]
        // Allow a single space between surname and given name (e.g. `田中 良久` matching `たなかよしひさ`)
        if (pos > start && (ch == ' ' || ch == '　') && text[pos - 1] != ' ' && text[pos - 1] != '　') {
            state.statesVisited++
            dfs(text, start, pos + 1, endLimit, node, lastKana, mode, state)
            return
        }
        if (isKanaChar(ch)) {
            val hira = toHiraganaChar(ch)
            when (mode) {
                MatchMode.LOOSE_COLLAPSED -> {
                    if (hira == 'ー' || (hira == 'う' && lastKana != '\u0000' && O_U_ROW_KANA.indexOf(lastKana) >= 0)) {
                        state.statesVisited++
                        dfs(text, start, pos + 1, endLimit, node, lastKana, mode, state)
                        return
                    }
                    val next = node.getChild(hira) ?: return
                    state.statesVisited++
                    dfs(text, start, pos + 1, endLimit, next, hira, mode, state)
                }

                MatchMode.NORM_LONG -> {
                    val normCh = if (isLongVowelContinuation(lastKana, hira)) 'ー' else hira
                    val next = node.getChild(normCh) ?: return
                    state.statesVisited++
                    dfs(text, start, pos + 1, endLimit, next, normCh, mode, state)
                }

                MatchMode.EXACT -> {
                    val next = node.getChild(hira) ?: return
                    state.statesVisited++
                    dfs(text, start, pos + 1, endLimit, next, hira, mode, state)
                }
            }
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
                    dfs(text, start, numEnd + 1, endLimit, hanNode, 'ん', mode, state)
                }
            }
            for (rawNumReading in numberToJapaneseReadings(num)) {
                if (state.statesVisited >= MAX_DFS_STATES_PER_POS) return
                val (reading, endKana) = transformReadingForMode(rawNumReading, lastKana, mode)
                if (reading.isEmpty()) continue
                val nextNode = advanceTrie(node, reading)
                if (nextNode != null) {
                    state.statesVisited++
                    dfs(text, start, numEnd, endLimit, nextNode, endKana, mode, state)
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
                dfs(text, start, pos + 3, endLimit, hanNode, 'ん', mode, state)
            }
        }

        val readings = getKanjiReadings()[ch] ?: return
        val allowRendaku = pos > start

        for (rawReading in readings) {
            if (state.statesVisited >= MAX_DFS_STATES_PER_POS) return
            val (reading, endKana) = transformReadingForMode(rawReading, lastKana, mode)
            if (reading.isEmpty()) continue

            // 1. Direct reading
            val directNode = advanceTrie(node, reading)
            if (directNode != null) {
                state.statesVisited++
                dfs(text, start, pos + 1, endLimit, directNode, endKana, mode, state)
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
                            val nextEndKana = if (reading.length == 1) altFirst else endKana
                            dfs(text, start, pos + 1, endLimit, altNode, nextEndKana, mode, state)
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
                        dfs(text, start, pos + 1, endLimit, sokuonNode, 'っ', mode, state)
                    }
                }
            }
        }
    }

    private fun transformReadingForMode(
        rawReading: String,
        lastKana: Char,
        mode: MatchMode
    ): Pair<String, Char> {
        return when (mode) {
            MatchMode.EXACT -> {
                if (rawReading.isEmpty()) "" to lastKana else rawReading to rawReading.last()
            }

            MatchMode.NORM_LONG -> normalizeLongVowelsWithPrev(rawReading, lastKana)
            MatchMode.LOOSE_COLLAPSED -> {
                val c = collapseLongVowels(rawReading)
                if (c.isEmpty()) "" to lastKana else c to c.last()
            }
        }
    }

    private fun dfsFuzzy(
        text: String,
        start: Int,
        pos: Int,
        endLimit: Int,
        node: TrieNode,
        trieDepth: Int,
        lastKana: Char,
        editsUsed: Int,
        index: PhoneticIndex,
        state: FuzzySearchState
    ) {
        if (pos > start && text[pos - 1] != ' ' && text[pos - 1] != '　') {
            val rule = node.rule
            if (rule != null && isFuzzyMatchAllowed(text, start, pos, rule, index)) {
                if (pos > state.bestEnd) {
                    state.bestEnd = pos
                    state.bestRule = rule
                    state.ambiguous = false
                } else if (pos == state.bestEnd && state.bestRule?.target != rule.target) {
                    state.ambiguous = true
                }
            }
        }

        if (pos >= endLimit || pos - start >= MAX_SPAN_CHARS) return
        if (state.statesVisited >= MAX_FUZZY_DFS_STATES_PER_POS) return
        if (node.children == null) return

        val ch = text[pos]
        if (pos > start && (ch == ' ' || ch == '　') && text[pos - 1] != ' ' && text[pos - 1] != '　') {
            state.statesVisited++
            dfsFuzzy(text, start, pos + 1, endLimit, node, trieDepth, lastKana, editsUsed, index, state)
            return
        }

        if (isKanaChar(ch)) {
            val hira = toHiraganaChar(ch)
            if (hira == 'ー' || (hira == 'う' && lastKana != '\u0000' && O_U_ROW_KANA.indexOf(lastKana) >= 0)) {
                state.statesVisited++
                dfsFuzzy(text, start, pos + 1, endLimit, node, trieDepth, lastKana, editsUsed, index, state)
                return
            }
            advanceReadingFuzzy(
                startNode = node,
                reading = hira.toString(),
                rIdx = 0,
                depth = trieDepth,
                editsUsed = editsUsed,
                state = state
            ) { nextNode, nextDepth, nextEdits ->
                dfsFuzzy(text, start, pos + 1, endLimit, nextNode, nextDepth, hira, nextEdits, index, state)
            }
            return
        }

        if (!isKanji(ch)) return

        val readings = getKanjiReadings()[ch] ?: return
        val allowRendaku = pos > start
        for (rawReading in readings) {
            if (state.statesVisited >= MAX_FUZZY_DFS_STATES_PER_POS) return
            val collapsed = collapseLongVowels(rawReading)
            if (collapsed.isEmpty()) continue

            advanceReadingFuzzy(
                startNode = node,
                reading = collapsed,
                rIdx = 0,
                depth = trieDepth,
                editsUsed = editsUsed,
                state = state
            ) { nextNode, nextDepth, nextEdits ->
                dfsFuzzy(text, start, pos + 1, endLimit, nextNode, nextDepth, collapsed.last(), nextEdits, index, state)
            }

            // Free compound rendaku for non-initial kanji (so rendaku doesn't consume the 1-mora fuzzy budget)
            if (allowRendaku) {
                val alts = RENDAKU_MAP[collapsed[0]]
                if (alts != null) {
                    for (altFirst in alts) {
                        val firstChild = node.getChild(altFirst) ?: continue
                        advanceReadingFuzzy(
                            startNode = firstChild,
                            reading = collapsed,
                            rIdx = 1,
                            depth = trieDepth + 1,
                            editsUsed = editsUsed,
                            state = state
                        ) { nextNode, nextDepth, nextEdits ->
                            val endChar = if (collapsed.length == 1) altFirst else collapsed.last()
                            dfsFuzzy(text, start, pos + 1, endLimit, nextNode, nextDepth, endChar, nextEdits, index, state)
                        }
                    }
                }
            }
        }
    }

    private fun advanceReadingFuzzy(
        startNode: TrieNode,
        reading: String,
        rIdx: Int,
        depth: Int,
        editsUsed: Int,
        state: FuzzySearchState,
        onReached: (TrieNode, Int, Int) -> Unit
    ) {
        if (state.statesVisited >= MAX_FUZZY_DFS_STATES_PER_POS) return
        if (rIdx >= reading.length) {
            state.statesVisited++
            onReached(startNode, depth, editsUsed)
            return
        }
        val children = startNode.children ?: return
        val c = reading[rIdx]

        // 1. Exact character (cost 0)
        val exactChild = children[c]
        if (exactChild != null) {
            advanceReadingFuzzy(exactChild, reading, rIdx + 1, depth + 1, editsUsed, state, onReached)
        }

        if (editsUsed >= 1) return

        // 2. Voicing confusion (including depth 0, e.g. 情報会 `じ` <-> `し`, 消防会 `ぼ` <-> `ほ`)
        val voicingAlts = RENDAKU_MAP[c]
        if (voicingAlts != null) {
            for (alt in voicingAlts) {
                val altChild = children[alt] ?: continue
                advanceReadingFuzzy(altChild, reading, rIdx + 1, depth + 1, 1, state, onReached)
            }
        }

        // 3. Small/large kana confusion (e.g. ゃ <-> や, っ <-> つ)
        val sizeAlt = SMALL_LARGE_KANA_MAP[c]
        if (sizeAlt != null) {
            val sizeChild = children[sizeAlt]
            if (sizeChild != null) {
                advanceReadingFuzzy(sizeChild, reading, rIdx + 1, depth + 1, 1, state, onReached)
            }
        }

        // 4. Single-mora substitution at depth >= 1 (e.g. 商工会 `こ` <-> `ほ`, 高彦 `こ` <-> `ろ`)
        if (depth >= 1) {
            for ((childCh, childNode) in children) {
                if (state.statesVisited >= MAX_FUZZY_DFS_STATES_PER_POS) return
                if (childCh == c) continue
                if (voicingAlts != null && childCh in voicingAlts) continue
                if (childCh == sizeAlt) continue
                advanceReadingFuzzy(childNode, reading, rIdx + 1, depth + 1, 1, state, onReached)
            }
        }
    }

    private fun isFuzzyMatchAllowed(
        text: String,
        start: Int,
        end: Int,
        rule: PhoneticRule,
        index: PhoneticIndex
    ): Boolean {
        val spanLen = end - start
        if (spanLen < 3) return false
        if (rule.reading.length < LONG_READING_FREE_MATCH_LEN) return false
        // Require collapsed reading >= 5 morae so 4-mora words like `よかいご` never fuzzy-mutate everyday text
        if (collapseLongVowels(expandProlongedSoundMarks(rule.reading)).length < LONG_READING_FREE_MATCH_LEN) {
            return false
        }

        val span = text.substring(start, end)
        // Never fuzzy-mutate a span that is ALREADY a registered dictionary target or a common everyday word
        if (span in index.canonicalTargets) return false
        if (span in COMMON_WORD_PROTECT_SET) return false

        // Never start a fuzzy Kanji span in the middle of a longer Kanji compound
        if (isKanji(text[start]) && start > 0 && isKanji(text[start - 1])) return false

        var kanjiCount = 0
        var sharedKanjiCount = 0
        var katakanaCount = 0
        for (idx in start until end) {
            val c = text[idx]
            when {
                isKanji(c) -> {
                    kanjiCount++
                    if (c in rule.targetKanji) sharedKanjiCount++
                }
                isKatakanaChar(c) -> katakanaCount++
                c == ' ' || c == '　' -> Unit
                // ZERO Hiragana/particles allowed in fuzzy spans (prevents `世話に` -> `要介護`)
                else -> return false
            }
        }

        if (kanjiCount > 0) {
            // Kanji fuzzy spans MUST have >= 3 Kanji and share at least 1 Kanji with the target
            // (e.g. 商工館/情報館/消防館 -> 松保館 shares 館; 山田高彦 -> 山田貴裕 shares 山,田)
            if (kanjiCount < 3 || sharedKanjiCount < 1) return false
            return true
        }

        // Pure Katakana fuzzy spans require >= 5 Katakana chars and word boundaries
        if (katakanaCount < 5) return false
        val prevIsKata = start > 0 && isKatakanaChar(text[start - 1])
        val nextIsKata = end < text.length && isKatakanaChar(text[end])
        return !prevIsKata && !nextIsKata
    }

    private fun scoreMatch(text: String, start: Int, end: Int, rule: PhoneticRule): Int {
        val spanLen = end - start
        if (spanLen == rule.target.length && text.regionMatches(start, rule.target, 0, spanLen)) {
            return 10_000 + rule.reading.length * 10
        }
        var sharedKanji = 0
        for (idx in start until end) {
            if (text[idx] in rule.targetKanji) sharedKanji++
        }
        return sharedKanji * 100 + rule.reading.length * 10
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

        var kanjiCount = 0
        var digitCount = 0
        var hiraganaCount = 0
        var sharedKanjiCount = 0
        var hasInternalHiragana = false
        var seenKanji = false
        var seenHiraganaAfterKanji = false
        for (idx in start until end) {
            val c = text[idx]
            when {
                isKanji(c) -> {
                    kanjiCount++
                    seenKanji = true
                    if (seenHiraganaAfterKanji) hasInternalHiragana = true
                    if (c in rule.targetKanji) sharedKanjiCount++
                }
                isDigitChar(c) -> digitCount++
                c in '\u3041'..'\u3096' -> {
                    hiraganaCount++
                    if (seenKanji) seenHiraganaAfterKanji = true
                }
            }
        }

        val hasKanjiOrDigit = kanjiCount > 0 || digitCount > 0
        // All-kana spans (e.g. Katakana/Hiragana variant of a kana rule) are always safe to normalize
        if (!hasKanjiOrDigit) return true

        // Numeric/time spans (e.g. `10時30分`, `10時半` -> `10:30`)
        if (digitCount > 0) {
            return rule.allowAnyKanjiHomophone || sharedKanjiCount > 0
        }

        val span = text.substring(start, end)
        // Always protect high-frequency everyday Japanese words (`日時`, `正式`, `以上`, `帰宅` etc.)
        // from phonetic replacement whenever `span != rule.target` (already handled at top).
        if (span in COMMON_WORD_PROTECT_SET) {
            return false
        }

        val targetHasHiragana = rule.target.any { it in '\u3041'..'\u3096' }
        // Guard against mixed Kanji+Hiragana spans eating particles or okurigana
        // (`日は`, `日の`, `認くだ`, `世話に`, `良い日`, `少し休`) when targeting a Kanji word:
        if (hiraganaCount > 0 && !targetHasHiragana) {
            // Never allow 1-Kanji + Hiragana (`日は`, `日の`, `認くだ`) or internal okurigana (`良い日`, `少し休`)
            if (kanjiCount < 2 || hasInternalHiragana) return false
            // Never allow trailing 1-char Hiragana particle (`世話に`, `会議は`, `予定を`)
            if (hiraganaCount == 1 && text[end - 1] in '\u3041'..'\u3096') return false
        }

        // Guard against chopping the middle of an existing Kanji compound (`本日`->`日`, `確認`->`認`, `午前中`->`前中`):
        if (start > 0 && isKanji(text[start]) && isKanji(text[start - 1])) {
            // Only allow if it's a substantial 3+ Kanji proper noun sharing Kanji (e.g. `株式会社山河商事`)
            if (kanjiCount < 3 || sharedKanjiCount < 1) return false
        }
        if (end < text.length && isKanji(text[end - 1]) && isKanji(text[end])) {
            val nextCh = text[end]
            val isCommonSuffix = nextCh in COMMON_KANJI_SUFFIXES
            if (!isCommonSuffix && sharedKanjiCount == 0 && kanjiCount <= 2) {
                return false
            }
        }

        // 2-Kanji (or 1-Kanji) spans targeting Kanji are the highest false-positive zone because
        // everyday Japanese 2-Kanji jukugo have dozens of Mozc nanori reading combinations.
        // Require at least 1 shared Kanji (e.g. `巨宅`->`居宅`, `大田`->`太田`, `誤塩`->`誤嚥`),
        // while still allowing non-Kanji targets (`東海`->`トーカイ`, `公開`->`コーカイ`) and
        // 4+ char mixed proper nouns with 2+ trailing kana (`勝歩かん`->`松保館`).
        if (kanjiCount <= 2 && hiraganaCount < 2 && rule.targetKanji.isNotEmpty()) {
            return sharedKanjiCount > 0
        }

        // 3+ Kanji spans with long reading (5+ hiragana) or shared Kanji are safe and high-precision
        if (rule.allowAnyKanjiHomophone) return true
        return sharedKanjiCount > 0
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

    internal fun normalizeLongVowels(hiragana: String): String {
        return normalizeLongVowelsWithPrev(hiragana, '\u0000').first
    }

    private fun normalizeLongVowelsWithPrev(hiragana: String, prevKana: Char): Pair<String, Char> {
        if (hiragana.isEmpty()) return "" to prevKana
        val sb = StringBuilder(hiragana.length)
        var prev = prevKana
        for (c in hiragana) {
            val norm = if (isLongVowelContinuation(prev, c)) 'ー' else c
            sb.append(norm)
            prev = norm
        }
        return sb.toString() to prev
    }

    private fun isLongVowelContinuation(prev: Char, curr: Char): Boolean {
        if (prev == '\u0000' || prev == 'ー') return false
        if (curr == 'ー') return true
        return when (curr) {
            'あ' -> A_ROW_KANA.indexOf(prev) >= 0
            'い' -> I_ROW_KANA.indexOf(prev) >= 0 || E_ROW_KANA.indexOf(prev) >= 0
            'う' -> U_ROW_KANA.indexOf(prev) >= 0 || O_ROW_KANA.indexOf(prev) >= 0
            'え' -> E_ROW_KANA.indexOf(prev) >= 0
            'お' -> O_ROW_KANA.indexOf(prev) >= 0
            else -> false
        }
    }

    /**
     * Selects the most phonetically/lexically relevant `from=>to` dictionary entries for an utterance
     * across the ENTIRE user dictionary (no 200-entry cutoff) so Gemini Layer 2 receives exact
     * reading->target hints even when hundreds of rules are registered, while keeping prompt tokens lean.
     */
    fun selectRelevantDictionaryEntries(
        utterance: String,
        entries: List<String>,
        maxEntries: Int = 20,
        recentBaselineCount: Int = 8
    ): List<String> {
        if (entries.isEmpty() || maxEntries <= 0) return emptyList()
        if (utterance.isBlank()) {
            return entries.take(maxEntries)
        }
        if (entries.size <= recentBaselineCount) {
            return entries
        }

        val readingMap = getKanjiReadings()
        val textBigrams = HashSet<String>(utterance.length * 4)
        val textChars = HashSet<Char>(utterance.length)
        val phoneticTokens = ArrayList<List<String>>(utterance.length)

        for (c in utterance) {
            if (c.isWhitespace()) continue
            textChars.add(c)
            when {
                isKanaChar(c) -> phoneticTokens.add(listOf(toHiraganaChar(c).toString()))
                isKanji(c) -> {
                    val r = readingMap[c]
                    if (r != null && r.isNotEmpty()) {
                        // Cap per-kanji readings for fast bigram extraction
                        phoneticTokens.add(r.take(8).map { collapseLongVowels(it) }.distinct())
                    } else {
                        phoneticTokens.add(emptyList())
                    }
                }
                else -> phoneticTokens.add(emptyList())
            }
        }

        // Collect 2-char bigrams from raw utterance AND phonetic reading combinations across adjacent chars
        for (i in 0 until utterance.length - 1) {
            val a = utterance[i]
            val b = utterance[i + 1]
            if (!a.isWhitespace() && !b.isWhitespace()) {
                textBigrams.add("$a$b")
            }
        }
        for (i in phoneticTokens.indices) {
            val curList = phoneticTokens[i]
            for (r in curList) {
                for (k in 0 until r.length - 1) {
                    textBigrams.add(r.substring(k, k + 2))
                }
            }
            if (i + 1 < phoneticTokens.size) {
                val nextList = phoneticTokens[i + 1]
                for (r1 in curList) {
                    if (r1.isEmpty()) continue
                    val tail = r1.last()
                    for (r2 in nextList) {
                        if (r2.isEmpty()) continue
                        textBigrams.add("$tail${r2.first()}")
                    }
                }
            }
        }

        val scored = ArrayList<Pair<Int, Int>>(entries.size)
        for ((idx, entry) in entries.withIndex()) {
            val sepIdx = entry.indexOf("=>")
            val from = if (sepIdx > 0) entry.substring(0, sepIdx) else entry
            val to = if (sepIdx > 0 && sepIdx + 2 < entry.length) entry.substring(sepIdx + 2) else entry
            var score = 0

            if (to.length >= 2 && utterance.contains(to, ignoreCase = true)) {
                score += 20
            }
            if (from.length >= 2 && utterance.contains(from, ignoreCase = true)) {
                score += 20
            }
            for (c in to) {
                if (isKanji(c) && c in textChars) score += 3
            }
            val collapsedFrom = collapseLongVowels(toHiragana(from))
            if (collapsedFrom.length >= 2) {
                for (k in 0 until collapsedFrom.length - 1) {
                    if (collapsedFrom.substring(k, k + 2) in textBigrams) {
                        score += 4
                    }
                }
            }
            if (score > 0) {
                scored.add(idx to score)
            }
        }

        scored.sortWith(compareByDescending<Pair<Int, Int>> { it.second }.thenBy { it.first })

        val selected = LinkedHashSet<String>(maxEntries)
        // 1. Include phonetically/lexically relevant rules from the entire dictionary (up to maxEntries)
        for ((idx, _) in scored) {
            selected.add(entries[idx])
            if (selected.size >= maxEntries) break
        }
        // 2. Only when few relevant rules matched, pad lightly up to recentBaselineCount so prompt stays lean
        val fallbackCap = minOf(recentBaselineCount, maxEntries)
        if (selected.size < fallbackCap) {
            for (entry in entries) {
                if (selected.size >= fallbackCap) break
                selected.add(entry)
            }
        }
        return selected.toList()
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
