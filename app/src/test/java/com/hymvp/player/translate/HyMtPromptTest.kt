package com.hymvp.player.translate

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HyMtPromptTest {

    @Test
    fun buildWithoutContextUsesShortOfficialTemplate() {
        val out = HyMtPrompt.build("  Hello world.  ", "英语", "")

        assertEquals(
            "将以下文本翻译为英语，注意只需要输出翻译后的结果，不要额外解释：\n\nHello world.",
            out,
        )
    }

    @Test
    fun buildWithContextNormalizesContextAndUsesContextTemplate() {
        val out = HyMtPrompt.build("Hello.", "英语", "上一句\n  上一句2")

        assertEquals(
            "上一句 上一句2\n参考上面的信息，把下面的文本翻译成英语，注意不需要翻译上文，也不要额外解释：\nHello.",
            out,
        )
    }

    @Test
    fun buildKeepsOnlyTailOfLongContext() {
        val context = "甲".repeat(200)
        val out = HyMtPrompt.build("你好。", "英语", context)

        assertFalse(out.contains("甲".repeat(161)))
        assertTrue(out.contains("甲".repeat(160)))
    }

    @Test
    fun cleanStripsAccidentalOuterQuotesOnlyWhenSourceIsNotQuoted() {
        assertEquals("你好。", HyMtPrompt.clean("\"你好。\"", "你好。"))
        assertEquals("你好。", HyMtPrompt.clean("“你好。”", "你好。"))
        assertEquals("“你好。”", HyMtPrompt.clean("“你好。”", "“你好。”"))
        assertEquals("He said \"hi\" today.", HyMtPrompt.clean("He said \"hi\" today.", "他说”hi“"))
        assertEquals("", HyMtPrompt.clean("  \u0000 ", "x"))
    }

    @Test
    fun promptLeakIsDetectedOnlyWhenPhraseNotInSource() {
        assertTrue(HyMtPrompt.looksLikePromptLeak("将以下文本翻译为英语：你好", "你好"))
        assertTrue(HyMtPrompt.looksLikePromptLeak("Translate the following text: hello", "hello"))
        assertFalse(HyMtPrompt.looksLikePromptLeak("Hello", "你好"))
        assertFalse(HyMtPrompt.looksLikePromptLeak("将以下文本翻译为英语", "将以下文本翻译为英语"))
        assertFalse(HyMtPrompt.looksLikePromptLeak("   ", "你好"))
    }
}
