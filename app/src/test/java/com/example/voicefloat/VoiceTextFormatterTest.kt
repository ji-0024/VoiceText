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
    }
}
