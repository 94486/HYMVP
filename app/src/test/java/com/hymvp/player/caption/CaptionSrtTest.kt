package com.hymvp.player.caption

import org.junit.Assert.assertEquals
import org.junit.Test

class CaptionSrtTest {

    private fun entry(
        id: Int,
        startMs: Long,
        endMs: Long,
        source: String,
        translation: String = "",
        targetCode: String = "en",
    ) = CaptionEntry(
        id = id,
        startMs = startMs,
        endMs = endMs,
        source = source,
        translation = translation,
        targetCode = targetCode,
    )

    @Test
    fun srtTimeFormatsAndClampsNegativeValues() {
        assertEquals("00:00:00,000", CaptionSrt.srtTime(0))
        assertEquals("00:00:00,000", CaptionSrt.srtTime(-5))
        assertEquals("01:02:03,004", CaptionSrt.srtTime(3_723_004))
        assertEquals("10:00:00,000", CaptionSrt.srtTime(36_000_000))
    }

    @Test
    fun emptyInputProducesEmptyString() {
        assertEquals("", CaptionSrt.entriesToSrt(emptyList()))
        assertEquals("", CaptionSrt.entriesToSrt(listOf(entry(1, 0, 1_000, "  ", " "))))
    }

    @Test
    fun entriesAreSortedPaddedAndLabelled() {
        val out = CaptionSrt.entriesToSrt(
            listOf(
                entry(1, 5_000, 4_000, "后一句", "Later", "en"),
                entry(2, 1_000, 1_500, "前一句", "First", "en"),
            )
        )

        val expected = """
            1
            00:00:01,000 --> 00:00:02,200
            [EN] First
            前一句

            2
            00:00:05,000 --> 00:00:06,200
            [EN] Later
            后一句
        """.trimIndent() + "\n"
        assertEquals(expected, out)
    }

    @Test
    fun nearDuplicatesWithinWindowAreDropped() {
        val out = CaptionSrt.entriesToSrt(
            listOf(
                entry(1, 1_000, 2_000, "你好。", "Hi.", "en"),
                entry(2, 1_400, 2_400, "你好", "hi", "en"),
                entry(3, 1_800, 2_800, "你好。", "Hi.", "en"),
            )
        )

        assertEquals(2, out.split("\n\n").size)
        assertEquals(
            """
                1
                00:00:01,000 --> 00:00:02,200
                [EN] Hi.
                你好。

                2
                00:00:01,800 --> 00:00:03,000
                [EN] Hi.
                你好。
            """.trimIndent() + "\n",
            out,
        )
    }

    @Test
    fun sourceOnlyEntryOmitsTranslationLine() {
        val out = CaptionSrt.entriesToSrt(listOf(entry(1, 0, 2_000, "只有原文", "")))

        assertEquals("1\n00:00:00,000 --> 00:00:02,000\n只有原文\n", out)
    }

    @Test
    fun normalizeKeepsLettersAndDigitsOnly() {
        assertEquals("你好abc123", CaptionSrt.normalizeForCompare("你好， ABC-123！"))
    }
}
