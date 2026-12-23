package com.hymvp.player.caption

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SpeakerBudgetPolicyTest {
    @Test
    fun healthyBufferAbsorbsSoftOverrunAndKeepsFullMode() {
        val r = SpeakerBudgetPolicy.evaluate(
            level = SpeakerBudgetPolicy.FULL,
            badStreak = 0,
            goodStreak = 0,
            costMs = 878,
            audioMs = 5540,
            bufferAheadMs = 30_243,
        )
        assertEquals(SpeakerBudgetPolicy.FULL, r.level)
        assertEquals(0, r.badStreak)
        assertNull(r.reason)
    }

    @Test
    fun hardCostStillDegradesImmediatelyWithHealthyBuffer() {
        val r = SpeakerBudgetPolicy.evaluate(
            level = SpeakerBudgetPolicy.FULL,
            badStreak = 0,
            goodStreak = 0,
            costMs = 1708,
            audioMs = 5000,
            bufferAheadMs = 27_700,
        )
        assertEquals(SpeakerBudgetPolicy.LIGHT, r.level)
        assertEquals("hard-cost", r.reason)
    }

    @Test
    fun softOverrunDegradesOnlyWhenBufferIsLowTwiceInARow() {
        val first = SpeakerBudgetPolicy.evaluate(
            level = SpeakerBudgetPolicy.FULL,
            badStreak = 0,
            goodStreak = 0,
            costMs = 700,
            audioMs = 5500,
            bufferAheadMs = 4000,
        )
        assertEquals(SpeakerBudgetPolicy.FULL, first.level)
        assertEquals(1, first.badStreak)
        assertNull(first.reason)

        val second = SpeakerBudgetPolicy.evaluate(
            level = first.level,
            badStreak = first.badStreak,
            goodStreak = first.goodStreak,
            costMs = 700,
            audioMs = 5500,
            bufferAheadMs = 4000,
        )
        assertEquals(SpeakerBudgetPolicy.LIGHT, second.level)
        assertEquals("soft-cost", second.reason)
        assertEquals(0, second.badStreak)
    }

    @Test
    fun bufferThresholdIsExactAtSixSeconds() {
        val atThreshold = SpeakerBudgetPolicy.evaluate(
            level = SpeakerBudgetPolicy.FULL,
            badStreak = 1,
            goodStreak = 0,
            costMs = 700,
            audioMs = 5500,
            bufferAheadMs = SpeakerBudgetPolicy.SOFT_DEGRADE_MAX_BUFFER_MS,
        )
        assertEquals(SpeakerBudgetPolicy.FULL, atThreshold.level)
        assertEquals(0, atThreshold.badStreak)

        val below = SpeakerBudgetPolicy.evaluate(
            level = SpeakerBudgetPolicy.FULL,
            badStreak = 1,
            goodStreak = 0,
            costMs = 700,
            audioMs = 5500,
            bufferAheadMs = SpeakerBudgetPolicy.SOFT_DEGRADE_MAX_BUFFER_MS - 1,
        )
        assertEquals(SpeakerBudgetPolicy.LIGHT, below.level)
        assertEquals("soft-cost", below.reason)
    }

    @Test
    fun behindPlayheadDegradesImmediatelyAndCanFallToOff() {
        val one = SpeakerBudgetPolicy.evaluate(
            level = SpeakerBudgetPolicy.FULL,
            badStreak = 0,
            goodStreak = 0,
            costMs = 100,
            audioMs = 5000,
            bufferAheadMs = -300,
        )
        assertEquals(SpeakerBudgetPolicy.LIGHT, one.level)
        assertEquals("behind-playhead", one.reason)

        val two = SpeakerBudgetPolicy.evaluate(
            level = SpeakerBudgetPolicy.LIGHT,
            badStreak = 0,
            goodStreak = 0,
            costMs = 100,
            audioMs = 5000,
            bufferAheadMs = -300,
        )
        assertEquals(SpeakerBudgetPolicy.OFF, two.level)
        assertEquals("behind-playhead", two.reason)
    }

    @Test
    fun lightModeRecoversAfterEightGoodChecksWithHealthyBuffer() {
        var level = SpeakerBudgetPolicy.LIGHT
        var bad = 0
        var good = 0
        for (i in 1..7) {
            val r = SpeakerBudgetPolicy.evaluate(level, bad, good, costMs = 300, audioMs = 5500, bufferAheadMs = 30_000)
            assertEquals(SpeakerBudgetPolicy.LIGHT, r.level)
            assertEquals(i, r.goodStreak)
            level = r.level
            bad = r.badStreak
            good = r.goodStreak
        }
        val eighth = SpeakerBudgetPolicy.evaluate(level, bad, good, costMs = 300, audioMs = 5500, bufferAheadMs = 30_000)
        assertEquals(SpeakerBudgetPolicy.FULL, eighth.level)
        assertEquals("recovered", eighth.reason)
        assertEquals(0, eighth.goodStreak)
    }

    @Test
    fun firstUtteranceDetectedOnlyWithHealthyBuffer() {
        assertFalse(SpeakerBudgetPolicy.shouldDetectFirst(5_999))
        assertTrue(SpeakerBudgetPolicy.shouldDetectFirst(6_000))
        assertTrue(SpeakerBudgetPolicy.shouldDetectFirst(28_000))
    }

    @Test
    fun firstDetectCutsMustLeaveTwelveHundredMillisecondsPerChunk() {
        // 3.25 s first utterance with a ~0.94 s interjection tail is rejected.
        assertEquals(emptyList<Int>(), SpeakerBudgetPolicy.filterFirstDetectCuts(listOf(37_000), 0, 52_000))
        // 4 s utterance with a balanced 2 s + 2 s split is kept.
        assertEquals(listOf(32_000), SpeakerBudgetPolicy.filterFirstDetectCuts(listOf(32_000), 0, 64_000))
        // A valid first cut followed by an over-short tail keeps only the first.
        assertEquals(listOf(24_000), SpeakerBudgetPolicy.filterFirstDetectCuts(listOf(24_000, 64_000), 0, 80_000))
    }

    @Test
    fun recoveryDoesNotCountWhenCostOrBufferIsNotComfortable() {
        val lowBuffer = SpeakerBudgetPolicy.evaluate(
            level = SpeakerBudgetPolicy.LIGHT,
            badStreak = 0,
            goodStreak = 5,
            costMs = 300,
            audioMs = 5500,
            bufferAheadMs = SpeakerBudgetPolicy.RECOVER_MIN_BUFFER_MS - 1,
        )
        assertEquals(SpeakerBudgetPolicy.LIGHT, lowBuffer.level)
        assertEquals(0, lowBuffer.goodStreak)

        // LIGHT soft for 5.5 s = 550 ms; 80% threshold = 440 ms.
        val tooSlow = SpeakerBudgetPolicy.evaluate(
            level = SpeakerBudgetPolicy.LIGHT,
            badStreak = 0,
            goodStreak = 5,
            costMs = 441,
            audioMs = 5500,
            bufferAheadMs = 30_000,
        )
        assertEquals(SpeakerBudgetPolicy.LIGHT, tooSlow.level)
        assertEquals(0, tooSlow.goodStreak)
    }
}