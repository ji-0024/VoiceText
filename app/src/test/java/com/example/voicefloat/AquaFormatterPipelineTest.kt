package com.example.voicefloat

import android.text.InputType
import com.example.voicefloat.format.AppTone
import com.example.voicefloat.format.CollectedTextContext
import com.example.voicefloat.format.GeminiPostFormatter
import com.example.voicefloat.format.LocalTextFormatter
import com.example.voicefloat.format.PromptMode
import com.example.voicefloat.format.PromptTemplates
import com.example.voicefloat.format.ReplacementPreset
import com.example.voicefloat.format.TextContextCollector
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AquaFormatterPipelineTest {

    @Test
    fun layer1ResolvesAppToneAndGuardsPasswordInputTypes() {
        assertEquals(AppTone.BUSINESS, TextContextCollector.resolveAppTone("com.google.android.gm"))
        assertEquals(AppTone.BUSINESS, TextContextCollector.resolveAppTone("com.microsoft.office.outlook"))
        assertEquals(AppTone.BUSINESS, TextContextCollector.resolveAppTone("com.Slack"))
        assertEquals(AppTone.BUSINESS, TextContextCollector.resolveAppTone("jp.co.cybozu.kintone"))
        assertEquals(AppTone.CHAT, TextContextCollector.resolveAppTone("jp.naver.line.android"))
        assertEquals(AppTone.CHAT, TextContextCollector.resolveAppTone("com.whatsapp"))
        assertEquals(AppTone.NOTE, TextContextCollector.resolveAppTone("md.obsidian"))
        assertEquals(AppTone.NOTE, TextContextCollector.resolveAppTone("com.google.android.keep"))
        assertEquals(AppTone.NOTE, TextContextCollector.resolveAppTone("notion.id"))
        assertEquals(AppTone.DEFAULT, TextContextCollector.resolveAppTone("com.example.unknown"))

        assertTrue(
            TextContextCollector.isPasswordInputType(
                InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            )
        )
        assertTrue(
            TextContextCollector.isPasswordInputType(
                InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
            )
        )
        assertTrue(
            TextContextCollector.isPasswordInputType(
                InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD
            )
        )
        assertTrue(
            TextContextCollector.isPasswordInputType(
                InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
            )
        )
        assertFalse(
            TextContextCollector.isPasswordInputType(
                InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            )
        )
    }

    @Test
    fun layer2EnforcesPasswordGuardAndEngineSpecificFormattingConditions() {
        val normalCtx = CollectedTextContext(appTone = AppTone.BUSINESS)
        val passwordCtx = CollectedTextContext(appTone = AppTone.DEFAULT, isPasswordField = true)

        // Never run AI formatting on password fields even with API key and flags ON
        assertFalse(
            GeminiPostFormatter.shouldRunAiFormatting(
                apiKey = "AIza-test",
                activeEngineId = AsrEngine.ENGINE_GEMINI_LIVE,
                enablePostFormatForGemini = true,
                postFormatWithGeminiForHaas = true,
                context = passwordCtx
            )
        )

        // Gemini engine follows enablePostFormatForGemini
        assertTrue(
            GeminiPostFormatter.shouldRunAiFormatting(
                apiKey = "AIza-test",
                activeEngineId = AsrEngine.ENGINE_GEMINI_LIVE,
                enablePostFormatForGemini = true,
                postFormatWithGeminiForHaas = false,
                context = normalCtx
            )
        )
        assertFalse(
            GeminiPostFormatter.shouldRunAiFormatting(
                apiKey = "AIza-test",
                activeEngineId = AsrEngine.ENGINE_GEMINI_LIVE,
                enablePostFormatForGemini = false,
                postFormatWithGeminiForHaas = true,
                context = normalCtx
            )
        )

        // Haas engine follows postFormatWithGeminiForHaas (default false -> offline safe)
        assertFalse(
            GeminiPostFormatter.shouldRunAiFormatting(
                apiKey = "AIza-test",
                activeEngineId = AsrEngine.ENGINE_HAAS_ONNX,
                enablePostFormatForGemini = true,
                postFormatWithGeminiForHaas = false,
                context = normalCtx
            )
        )
        assertTrue(
            GeminiPostFormatter.shouldRunAiFormatting(
                apiKey = "AIza-test",
                activeEngineId = AsrEngine.ENGINE_HAAS_ONNX,
                enablePostFormatForGemini = false,
                postFormatWithGeminiForHaas = true,
                context = normalCtx
            )
        )

        // Missing API key safely skips Layer 2
        assertFalse(
            GeminiPostFormatter.shouldRunAiFormatting(
                apiKey = "",
                activeEngineId = AsrEngine.ENGINE_GEMINI_LIVE,
                enablePostFormatForGemini = true,
                postFormatWithGeminiForHaas = true,
                context = normalCtx
            )
        )
    }

    @Test
    fun layer2PromptTemplatesRenderStandardAndLightModesWithInjectedContext() {
        val ctx = CollectedTextContext(
            appTone = AppTone.BUSINESS,
            precedingText = "お世話になっております。",
            customDictionary = listOf("山田", "田中")
        )

        val standard = PromptTemplates.buildSystemInstruction(PromptMode.STANDARD, ctx)
        assertTrue(standard.contains("アプリ別トーン切替（BUSINESS）"))
        assertTrue(standard.contains("山田, 田中"))
        assertTrue(standard.contains("お世話になっております。"))
        assertTrue(standard.contains("「しかし」「でも」「ただ」などの逆接は言い直しではないため削除しない。"))
        assertTrue(standard.contains("文脈による同音・類音誤変換の補正"))
        assertFalse(Prefs.DEFAULT_ENABLE_SMART_SHORT_BYPASS)

        val light = PromptTemplates.buildSystemInstruction(PromptMode.LIGHT, ctx)
        assertTrue(light.contains("トーン=BUSINESS"))
        assertTrue(light.contains("辞書: 山田, 田中"))
        assertTrue(light.contains("直前文脈(出力禁止): お世話になっております。"))
        assertTrue(light.length < standard.length / 2)
    }

    @Test
    fun layer3LocalTextFormatterProtectsBulletsClosingBracketsAndExistingNewlines() {
        val aiBullets = "本日の議題です。\n・資料の確認。\n・日程の調整。\n・担当の決定。"
        assertEquals(
            aiBullets,
            LocalTextFormatter.formatReadability(aiBullets, LineBreakMode.BLANK_LINE)
        )

        val prose = "明後日の10時に伺います。「資料」も持参します。よろしくお願いします。"
        assertEquals(
            "明後日の10時に伺います。\n\n「資料」も持参します。\n\nよろしくお願いします。",
            LocalTextFormatter.formatReadability(prose, LineBreakMode.BLANK_LINE)
        )
    }

    @Test
    fun layer3FixedReplacementsApplyBeforeReadabilityWithLongestMatchAndNoChaining() {
        val rules = """
            # コメント行は無視
            
            きょたく=>居宅
            きょたくかいごしえん=>居宅介護支援
            ケアマネージャー=>ケアマネジャー
            A=>AB
            AB=>C
            =>無視される空キー
        """.trimIndent()

        // 1. Offline Layer 3 strict order: fixed replacement -> formatReadability
        val input = "ケアマネージャーに連絡します。きょたくかいごしえんと、きょたくの確認です。AとAB。"
        val expected = "ケアマネジャーに連絡します。\n\n居宅介護支援と、居宅の確認です。\n\nABとC。"
        assertEquals(
            expected,
            LocalTextFormatter.processLayer3(
                rawText = input,
                enableFixedReplacements = true,
                fixedReplacementRules = rules,
                lineBreakMode = LineBreakMode.BLANK_LINE
            )
        )

        // 2. Disabled or blank rules safely skip replacement without crashing
        assertEquals(
            "ケアマネージャーに連絡します。",
            LocalTextFormatter.processLayer3(
                rawText = "ケアマネージャーに連絡します。",
                enableFixedReplacements = false,
                fixedReplacementRules = rules,
                lineBreakMode = LineBreakMode.BLANK_LINE
            )
        )
        assertEquals(
            "ケアマネージャーに連絡します。",
            LocalTextFormatter.processLayer3(
                rawText = "ケアマネージャーに連絡します。",
                enableFixedReplacements = true,
                fixedReplacementRules = "",
                lineBreakMode = LineBreakMode.BLANK_LINE
            )
        )
    }

    @Test
    fun layer3RuleParserSupportsBomCsvTsvHeadersAndMergeOverwrite() {
        val csvWithBom = "\uFEFFfrom,to\n誤表記,正表記\n\"国保レン\",\"国保連\"\nさせき\tサ責\nケアマネージャー=>ケアマネジャー\n"
        val parsed = LocalTextFormatter.parseRules(csvWithBom)
        assertEquals(3, parsed.size)
        assertEquals("国保連", parsed["国保レン"])
        assertEquals("サ責", parsed["させき"])
        assertEquals("ケアマネジャー", parsed["ケアマネージャー"])

        // Merge: incoming overwrites duplicate key while preserving existing keys
        val existing = "国保レン=>旧表記\nライフ=>LIFE"
        val (merged, importedCount) = LocalTextFormatter.mergeRules(existing, csvWithBom)
        assertEquals(3, importedCount)
        assertEquals(
            "国保レン=>国保連\nライフ=>LIFE\nさせき=>サ責\nケアマネージャー=>ケアマネジャー",
            merged
        )

        // Overwrite: normalized canonical output
        val (overwritten, overwriteCount) = LocalTextFormatter.normalizeImportedRules(csvWithBom)
        assertEquals(3, overwriteCount)
        assertEquals(
            "国保レン=>国保連\nさせき=>サ責\nケアマネージャー=>ケアマネジャー",
            overwritten
        )
    }

    @Test
    fun streamLayer3ProcessorMatchesBatchOutputAcrossArbitraryChunkSplitsAndAddsThinkingConfig() {
        val rules = LocalTextFormatter.DEFAULT_CARE_RULES_PRESET
        val sample =
            "ケアマネージャーに連絡します。きょたくかいごしえんと、きょたくの確認です。\n・国保レンの資料。\n・「ライフ。」の確認です。"
        val expected = LocalTextFormatter.processLayer3(
            rawText = sample,
            enableFixedReplacements = true,
            fixedReplacementRules = rules,
            lineBreakMode = LineBreakMode.BLANK_LINE
        )

        // Test extreme 1-char, 2-char, 3-char, and 7-char SSE chunking — must match batch 100%
        for (chunkSize in listOf(1, 2, 3, 7)) {
            val stream = LocalTextFormatter.createStreamProcessor(
                enableFixedReplacements = true,
                fixedReplacementRules = rules,
                lineBreakMode = LineBreakMode.BLANK_LINE
            )
            val sb = StringBuilder()
            var emittedDuringStream = false
            var i = 0
            while (i < sample.length) {
                val end = minOf(i + chunkSize, sample.length)
                val out = stream.push(sample.substring(i, end))
                if (out.isNotEmpty()) {
                    emittedDuringStream = true
                    sb.append(out)
                }
                i = end
            }
            sb.append(stream.finish())
            assertTrue("Expected real-time streaming emission before finish (chunkSize=$chunkSize)", emittedDuringStream)
            assertEquals("Stream output mismatch for chunkSize=$chunkSize", expected, sb.toString())
        }

        // Verify low-latency thinking config for helium, gemini-3.5-flash-lite, and gemini-2.5-flash
        assertEquals("thinkingLevel" to "MINIMAL", GeminiPostFormatter.resolveThinkingConfigEntry("gemini-helium"))
        assertEquals("thinkingLevel" to "MINIMAL", GeminiPostFormatter.resolveThinkingConfigEntry("gemini-3.5-flash-lite"))
        assertEquals("thinkingBudget" to 0, GeminiPostFormatter.resolveThinkingConfigEntry("gemini-2.5-flash"))
    }

    @Test
    fun industryReplacementPresetsCoverAllFourDomainsAndMergeCleanly() {
        val presets = ReplacementPreset.entries
        assertEquals(
            listOf("ビジネス一般", "IT・開発", "医療・看護", "介護・福祉"),
            presets.map { it.displayName }
        )
        for (preset in presets) {
            val parsed = LocalTextFormatter.parseRules(preset.rulesText)
            assertTrue("Preset ${preset.id} should have >= 10 rules", parsed.size >= 10)
            assertTrue("Preset ${preset.id} keys must be non-blank", parsed.keys.all { it.isNotBlank() })
        }

        // Business + IT merge check and runtime replacement verification
        val (mergedBusiness, businessCount) = LocalTextFormatter.mergeRules("", ReplacementPreset.BUSINESS.rulesText)
        assertEquals(LocalTextFormatter.parseRules(ReplacementPreset.BUSINESS.rulesText).size, businessCount)
        val (mergedBoth, itCount) = LocalTextFormatter.mergeRules(mergedBusiness, ReplacementPreset.IT_DEV.rulesText)
        assertEquals(LocalTextFormatter.parseRules(ReplacementPreset.IT_DEV.rulesText).size, itCount)

        val formatted = LocalTextFormatter.applyFixedReplacements(
            "おつかれさまです。ぎじろくをぴーでぃーえふにしてぎっとはぶへぷるりくします。",
            mergedBoth
        )
        assertEquals("お疲れ様です。議事録をPDFにしてGitHubへPRします。", formatted)

        // Medical preset check
        val medicalFormatted = LocalTextFormatter.applyFixedReplacements(
            "ばいたるとえすぴーおーつーをかんごきろくに記載しました。",
            ReplacementPreset.MEDICAL.rulesText
        )
        assertEquals("バイタルとSpO2を看護記録に記載しました。", medicalFormatted)

        // Fullwidth "＝＞" and Japanese arrow "→" separators should also parse seamlessly
        val jpSeparators = LocalTextFormatter.parseRules(
            "ぎじろく＝＞議事録\nえーぴーあい→API"
        )
        assertEquals("議事録", jpSeparators["ぎじろく"])
        assertEquals("API", jpSeparators["えーぴーあい"])

        // Arrow rules written inside custom_dict are extracted cleanly without plain single words
        val extractedFromCustomDict = LocalTextFormatter.extractArrowRuleLines(
            "山田\nやまかわしょうじ＝＞山川商事\n山河商事→山川商事\n田中"
        )
        assertEquals("やまかわしょうじ=>山川商事\n山河商事=>山川商事", extractedFromCustomDict)
        assertEquals(
            "山川商事へ連絡します。",
            LocalTextFormatter.applyFixedReplacements("山河商事へ連絡します。", extractedFromCustomDict)
        )

        // Multi-source expansion registers multiple ASR variants in one shot
        val expanded = LocalTextFormatter.expandMultiSourceRules("山河商事、やまかわしょうじ, 山川掃除", "山川商事")
        assertEquals(
            listOf("山河商事" to "山川商事", "やまかわしょうじ" to "山川商事", "山川掃除" to "山川商事"),
            expanded
        )
    }

    @Test
    fun offlinePhoneticKanjiReadingMatcherResolvesHomophonesWithoutFalsePositives() {
        val rules = """
            しょうほかん=>松保館
            やまかわしょうじ=>山川商事
            こくほれん=>国保連
            こーかい=>コーカイ
            じゅうじはん=>10:30
            にじはん=>2:30
            あいえーでぃーえる=>IADL
            えーでぃーえる=>ADL
            えすぴーおーつー=>SpO2
            ぴーてぃー=>PT
            ぎっとはぶ=>GitHub
            ライフ=>LIFE
            らいふ=>LIFE
            らいふけあ=>ライフケア
            らいふひすとりー=>ライフヒストリー
            たなかよしひさ=>田中義久
            さとうかずお=>佐藤和雄
            すずきまさこ=>鈴木昌子
            たかはしひろし=>高橋宏
            なかむらひでこ=>中村秀子
            やまだたかひろ=>山田貴裕
            ぎじろく=>議事録
            ごえん=>誤嚥
            いじょう=>移乗
            せいしき=>清拭
            かいじょ=>介助
        """.trimIndent()

        // 4+ mora prolonged-vowel kana rules targeting Katakana/ASCII (e.g. こーかい=>コーカイ)
        // expand "ー" -> "う" (こうかい) and resolve Kanji homophones like 公開 automatically!
        assertEquals("コーカイ", LocalTextFormatter.applyFixedReplacements("公開", rules))
        assertEquals("コーカイ", LocalTextFormatter.applyFixedReplacements("こうかい", rules))
        assertEquals("コーカイ", LocalTextFormatter.applyFixedReplacements("コウカイ", rules))
        assertEquals("コーカイの件です。", LocalTextFormatter.applyFixedReplacements("公開の件です。", rules))

        // Spoken time reading rules match ASCII/fullwidth digits + 時半 / 時30分 / Kanji automatically!
        assertEquals("10:30", LocalTextFormatter.applyFixedReplacements("10時半", rules))
        assertEquals("10:30", LocalTextFormatter.applyFixedReplacements("１０時半", rules))
        assertEquals("10:30", LocalTextFormatter.applyFixedReplacements("10時30分", rules))
        assertEquals("10:30", LocalTextFormatter.applyFixedReplacements("１０時３０分", rules))
        assertEquals("10:30", LocalTextFormatter.applyFixedReplacements("十時半", rules))
        assertEquals("10:30", LocalTextFormatter.applyFixedReplacements("十時三十分", rules))
        assertEquals("明日の10:30に伺います。", LocalTextFormatter.applyFixedReplacements("明日の10時30分に伺います。", rules))
        assertEquals("2:30から開始です。", LocalTextFormatter.applyFixedReplacements("2時30分から開始です。", rules))
        assertEquals("2:30から開始です。", LocalTextFormatter.applyFixedReplacements("2時半から開始です。", rules))

        // ASCII-target case, fullwidth, and spaced-letter normalization with strict token-boundary safety
        assertEquals("IADL", LocalTextFormatter.applyFixedReplacements("iadl", rules))
        assertEquals("IADLの評価とADLの確認", LocalTextFormatter.applyFixedReplacements("ＩＡＤＬの評価とadlの確認", rules))
        assertEquals("IADLを測定", LocalTextFormatter.applyFixedReplacements("i a d lを測定", rules))
        assertEquals("SpO2は98%、GitHubへPTが報告", LocalTextFormatter.applyFixedReplacements("spo2は98%、githubへptが報告", rules))
        // Must NOT corrupt substrings inside unrelated English words
        assertEquals("https://example.com test note print", LocalTextFormatter.applyFixedReplacements("https://example.com test note print", rules))

        // 5+ mora readings resolve arbitrary homophone kanji, mixed kana, katakana, and long-vowel variants
        assertEquals("松保館", LocalTextFormatter.applyFixedReplacements("勝歩館", rules))
        assertEquals("松保館", LocalTextFormatter.applyFixedReplacements("商歩館", rules))
        assertEquals("松保館", LocalTextFormatter.applyFixedReplacements("商帆館", rules))
        assertEquals("松保館", LocalTextFormatter.applyFixedReplacements("勝歩かん", rules))
        assertEquals("松保館", LocalTextFormatter.applyFixedReplacements("ショウホカン", rules))
        assertEquals("松保館", LocalTextFormatter.applyFixedReplacements("勝法館", rules))
        assertEquals("松保館", LocalTextFormatter.applyFixedReplacements("消防館", rules))
        assertEquals("松保館の件です。", LocalTextFormatter.applyFixedReplacements("勝歩館の件です。", rules))
        assertEquals("山川商事へ連絡します。", LocalTextFormatter.applyFixedReplacements("山河商事へ連絡します。", rules))
        assertEquals("国保連へ提出します。", LocalTextFormatter.applyFixedReplacements("国宝連へ提出します。", rules))

        // Already-correct canonical text stays untouched
        assertEquals("松保館と山川商事", LocalTextFormatter.applyFixedReplacements("松保館と山川商事", rules))

        // 4-mora kanji readings with shared kanji match (`義事録`->`議事録`), while 3-mora rules
        // normalize all-kana (`ゴエン`->`誤嚥`) without risking `活動`/`行動`->`移動` collisions.
        assertEquals("議事録を確認", LocalTextFormatter.applyFixedReplacements("義事録を確認", rules))
        assertEquals("議事録を確認", LocalTextFormatter.applyFixedReplacements("ギジロクを確認", rules))
        assertEquals("誤嚥に注意", LocalTextFormatter.applyFixedReplacements("ゴエンに注意", rules))
        assertEquals("以上です。", LocalTextFormatter.applyFixedReplacements("以上です。", rules))
        assertEquals("正式にお願いします。", LocalTextFormatter.applyFixedReplacements("正式にお願いします。", rules))
        assertEquals("ロック解除しました。", LocalTextFormatter.applyFixedReplacements("ロック解除しました。", rules))

        // Short Katakana rules (ライフ=>LIFE) must NEVER chop longer Katakana compounds
        // like ライフケア / ライフヒストリー / ライフスタイル, while standalone ライフ still converts!
        assertEquals("ライフケア", LocalTextFormatter.applyFixedReplacements("ライフケア", rules))
        assertEquals("ライフケア", LocalTextFormatter.applyFixedReplacements("らいふけあ", rules))
        assertEquals("ライフヒストリーとライフスタイル", LocalTextFormatter.applyFixedReplacements("ライフヒストリーとライフスタイル", rules))
        assertEquals("LIFEを提出します。", LocalTextFormatter.applyFixedReplacements("ライフを提出します。", rules))
        assertEquals("LIFE", LocalTextFormatter.applyFixedReplacements("ライフ", rules))
        assertEquals("LIFE", LocalTextFormatter.applyFixedReplacements("らいふ", rules))

        // Japanese personal names (nanori readings + optional space between surname and given name)
        assertEquals("田中義久", LocalTextFormatter.applyFixedReplacements("田中良久", rules))
        assertEquals("田中義久", LocalTextFormatter.applyFixedReplacements("田中 良久", rules))
        assertEquals("田中義久様", LocalTextFormatter.applyFixedReplacements("田中芳久様", rules))
        assertEquals("佐藤和雄", LocalTextFormatter.applyFixedReplacements("佐藤一夫", rules))
        assertEquals("佐藤和雄", LocalTextFormatter.applyFixedReplacements("佐藤 和男", rules))
        assertEquals("鈴木昌子", LocalTextFormatter.applyFixedReplacements("鈴木正子", rules))
        assertEquals("鈴木昌子", LocalTextFormatter.applyFixedReplacements("鈴木雅子", rules))
        assertEquals("高橋宏", LocalTextFormatter.applyFixedReplacements("高橋博", rules))
        assertEquals("高橋宏", LocalTextFormatter.applyFixedReplacements("高橋 浩", rules))
        assertEquals("中村秀子", LocalTextFormatter.applyFixedReplacements("中村英子", rules))
        assertEquals("山田貴裕", LocalTextFormatter.applyFixedReplacements("山田高広", rules))
        assertEquals("山田貴裕", LocalTextFormatter.applyFixedReplacements("山田隆博", rules))

        // StreamLayer3Processor must match batch output identically across arbitrary chunk splits
        val sentence = "明日の10時30分にライフケアと勝歩館と山河商事のiadl会議は以上です。ライフを提出し正式に義事録を送ります。"
        val expected = LocalTextFormatter.processLayer3(
            rawText = sentence,
            enableFixedReplacements = true,
            fixedReplacementRules = rules,
            lineBreakMode = LineBreakMode.BLANK_LINE
        )
        assertEquals("明日の10:30にライフケアと松保館と山川商事のIADL会議は以上です。\n\nLIFEを提出し正式に議事録を送ります。", expected)
        for (chunkSize in listOf(1, 2, 3, 5, 7)) {
            val stream = LocalTextFormatter.createStreamProcessor(
                enableFixedReplacements = true,
                fixedReplacementRules = rules,
                lineBreakMode = LineBreakMode.BLANK_LINE
            )
            val sb = StringBuilder()
            var idx = 0
            while (idx < sentence.length) {
                val end = minOf(idx + chunkSize, sentence.length)
                sb.append(stream.push(sentence.substring(idx, end)))
                idx = end
            }
            sb.append(stream.finish())
            assertEquals("Mismatch at chunkSize=$chunkSize", expected, sb.toString())
        }
    }

    @Test
    fun deduplicatesPresetsKanaVariantsAndSelfMappingsCleanly() {
        val messy = """
            えーでぃーえる=>ADL
            エーディーエル=>ADL
            らいふ=>LIFE
            ライフ=>LIFE
            おむつ=>おむつ
            ぎじろく=>議事録
            ぎじろく=>議事録
        """.trimIndent()

        val (cleaned, removed) = LocalTextFormatter.deduplicateRules(messy)
        assertEquals(4, removed)
        val parsed = LocalTextFormatter.parseRules(cleaned)
        assertEquals(3, parsed.size)
        assertEquals("ADL", parsed["えーでぃーえる"])
        assertEquals("LIFE", parsed["らいふ"])
        assertEquals("議事録", parsed["ぎじろく"])

        // Selecting the same industry preset twice must NOT duplicate entries
        val first = LocalTextFormatter.mergeRulesDeduplicated("", ReplacementPreset.BUSINESS.rulesText)
        assertTrue(first.addedCount > 0)
        assertEquals(0, first.skippedDuplicateCount)

        val second = LocalTextFormatter.mergeRulesDeduplicated(first.mergedText, ReplacementPreset.BUSINESS.rulesText)
        assertEquals(0, second.addedCount)
        assertEquals(first.addedCount, second.skippedDuplicateCount)
        assertEquals(first.mergedText, second.mergedText)

        // Removing a preset removes its rules cleanly
        val (afterRemove, removedPresetCount) = LocalTextFormatter.removePresetRules(
            existingRaw = second.mergedText,
            presetRulesRaw = ReplacementPreset.BUSINESS.rulesText
        )
        assertEquals(first.addedCount, removedPresetCount)
        assertTrue(afterRemove.isEmpty())
    }

    @Test
    fun prioritizesRegistered3To4CharRulesLongVowelsAndFuzzy1MoraProperNouns() {
        val rules = """
            きょたく=>居宅
            いじょう=>移乗
            せいしき=>清拭
            かいじょ=>介助
            おおた=>太田
            とーかい=>トーカイ
            せいきゅうしょ=>請求書
            しょうほかん=>松保館
            やまだたかひろ=>山田貴裕
        """.trimIndent()

        // 1. Registered 3-4 char Kanji rules match shared-kanji homophones (`巨宅`->`居宅`, `大田`->`太田`),
        //    while everyday Japanese sentences (`お世話になりました`, `本日は`, `明日の`, `ご確認ください`, `正式な`, `午前中`)
        //    are NEVER falsely mutated!
        assertEquals("居宅支援の件です。", LocalTextFormatter.applyFixedReplacements("巨宅支援の件です。", rules))
        assertEquals("帰宅します。", LocalTextFormatter.applyFixedReplacements("帰宅します。", rules))
        assertEquals("以上です。", LocalTextFormatter.applyFixedReplacements("以上です。", rules))
        assertEquals("正式にお願いします。", LocalTextFormatter.applyFixedReplacements("正式にお願いします。", rules))
        assertEquals("ロック解除しました。", LocalTextFormatter.applyFixedReplacements("ロック解除しました。", rules))
        val everydayRules = rules + "\nようかいご=>要介護\nひのは=>日野葉\nあきの=>秋野\nまさよしき=>正良木\nぜんちゅう=>全中\nにちじ=>日次\nいどう=>移動\nひさし=>日向"
        assertEquals("今年は大変お世話になりました。", LocalTextFormatter.applyFixedReplacements("今年は大変お世話になりました。", everydayRules))
        assertEquals("本日はよろしくお願いいたします。", LocalTextFormatter.applyFixedReplacements("本日はよろしくお願いいたします。", everydayRules))
        assertEquals("明日の10時に伺います。", LocalTextFormatter.applyFixedReplacements("明日の10時に伺います。", everydayRules))
        assertEquals("資料を添付しましたのでご確認ください。", LocalTextFormatter.applyFixedReplacements("資料を添付しましたのでご確認ください。", everydayRules))
        assertEquals("ご都合の良い日時を教えてください。", LocalTextFormatter.applyFixedReplacements("ご都合の良い日時を教えてください。", everydayRules))
        assertEquals("正式な書類を提出しました。", LocalTextFormatter.applyFixedReplacements("正式な書類を提出しました。", everydayRules))
        assertEquals("午前中は事務所にいます。", LocalTextFormatter.applyFixedReplacements("午前中は事務所にいます。", everydayRules))
        assertEquals("薬を飲んで少し休んでいます。", LocalTextFormatter.applyFixedReplacements("薬を飲んで少し休んでいます。", everydayRules))
        assertEquals("活動を続けています。", LocalTextFormatter.applyFixedReplacements("活動を続けています。", everydayRules))
        assertEquals("五分前行動を心がけます。", LocalTextFormatter.applyFixedReplacements("五分前行動を心がけます。", everydayRules))
        assertEquals("暖かい日差しが気持ちいいです。", LocalTextFormatter.applyFixedReplacements("暖かい日差しが気持ちいいです。", everydayRules))

        // 2. Canonical long-vowel normalization across all lengths >= 3 (without false short-vowel collision)
        assertEquals("太田様", LocalTextFormatter.applyFixedReplacements("おーた様", rules))
        assertEquals("太田様", LocalTextFormatter.applyFixedReplacements("オオタ様", rules))
        assertEquals("トーカイ", LocalTextFormatter.applyFixedReplacements("東海", rules))
        assertEquals("都会です。", LocalTextFormatter.applyFixedReplacements("都会です。", rules))
        assertEquals("請求書を送ります。", LocalTextFormatter.applyFixedReplacements("セーキューショを送ります。", rules))

        // 3. Voicing-only tolerance for 3+ Kanji proper nouns sharing >= 1 Kanji (NO wildcard substitution, NO Katakana mutation!)
        assertEquals("松保館に連絡します。", LocalTextFormatter.applyFixedReplacements("情報館に連絡します。", rules))
        assertEquals("松保館に連絡します。", LocalTextFormatter.applyFixedReplacements("消防館に連絡します。", rules))
        // Distinct 1-char-different names and Katakana words MUST NOT be mutated!
        assertEquals("山田高一様", LocalTextFormatter.applyFixedReplacements("山田高一様", rules))
        assertEquals("ケアプラス", LocalTextFormatter.applyFixedReplacements("ケアプラス", "けあぷらん=>ケアプラン"))
        assertEquals("ケアプラン", LocalTextFormatter.applyFixedReplacements("けあぷらん", "けあぷらん=>ケアプラン"))
        // Common everyday compound must not be mutated
        assertEquals("情報交換します。", LocalTextFormatter.applyFixedReplacements("情報交換します。", rules))

        // 4. Ambiguity guard: when two similar targets exist, exact wins & equidistant fuzzy refuses to guess
        val pairRules = """
            やまだたかひろ=>山田貴裕
            やまだたかひこ=>山田高彦
        """.trimIndent()
        assertEquals("山田高彦様", LocalTextFormatter.applyFixedReplacements("山田高彦様", pairRules))
        assertEquals("山田高久様", LocalTextFormatter.applyFixedReplacements("山田高久様", pairRules))

        // 5. Relevant reading=>target dictionary selector retrieves matching rules even beyond 250 entries
        val largePool = (1..250).map { "だみーごい$it=>ダミー語彙$it" } + "しょうほかん=>松保館"
        val ctx = CollectedTextContext(
            appTone = AppTone.DEFAULT,
            customDictionaryRules = largePool
        )
        val instruction = PromptTemplates.buildSystemInstruction(
            mode = PromptMode.STANDARD,
            context = ctx,
            rawText = "明日は商工館に伺います。"
        )
        assertTrue(instruction.contains("しょうほかん=>松保館"))
        // Prompt dictionary must stay lean (<= 20 entries, not dumping 80+ unrelated terms)
        val dictLine = instruction.substringAfter("# ユーザー辞書").lineSequence().drop(1).firstOrNull().orEmpty()
        val dictEntryCount = dictLine.split(",").count { it.isNotBlank() }
        assertTrue("Expected compact prompt dictionary (<= 20), got $dictEntryCount", dictEntryCount in 1..20)
    }
}
