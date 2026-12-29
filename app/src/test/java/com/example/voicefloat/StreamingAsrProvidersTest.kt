package com.example.voicefloat

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StreamingAsrProvidersTest {

    @Test
    fun asrProviderFromIdMapsAllProvidersAndLegacyId() {
        assertEquals(AsrProvider.HAAS_OFFLINE, AsrProvider.fromId("haas_offline"))
        assertEquals(AsrProvider.HAAS_OFFLINE, AsrProvider.fromId("haas_onnx"))
        assertEquals(AsrProvider.GEMINI_LIVE, AsrProvider.fromId("gemini_live"))
        assertEquals(AsrProvider.AMIVOICE, AsrProvider.fromId("amivoice"))
        assertEquals(AsrProvider.DEEPGRAM, AsrProvider.fromId("deepgram"))
        assertEquals(AsrProvider.HAAS_OFFLINE, AsrProvider.fromId(null))
        assertEquals(AsrProvider.HAAS_OFFLINE, AsrProvider.fromId("unknown_provider"))
        assertEquals(AsrProvider.HAAS_OFFLINE, Prefs.DEFAULT_ASR_PROVIDER)
        assertFalse(Prefs.DEFAULT_ENABLE_POST_FORMAT)
        assertFalse(Prefs.DEFAULT_POST_FORMAT_WITH_GEMINI)
    }

    @Test
    fun haasRamProfileAutoTuningMatchesMemoryTiers() {
        val gb = 1024L * 1024L * 1024L

        val ram16 = Prefs.computeHaasRamProfile(16L * gb)
        assertEquals(0, ram16.defaultIdleReleaseSec)
        assertEquals(6, ram16.defaultNumThreads)

        val ram12 = Prefs.computeHaasRamProfile(12L * gb)
        assertEquals(0, ram12.defaultIdleReleaseSec)
        assertEquals(6, ram12.defaultNumThreads)

        val ram8 = Prefs.computeHaasRamProfile(8L * gb)
        assertEquals(300, ram8.defaultIdleReleaseSec)
        assertEquals(4, ram8.defaultNumThreads)

        val ram6 = Prefs.computeHaasRamProfile(6L * gb)
        assertEquals(60, ram6.defaultIdleReleaseSec)
        assertEquals(2, ram6.defaultNumThreads)
    }

    @Test
    fun amiVoiceProtocolFormattingAndEventParsing() {
        assertEquals("wss://acp-api.amivoice.com/v1/nolog/", AmiVoiceAsrClient.buildEndpointUrl(true))
        assertEquals("wss://acp-api.amivoice.com/v1/", AmiVoiceAsrClient.buildEndpointUrl(false))

        val startCmd = AmiVoiceAsrClient.buildStartCommand("  SECRET_APPKEY  ")
        assertEquals(
            "s LSB16K -a-general resultUpdatedInterval=300 authorization=SECRET_APPKEY",
            startCmd
        )

        val pcm = byteArrayOf(0x01, 0x02, 0x03, 0x04)
        val frame = AmiVoiceAsrClient.buildAudioBinaryFrame(pcm)
        assertArrayEquals(byteArrayOf('p'.code.toByte(), 0x01, 0x02, 0x03, 0x04), frame)

        assertEquals(AmiVoiceAsrClient.ParsedEvent.StartOk, AmiVoiceAsrClient.parseServerEvent("s"))
        assertEquals(
            AmiVoiceAsrClient.ParsedEvent.StartError("invalid authorization"),
            AmiVoiceAsrClient.parseServerEvent("s invalid authorization")
        )
        assertEquals(
            AmiVoiceAsrClient.ParsedEvent.AudioError("can't feed audio"),
            AmiVoiceAsrClient.parseServerEvent("p can't feed audio")
        )
        assertEquals(
            AmiVoiceAsrClient.ParsedEvent.Interim("おはようございます"),
            AmiVoiceAsrClient.parseServerEvent("""U {"text":"おはようございます"}""")
        )
        assertEquals(
            AmiVoiceAsrClient.ParsedEvent.FinalSegment("明日の10時に伺います。"),
            AmiVoiceAsrClient.parseServerEvent("""A {"code":"","message":"","text":"明日の10時に伺います。"}""")
        )
        assertEquals(AmiVoiceAsrClient.ParsedEvent.EndOk, AmiVoiceAsrClient.parseServerEvent("e"))
        assertEquals(
            AmiVoiceAsrClient.ParsedEvent.EndError("timeout"),
            AmiVoiceAsrClient.parseServerEvent("e timeout")
        )
    }

    @Test
    fun deepgramUrlAndMessageParsing() {
        assertTrue(DeepgramAsrClient.STREAM_URL.startsWith("wss://api.deepgram.com/v1/listen?"))
        assertTrue(DeepgramAsrClient.STREAM_URL.contains("model=nova-3"))
        assertTrue(DeepgramAsrClient.STREAM_URL.contains("language=ja"))
        assertTrue(DeepgramAsrClient.STREAM_URL.contains("encoding=linear16"))
        assertTrue(DeepgramAsrClient.STREAM_URL.contains("sample_rate=16000"))

        val interimJson = """{"type":"Results","is_final":false,"speech_final":false,"from_finalize":false,"channel":{"alternatives":[{"transcript":"こんにちは"}]}}"""
        val interim = DeepgramAsrClient.parseResultMessage(interimJson)
        assertNotNull(interim)
        assertEquals("こんにちは", interim!!.transcript)
        assertFalse(interim.isFinal)
        assertFalse(interim.fromFinalize)
        assertFalse(interim.isMetadata)

        val finalJson = """{"type":"Results","is_final":true,"speech_final":true,"from_finalize":true,"channel":{"alternatives":[{"transcript":"ケアマネジャーに連絡します。"}]}}"""
        val finalMsg = DeepgramAsrClient.parseResultMessage(finalJson)
        assertNotNull(finalMsg)
        assertEquals("ケアマネジャーに連絡します。", finalMsg!!.transcript)
        assertTrue(finalMsg.isFinal)
        assertTrue(finalMsg.fromFinalize)
        assertFalse(finalMsg.isMetadata)

        val metadata = DeepgramAsrClient.parseResultMessage("""{"type":"Metadata","request_id":"abc"}""")
        assertNotNull(metadata)
        assertTrue(metadata!!.isMetadata)

        assertNull(DeepgramAsrClient.parseResultMessage("""{"type":"UtteranceEnd"}"""))
    }

    @Test
    fun amiVoiceProfileWordsAndDeepgramKeytermInjectionWorkSafely() {
        val rules = linkedMapOf(
            "あ" to "亜", // too short spoken (<2), must skip
            "やまかわしょうじ" to "山川商事",
            "しょうほかん" to "松保館",
            "おかしな 語" to "スペース入り", // unsafe whitespace in target, must skip
            "けあまねーじゃー" to "ケアマネジャー"
        )
        val profileWords = AmiVoiceAsrClient.formatProfileWords(rules)
        // Newest-first, valid written<space>spoken entries separated by '|'
        assertTrue(profileWords.startsWith("ケアマネジャー けあまねーじゃー"))
        assertTrue(profileWords.contains("松保館 しょうほかん"))
        assertTrue(profileWords.contains("山川商事 やまかわしょうじ"))
        assertFalse(profileWords.contains("スペース入り"))
        assertFalse(profileWords.contains("亜"))

        val startWithWords = AmiVoiceAsrClient.buildStartCommand("SECRET_KEY", profileWords = profileWords)
        assertTrue(startWithWords.contains("""profileWords="$profileWords""""))
        assertTrue(startWithWords.endsWith("authorization=SECRET_KEY"))

        val dgUrl = DeepgramAsrClient.buildStreamUrl(
            keyterms = listOf("松保館", "山川商事", "松保館", "あ", "API 連携")
        )
        assertTrue(dgUrl.startsWith(DeepgramAsrClient.STREAM_URL))
        assertTrue(dgUrl.contains("&keyterm="))
        assertTrue(dgUrl.contains("API%20"))
        // Duplicate and 1-char terms must not be added
        assertEquals(3, dgUrl.split("&keyterm=").size - 1)
    }
}
