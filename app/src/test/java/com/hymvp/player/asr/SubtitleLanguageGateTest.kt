package com.hymvp.player.asr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SubtitleLanguageGateTest {
    private fun SubtitleLanguageGate.seedChinese() {
        val r = evaluate("今天天气很好。", "zh", 1500L, 1000L)
        assertTrue(r.accept)
        assertEquals("zh", r.lang)
        assertEquals("zh", sessionLang)
    }

    @Test
    fun dropsShortKoreanFragmentAfterChineseEstablished() {
        val gate = SubtitleLanguageGate()
        gate.seedChinese()

        val stray = gate.evaluate("네", "ko", 400L, 3000L)

        assertFalse(stray.accept)
        assertEquals("foreign-short", stray.reason)
    }

    @Test
    fun dropsShortKanaFragmentAfterChineseEstablished() {
        val gate = SubtitleLanguageGate()
        gate.seedChinese()

        val stray = gate.evaluate("はい", "ja", 450L, 3000L)

        assertFalse(stray.accept)
        assertEquals("foreign-short", stray.reason)
    }

    @Test
    fun scriptOverridesWrongSenseVoiceTag() {
        val gate = SubtitleLanguageGate()

        val r = gate.evaluate("我们走吧。", "ko", 900L, 1000L)

        assertTrue(r.accept)
        assertEquals("zh", r.lang)
        assertEquals("zh", r.observedLang)
    }

    @Test
    fun keepsChineseSentenceWithEnglishLoanword() {
        val gate = SubtitleLanguageGate()
        gate.seedChinese()

        val r = gate.evaluate("我们去看电影吧，OK？", "zh", 1800L, 3000L)

        assertTrue(r.accept)
        assertEquals("zh", r.lang)
        assertEquals("same", r.reason)
    }

    @Test
    fun shortForeignPhraseStaysVisibleWithoutFlippingSession() {
        val gate = SubtitleLanguageGate()
        gate.seedChinese()

        val r = gate.evaluate("Thank you.", "en", 650L, 3000L)

        assertTrue(r.accept)
        assertEquals("en", r.lang)
        assertEquals("foreign-short-kept", r.reason)
        assertEquals("zh", gate.sessionLang)
    }

    @Test
    fun dropsShortEnglishFragmentAfterChineseEstablished() {
        val gate = SubtitleLanguageGate()
        gate.seedChinese()

        val stray = gate.evaluate("Hello.", "en", 500L, 3000L)

        assertFalse(stray.accept)
        assertEquals("foreign-short", stray.reason)
    }

    @Test
    fun singleModerateForeignLineDoesNotSwitchSession() {
        val gate = SubtitleLanguageGate()
        gate.seedChinese()

        val r = gate.evaluate("This is a long English sentence.", "en", 2200L, 4000L)

        assertTrue(r.accept)
        assertEquals("en", r.lang)
        assertEquals("foreign", r.reason)
        assertEquals("zh", gate.sessionLang)
    }

    @Test
    fun overwhelmingForeignMonologueSwitchesSession() {
        val gate = SubtitleLanguageGate()
        gate.seedChinese()

        val r = gate.evaluate(
            "This is a very long English sentence spoken by a new character.",
            "en",
            4200L,
            4000L,
        )

        assertTrue(r.accept)
        assertEquals("en", r.lang)
        assertEquals("switch", r.reason)
        assertEquals("en", gate.sessionLang)
    }

    @Test
    fun foreignSwitchNeedsConfirmedEvidence() {
        val gate = SubtitleLanguageGate()
        gate.seedChinese()

        val first = gate.evaluate("Good morning everyone.", "en", 1600L, 3000L)
        assertTrue(first.accept)
        assertEquals("foreign", first.reason)
        assertEquals("zh", gate.sessionLang)

        val second = gate.evaluate("Nice to meet you.", "en", 1300L, 5000L)
        assertTrue(second.accept)
        assertEquals("switch", second.reason)
        assertEquals("en", gate.sessionLang)
        // Once English is established, a short English line is no longer foreign.
        val ok = gate.evaluate("ok", "en", 350L, 6500L)
        assertTrue(ok.accept)
        assertEquals("en", ok.lang)
    }

    @Test
    fun shortCantoneseTagKeepsSessionChineseTag() {
        val gate = SubtitleLanguageGate()
        gate.seedChinese()

        val r = gate.evaluate("多谢。", "yue", 600L, 3000L)

        assertTrue(r.accept)
        assertEquals("zh", r.lang)
        assertEquals("yue", r.observedLang)
        assertEquals("variant-short", r.reason)
        assertEquals("zh", gate.sessionLang)
    }

    @Test
    fun rejectsPunctuationOnlyAndNoSpeech() {
        val gate = SubtitleLanguageGate()

        assertEquals("no-content", gate.evaluate("。", "zh").reason)
        assertEquals("no-content", gate.evaluate("   ", "zh").reason)

        val noSpeech = gate.evaluate("你好", "nospeech", 800L, 1000L)
        assertFalse(noSpeech.accept)
        assertEquals("nospeech", noSpeech.reason)
    }

    @Test
    fun rejectsPhysicallyImplausibleSpeechRate() {
        val gate = SubtitleLanguageGate()

        val tooFast = gate.evaluate("谢谢观看谢谢观看", "zh", 300L, 1000L)
        assertFalse(tooFast.accept)
        assertEquals("rate", tooFast.reason)

        val normal = gate.evaluate("谢谢观看", "zh", 1200L, 2000L)
        assertTrue(normal.accept)
    }

    @Test
    fun rejectsSparseResultOverLongNoiseSegment() {
        val gate = SubtitleLanguageGate()

        val sparse = gate.evaluate("The.", "en", 5800L, 1000L)
        assertFalse(sparse.accept)
        assertEquals("sparse", sparse.reason)

        val normal = gate.evaluate("谢谢。", "zh", 3000L, 2000L)
        assertTrue(normal.accept)
    }

    @Test
    fun weakSeedLanguageIsReplacedBySubstantialSpeech() {
        val gate = SubtitleLanguageGate()

        val seed = gate.evaluate("The.", "en", 500L, 1000L)
        assertTrue(seed.accept)
        assertEquals("en", gate.sessionLang)

        val real = gate.evaluate("大家好。", "zh", 1000L, 2500L)
        assertTrue(real.accept)
        assertEquals("zh", real.lang)
        assertEquals("reseed", real.reason)
        assertEquals("zh", gate.sessionLang)
    }

    @Test
    fun dropsRepeatedShortHallucinationLoop() {
        val gate = SubtitleLanguageGate()

        assertTrue(gate.evaluate("谢谢观看", "zh", 1200L, 1000L).accept)
        assertTrue(gate.evaluate("谢谢观看", "zh", 1200L, 3000L).accept)
        val third = gate.evaluate("谢谢观看", "zh", 1200L, 5000L)

        assertFalse(third.accept)
        assertEquals("repeat", third.reason)

        val other = gate.evaluate("我们走吧", "zh", 900L, 7000L)
        assertTrue(other.accept)
        val again = gate.evaluate("谢谢观看", "zh", 1200L, 9000L)
        assertTrue(again.accept)
    }

    @Test
    fun numericOnlyTextKeepsSessionLanguage() {
        val gate = SubtitleLanguageGate()
        gate.seedChinese()

        val r = gate.evaluate("123", "zh", 500L, 3000L)

        assertTrue(r.accept)
        assertEquals("zh", r.lang)
        assertEquals("numeric", r.reason)
    }

    @Test
    fun detectsNonSpeechSenseVoiceEvents() {
        assertTrue(SubtitleLanguageGate.isNonSpeechEvent("<|BGM|>"))
        assertTrue(SubtitleLanguageGate.isNonSpeechEvent("Applause"))
        assertTrue(SubtitleLanguageGate.isNonSpeechEvent("<|Laughter|>"))
        assertFalse(SubtitleLanguageGate.isNonSpeechEvent("<|Speech|>"))
        assertFalse(SubtitleLanguageGate.isNonSpeechEvent(""))
        assertFalse(SubtitleLanguageGate.isNonSpeechEvent("<|BGM|><|Speech|>"))
    }

    @Test
    fun cleansMetadataTagsFromText() {
        assertEquals("你好", SubtitleLanguageGate.cleanText("<|zh|>你好<|NEUTRAL|>"))
        assertEquals("zh", SubtitleLanguageGate.normalizeLang("<|zh|>"))
        assertEquals("nospeech", SubtitleLanguageGate.normalizeLang("<|nospeech|>"))
    }
}
