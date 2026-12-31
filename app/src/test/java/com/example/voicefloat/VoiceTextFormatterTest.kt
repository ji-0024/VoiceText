package com.example.voicefloat

import org.junit.Assert.assertEquals
import org.junit.Test

class VoiceTextFormatterTest {

    @Test
    fun convertsExplicitBracketsAndCommandsWithoutCorruptingNormalWords() {
        assertEquals(
            "会議（午後3時）の件です。",
            VoiceTextFormatter.applyBasicCommands("会議かっこ午後3時かっこ閉じの件です。")
        )
        assertEquals(
            "「おはようございます」と送りました。",
            VoiceTextFormatter.applyBasicCommands("かぎかっこおはようございますかぎかっこ閉じと送りました。")
        )
        assertEquals(
            "【重要】確認お願いします。",
            VoiceTextFormatter.applyBasicCommands("すみつきかっこ重要かっこ閉じ確認お願いします。")
        )
        assertEquals(
            "駐車スペースが空いていてかっこいいです。",
            VoiceTextFormatter.applyBasicCommands("駐車スペースが空いていてかっこいいです。")
        )
        assertEquals(
            "テスト サンプル",
            VoiceTextFormatter.applyBasicCommands("テスト半角スペースサンプル")
        )
        assertEquals(
            "田中太郎　自宅訪問。",
            VoiceTextFormatter.applyBasicCommands("田中太郎スペース自宅訪問。")
        )
        assertEquals(
            "たなかたろう　じたくほうもん",
            VoiceTextFormatter.applyBasicCommands("たなかたろうすぺーすじたくほうもん")
        )
        assertEquals(
            "田中太郎　自宅訪問。",
            VoiceTextFormatter.applyBasicCommands("田中太郎、スペース、自宅訪問。")
        )
        assertEquals(
            "作業スペースを確保してスペースキーを押します。",
            VoiceTextFormatter.applyBasicCommands("作業スペースを確保してスペースキーを押します。")
        )
        assertEquals(
            "フリースペースを空けてください。",
            VoiceTextFormatter.applyBasicCommands("フリースペースを空けてください。")
        )
        assertEquals(
            "1行目\n2行目",
            VoiceTextFormatter.applyBasicCommands("1行目 改行 2行目")
        )
        assertEquals(
            "改行コードを確認する",
            VoiceTextFormatter.applyBasicCommands("改行コードを確認する")
        )
    }

    @Test
    fun normalizesExcessBlankLinesAndTrailingSpaces() {
        assertEquals(
            "段落1\n\n段落2",
            VoiceTextFormatter.normalizeWhitespace("段落1   \r\n\r\n\r\n段落2  ")
        )
    }

    @Test
    fun formatReadabilityAppliesBlankLineSingleAndNoneModes() {
        val input = "おはようございます。本日はお日柄も良く、新郎新婦にはとても良い結婚日和になったかと思います。私の方からは3つの袋の話をしていきたいと思います。"

        assertEquals(input, VoiceTextFormatter.formatReadability(input, LineBreakMode.NONE))

        assertEquals(
            "おはようございます。\n本日はお日柄も良く、新郎新婦にはとても良い結婚日和になったかと思います。\n私の方からは3つの袋の話をしていきたいと思います。",
            VoiceTextFormatter.formatReadability(input, LineBreakMode.SINGLE)
        )

        assertEquals(
            "おはようございます。\n\n本日はお日柄も良く、新郎新婦にはとても良い結婚日和になったかと思います。\n\n私の方からは3つの袋の話をしていきたいと思います。",
            VoiceTextFormatter.formatReadability(input, LineBreakMode.BLANK_LINE)
        )
    }

    @Test
    fun formatReadabilityPreservesClosingBracketsExistingNewlinesAndEndOfText() {
        // Closing brackets right after period must not break
        assertEquals(
            "「こんにちは。」と言いました。\n\n（確認済み。）以上です。",
            VoiceTextFormatter.formatReadability(
                "「こんにちは。」と言いました。（確認済み。）以上です。",
                LineBreakMode.BLANK_LINE
            )
        )
        // Existing newlines must not produce duplicate blank lines
        assertEquals(
            "1文目。\n2文目。\n\n3文目。",
            VoiceTextFormatter.formatReadability(
                "1文目。\n2文目。\n\n3文目。",
                LineBreakMode.BLANK_LINE
            )
        )
        // Trailing spaces/newlines after final period must not add extra breaks
        assertEquals(
            "最後の文です。  ",
            VoiceTextFormatter.formatReadability("最後の文です。  \n", LineBreakMode.BLANK_LINE)
        )
        // Space right after period before next sentence is cleanly consumed
        assertEquals(
            "おはようございます。\n\n本日は晴天です。",
            VoiceTextFormatter.formatReadability("おはようございます。 本日は晴天です。", LineBreakMode.BLANK_LINE)
        )
        // Question & exclamation marks also break cleanly when followed by another sentence
        assertEquals(
            "明日は大丈夫ですか？\n\n確認お願いします。",
            VoiceTextFormatter.formatReadability("明日は大丈夫ですか？確認お願いします。", LineBreakMode.BLANK_LINE)
        )
    }

    @Test
    fun convertsShorthandBracketsAndInfersJapaneseQuestionMarksAtZeroLatency() {
        // Closing-less inline reactions (それ楽しいよね。かっこわらい -> それ楽しいよね（笑） with NO line break!)
        assertEquals(
            "それ楽しいよね（笑）",
            VoiceTextFormatter.formatReadability(
                VoiceTextFormatter.applyBasicCommands("それ楽しいよね。かっこわらい"),
                LineBreakMode.BLANK_LINE
            )
        )
        assertEquals(
            "それ楽しいよね（笑）",
            VoiceTextFormatter.applyBasicCommands("それ楽しいよね。カッコ笑い")
        )
        // Regression: words ending in 「す」「き」 (e.g. ありがとうございます) before 括弧汗/かっこなき MUST match!
        assertEquals(
            "ありがとうございます（汗）",
            VoiceTextFormatter.applyBasicCommands("ありがとうございます括弧汗。")
        )
        assertEquals(
            "すみません（汗）",
            VoiceTextFormatter.applyBasicCommands("すみません、かっこあせ。")
        )
        assertEquals(
            "それは困りましたね（汗）",
            VoiceTextFormatter.applyBasicCommands("それは困りましたね、かっこアセ。")
        )
        assertEquals(
            "それは困りましたね（汗）",
            VoiceTextFormatter.applyBasicCommands("それは困りましたね、（アセ）。")
        )
        assertEquals(
            "それ楽しいよね（笑）",
            VoiceTextFormatter.applyBasicCommands("それ楽しいよね、かっこワライ。")
        )
        assertEquals(
            "嬉しいです（泣）",
            VoiceTextFormatter.applyBasicCommands("嬉しいですカッコ泣き。")
        )
        assertEquals(
            "嬉しいです（泣）",
            VoiceTextFormatter.applyBasicCommands("嬉しいです、カッコナキ。")
        )
        assertEquals(
            "悲しかった（泣）",
            VoiceTextFormatter.applyBasicCommands("悲しかったかっこ亡き。")
        )
        assertEquals(
            "本当ですか？（笑）",
            VoiceTextFormatter.formatReadability(
                VoiceTextFormatter.applyBasicCommands("本当ですか？かっこわらい"),
                LineBreakMode.BLANK_LINE
            )
        )
        assertEquals(
            "それはウケる（笑）本当ですか？",
            VoiceTextFormatter.applyBasicCommands("それはウケるかっこわらい本当ですか。")
        )
        assertEquals(
            "来週の水曜日は（田中さん）。",
            VoiceTextFormatter.applyBasicCommands("来週の水曜日はカッコ田中さん。")
        )
        assertEquals(
            "スケジュール（仮）を送ります。",
            VoiceTextFormatter.applyBasicCommands("スケジュールカッコ仮を送ります。")
        )
        // Normal words starting with かっこ must remain completely untouched
        assertEquals(
            "カッコよく決まってかっこいいです。",
            VoiceTextFormatter.applyBasicCommands("カッコよく決まってかっこいいです。")
        )

        // 0ms Japanese question-mark inference
        assertEquals(
            "明日は大丈夫ですか？",
            VoiceTextFormatter.applyBasicCommands("明日は大丈夫ですか。")
        )
        assertEquals(
            "午後2時からでよろしいでしょうか？",
            VoiceTextFormatter.applyBasicCommands("午後2時からでよろしいでしょうか。")
        )
        assertEquals(
            "来週の水曜日は来てくれるんか？",
            VoiceTextFormatter.applyBasicCommands("来週の水曜日は来てくれるんか。")
        )
        assertEquals(
            "時間は大丈夫かな？",
            VoiceTextFormatter.applyBasicCommands("時間は大丈夫かな。")
        )
        assertEquals(
            "何時だっけ？",
            VoiceTextFormatter.applyBasicCommands("何時だっけ。")
        )
        assertEquals(
            "大丈夫？",
            VoiceTextFormatter.applyBasicCommands("大丈夫。はてな")
        )

        // Statements must NEVER be falsely converted to question marks
        assertEquals(
            "お疲れ様です。明日行こうかと思います。なかなか難しいですね。",
            VoiceTextFormatter.applyBasicCommands("お疲れ様です。明日行こうかと思います。なかなか難しいですね。")
        )

        // Half-width ? / ! from ASR intonation after Japanese become full-width ？ / ！,
        // while English sentences and URLs stay untouched.
        assertEquals(
            "明日行きますか？",
            VoiceTextFormatter.applyBasicCommands("明日行きますか?")
        )
        assertEquals(
            "本当？！すごい！",
            VoiceTextFormatter.applyBasicCommands("本当?!すごい!")
        )
        assertEquals(
            "What is this? https://example.com/search?q=1",
            VoiceTextFormatter.applyBasicCommands("What is this? https://example.com/search?q=1")
        )
    }
}
