package com.hymvp.player.caption

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CaptionTimelineCacheTest {

    private fun newCache(): CaptionTimelineCache {
        var next = 1
        return CaptionTimelineCache("test-media") { next++ }
    }

    @Test
    fun recordSentenceCreatesSentenceAndCard() {
        val cache = newCache()
        val r = cache.recordSentence(1_000, 3_000, "你好世界。", "zh")

        assertEquals(1, r.sentenceId)
        assertEquals(1, r.clauses.size)
        assertEquals(1, r.clauses[0].sentenceId)
        assertEquals("你好世界。", r.clauses[0].source)
        assertEquals(1_000, r.clauses[0].startMs)
        assertEquals(3_000, r.clauses[0].endMs)
        assertEquals(1, cache.sentenceCount())
        assertEquals(1, cache.sourceCount())
    }

    @Test
    fun overlappingCardsAreReplacedAndReported() {
        val cache = newCache()
        val first = cache.recordSentence(1_000, 4_000, "第一句话。", "zh")
        val firstCardId = first.clauses[0].id

        val second = cache.recordSentence(3_800, 6_000, "第二句话。", "zh")

        assertTrue(second.removedIds.contains(firstCardId))
        assertEquals(1, cache.sourceCount())
        assertEquals(1, cache.sentenceCount())
        assertEquals("第二句话。", cache.snapshot(TARGET_LANGS[1])[0].source)
    }

    @Test
    fun touchingBoundariesDoNotRemovePreviousCard() {
        val cache = newCache()
        cache.recordSentence(0, 2_000, "第一句。", "zh")
        val second = cache.recordSentence(2_000, 4_000, "第二句。", "zh")

        assertTrue(second.removedIds.isEmpty())
        assertEquals(2, cache.sourceCount())
    }

    @Test
    fun reRecognizedSentenceReusesTranslationWithinWindow() {
        val cache = newCache()
        val first = cache.recordSentence(10_000, 12_000, "同一句话。", "zh")
        cache.putTranslation(first.sentenceId, "en", "Same line.")

        val second = cache.recordSentence(10_100, 12_100, "同一句话。", "zh")

        assertEquals("Same line.", cache.getTranslation(second.sentenceId, "en"))
        assertTrue(cache.allTranslated("en"))
        assertEquals(1, cache.sentenceCount())
    }

    @Test
    fun previousSentenceTextOnlyUsedWithinContextGap() {
        val near = newCache()
        near.recordSentence(0, 5_000, "上一句。", "zh")
        val b = near.recordSentence(13_000, 15_000, "当前句。", "zh")
        assertEquals("上一句。", near.previousSentenceText(b.sentenceId))

        val far = newCache()
        far.recordSentence(0, 5_000, "上一句。", "zh")
        val farB = far.recordSentence(13_001, 15_000, "当前句。", "zh")
        assertEquals("", far.previousSentenceText(farB.sentenceId))
    }

    @Test
    fun markProcessedMergesSmallGapsAndTracksCoverage() {
        val cache = newCache()
        cache.markProcessed(0, 1_000)
        cache.markProcessed(1_220, 2_000)

        assertEquals(2_000L, cache.coveredUntil(500))
        assertTrue(cache.covers(0, 2_000))
        assertFalse(cache.covers(0, 2_001))
    }

    @Test
    fun markProcessedKeepsSeparateRangesAcrossWideGap() {
        val cache = newCache()
        cache.markProcessed(0, 1_000)
        cache.markProcessed(1_221, 2_000)

        assertEquals(-1L, cache.coveredUntil(1_100))
        assertEquals(1_000L, cache.processedEndNear(1_100, 1_500))
        assertFalse(cache.covers(0, 1_500))
        assertEquals(2_000L, cache.coveredUntil(1_500))
    }

    @Test
    fun eofSentinelCoversWholeTimeline() {
        val cache = newCache()
        cache.markProcessed(0, CaptionTimelineCache.EOF_SENTINEL)

        assertTrue(cache.hasEof())
        assertTrue(cache.coversWholeTimeline())
        assertTrue(cache.coversToEof(900_000))
        assertEquals(CaptionTimelineCache.EOF_SENTINEL, cache.coveredUntil(123_456))
    }

    @Test
    fun translationCoverageIsPerSentenceAndTarget() {
        val cache = newCache()
        val a = cache.recordSentence(0, 2_000, "第一句。", "zh")
        val b = cache.recordSentence(3_000, 5_000, "第二句。", "zh")

        assertFalse(cache.allTranslated("en"))
        val pending = cache.sourcesInRange(0, 3_500, "en")
        assertEquals(listOf(a.sentenceId, b.sentenceId), pending.map { it.id })

        cache.putTranslation(a.sentenceId, "en", "One.")
        assertEquals(listOf(b.sentenceId), cache.sourcesInRange(0, 3_500, "en").map { it.id })
        assertFalse(cache.allTranslated("en"))

        cache.putTranslation(b.sentenceId, "en", "Two.")
        assertTrue(cache.allTranslated("en"))
        assertTrue(cache.sourcesInRange(0, 6_000, "en").isEmpty())
        assertTrue(cache.sourcesInRange(0, 6_000, "ja").isNotEmpty())
    }

    @Test
    fun snapshotCarriesSharedSentenceTranslation() {
        val cache = newCache()
        val a = cache.recordSentence(0, 2_000, "第一句。", "zh")
        cache.recordSentence(3_000, 5_000, "第二句。", "zh")
        cache.putTranslation(a.sentenceId, "en", "One.")

        val en = TARGET_LANGS.first { it.code == "en" }
        val snap = cache.snapshot(en)

        assertEquals(2, snap.size)
        assertEquals("One.", snap[0].translation)
        assertEquals("", snap[1].translation)
        assertEquals("EN", snap[0].targetLabel)
        assertEquals("en", snap[0].targetCode)
    }

    @Test
    fun firstSourceLookupsRespectLeadAndGrace() {
        val cache = newCache()
        cache.recordSentence(10_000, 12_000, "当前句。", "zh")
        cache.recordSentence(20_000, 22_000, "下一句。", "zh")

        val hit = cache.firstSourceAtOrAfter(11_000)
        assertEquals("当前句。", hit?.source)
        assertNull(cache.firstSourceAtOrAfter(30_000))

        assertEquals("当前句。", cache.firstSourceIn(9_600, 500, 500)?.source)
        assertNull(cache.firstSourceIn(9_000, 500, 500))
    }

    @Test
    fun clearDropsEverything() {
        val cache = newCache()
        cache.recordSentence(0, 2_000, "句子。", "zh").let { cache.putTranslation(it.sentenceId, "en", "Line.") }
        cache.markProcessed(0, 2_000)

        cache.clear()

        assertEquals(0, cache.sentenceCount())
        assertEquals(0, cache.sourceCount())
        assertFalse(cache.allTranslated("en"))
        assertEquals(-1L, cache.coveredUntil(0))
    }
}
