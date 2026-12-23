package com.hymvp.player.caption

/**
 * Pure cost governor for CAM++ speaker detection (producer thread only).
 *
 * Level 0 = FULL (1.2 s windows + 3 boundary offsets)
 * Level 1 = LIGHT (centre offset only, longer utterances)
 * Level 2 = OFF (legacy no-speaker merge)
 *
 * A slow check is only allowed to cost speaker-turn quality when preprocessing
 * actually lacks lookahead. On a healthy buffer, a 0.8 s check on a 5.5 s
 * utterance is harmless (17x faster than playback) and must not force a 6-core
 * Snapdragon into permanent LIGHT mode. Hard overruns and falling behind the
 * playhead still degrade immediately.
 */
internal data class SpeakerBudgetResult(
    val level: Int,
    val badStreak: Int,
    val goodStreak: Int,
    val reason: String?,
)

internal object SpeakerBudgetPolicy {
    const val FULL = 0
    const val LIGHT = 1
    const val OFF = 2

    const val FULL_SOFT_MS = 600L
    const val LIGHT_SOFT_MS = 400L
    /** Soft overruns are absorbed while lookahead is at least this large. */
    const val SOFT_DEGRADE_MAX_BUFFER_MS = 6_000L
    const val BEHIND_PLAYHEAD_MS = -200L
    const val RECOVER_COST_RATIO = 0.8
    const val RECOVER_MIN_BUFFER_MS = 6_000L
    const val RECOVER_GOOD_STREAK = 8
    const val FIRST_DETECT_MIN_BUFFER_MS = 6_000L
    /** First-utterance cuts must leave enough audio for stable short-chunk ASR. */
    const val FIRST_DETECT_MIN_CHUNK_MS = 1_200L

    /**
     * The first utterance of a session/seek normally skips CAM++ to keep the
     * opening caption fast. With healthy lookahead (>= 6 s) detection is
     * hidden from the viewer and avoids merging the first speaker turn.
     */
    fun shouldDetectFirst(bufferAheadMs: Long): Boolean =
        bufferAheadMs >= FIRST_DETECT_MIN_BUFFER_MS

    /**
     * Drops first-utterance cuts that would leave a sub-1.2 s chunk. Very short
     * isolated interjections can be misrecognized (e.g. "是啊" -> "错是的"),
     * so a merged correct caption is preferable to a split wrong one.
     */
    fun filterFirstDetectCuts(
        cuts: List<Int>,
        speechFrom: Int,
        usable: Int,
        sampleRate: Int = 16_000,
    ): List<Int> {
        if (cuts.isEmpty()) return cuts
        val minSamples = (FIRST_DETECT_MIN_CHUNK_MS * sampleRate / 1000).toInt()
        val out = ArrayList<Int>(cuts.size)
        var prev = speechFrom
        for (c in cuts) {
            if (c - prev >= minSamples && usable - c >= minSamples) {
                out.add(c)
                prev = c
            }
        }
        return out
    }

    fun softBudgetMs(level: Int, audioMs: Long): Long {
        return if (level == FULL) {
            maxOf(FULL_SOFT_MS, (audioMs * 0.12).toLong())
        } else {
            maxOf(LIGHT_SOFT_MS, (audioMs * 0.10).toLong())
        }
    }

    fun evaluate(
        level: Int,
        badStreak: Int,
        goodStreak: Int,
        costMs: Long,
        audioMs: Long,
        bufferAheadMs: Long,
    ): SpeakerBudgetResult {
        val soft = softBudgetMs(level, audioMs)
        val hard = costMs >= soft * 2 || bufferAheadMs < BEHIND_PLAYHEAD_MS
        var next = level
        var nextBad = badStreak
        var nextGood = goodStreak
        var reason: String? = null

        when {
            hard -> {
                next = (level + 1).coerceAtMost(OFF)
                reason = if (bufferAheadMs < BEHIND_PLAYHEAD_MS) "behind-playhead" else "hard-cost"
                nextBad = 0
                nextGood = 0
            }
            costMs > soft -> {
                nextGood = 0
                if (bufferAheadMs >= SOFT_DEGRADE_MAX_BUFFER_MS) {
                    // Healthy lookahead absorbs the overrun without losing FULL quality.
                    nextBad = 0
                } else {
                    nextBad++
                    if (nextBad >= 2) {
                        next = (level + 1).coerceAtMost(OFF)
                        reason = "soft-cost"
                        nextBad = 0
                    }
                }
            }
            else -> {
                nextBad = 0
                if (level == LIGHT &&
                    costMs <= (soft * RECOVER_COST_RATIO).toLong() &&
                    bufferAheadMs >= RECOVER_MIN_BUFFER_MS
                ) {
                    nextGood++
                    if (nextGood >= RECOVER_GOOD_STREAK) {
                        next = FULL
                        reason = "recovered"
                        nextGood = 0
                    }
                } else {
                    nextGood = 0
                }
            }
        }
        return SpeakerBudgetResult(next, nextBad, nextGood, reason)
    }
}