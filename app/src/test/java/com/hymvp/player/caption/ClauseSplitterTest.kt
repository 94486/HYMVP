package com.hymvp.player.caption

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ClauseSplitterTest {

    @Test
    fun charUnitsCountsCjkAsOneLatinAsHalfAndPunctuationAsZero() {
        assertEquals(1.0, ClauseSplitter.charUnits('中'), 0.0)
        assertEquals(0.5, ClauseSplitter.charUnits('a'), 0.0)
        assertEquals(0.0, ClauseSplitter.charUnits('，'), 0.0)
        assertEquals(2.0, ClauseSplitter.units("中a，b"), 0.0)
    }

    @Test
    fun shortSentenceStaysOnOneCard() {
        val text = "今天天气很好。"
        assertEquals(listOf(text), ClauseSplitter.splitForDisplay(text, 2_000))
    }

    @Test
    fun longSentenceSplitsIntoBalancedCardsWithoutLosingText() {
        val text = "今天早上我起床以后先洗漱了一下，然后去厨房做了一份简单的早餐，" +
            "吃完以后就出门赶地铁上班了，结果路上还遇到了堵车，差一点就迟到了。"
        val cards = ClauseSplitter.splitForDisplay(text, 9_000)

        assertTrue("expected more than one card, got $cards", cards.size >= 2)
        assertEquals(text, cards.joinToString(""))
        for (card in cards) {
            assertTrue("card too long: $card", ClauseSplitter.units(card) <= 34.0 + 1e-6)
        }
    }

    @Test
    fun splitTimedMergesTinyLeadingClause() {
        val cards = ClauseSplitter.splitTimed("好的。我们今天开始上课。", 1_250)

        assertEquals(listOf("好的。我们今天开始上课。"), cards)
    }

    @Test
    fun splitTimedKeepsLongRunOnSplit() {
        val text = "今天早上我起床以后先洗漱了一下，然后去厨房做了一份简单的早餐，" +
            "吃完以后就出门赶地铁上班了，结果路上还遇到了堵车，差一点就迟到了。"
        val cards = ClauseSplitter.splitTimed(text, 12_000)

        assertTrue(cards.size >= 2)
    }

    @Test
    fun allocateTimesIsContiguousAndCoversWholeRange() {
        val times = ClauseSplitter.allocateTimes(1_000, 5_000, listOf("第一句话。", "第二句话。"))

        assertEquals(2, times.size)
        assertEquals(1_000L, times[0].first)
        assertEquals(5_000L, times[1].second)
        for (i in 1 until times.size) {
            assertEquals(times[i - 1].second, times[i].first)
        }
        for ((start, end) in times) {
            assertTrue(end > start)
        }
    }

    @Test
    fun allocateTimesNeverCollapsesVeryShortRange() {
        val times = ClauseSplitter.allocateTimes(0, 0, listOf("一", "二", "三"))

        assertEquals(3, times.size)
        assertTrue(times.all { it.second > it.first })
        assertEquals(0L, times.first().first)
        assertTrue(times.last().second >= 120L)
    }

    @Test
    fun displayDurationIsClampedForUiPacing() {
        assertEquals(1_800L, ClauseSplitter.displayDurationMs("好", ""))
        val long = ClauseSplitter.displayDurationMs("今天早上我起床以后先洗漱了一下，然后去厨房做了一份简单的早餐。", "Long English translation line here.")
        assertEquals(6_500L, long)
    }
}
