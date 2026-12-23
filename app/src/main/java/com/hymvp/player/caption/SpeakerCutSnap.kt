package com.hymvp.player.caption

import kotlin.math.abs
import kotlin.math.sqrt

/** One quiet candidate near a raw CAM++ boundary, ranked by pause quality. */
internal data class SpeakerCutCandidate(val center: Int, val score: Double)

/**
 * Finds quiet energy valleys near a raw CAM++ speaker-change point.
 *
 * A single minimum-energy 20 ms frame can land on a short consonant closure
 * inside a word, cutting off a tail syllable. Contiguous quiet runs are scored
 * by width x depth with a distance penalty. Because a sentence-internal pause
 * can be longer than the actual turn pause (e.g. after a short leading "好，"),
 * [SpeakerChangeDetector] verifies the top candidates with local CAM++ speaker
 * embeddings instead of trusting energy width alone.
 */
internal object SpeakerCutSnap {
    private const val SAMPLE_RATE = 16000
    private const val FRAME_SAMPLES = 320          // 20 ms
    private const val HOP_SAMPLES = 160            // 10 ms
    // CAM++ window-grid phase after seek can put the raw cut up to ~0.5 s
    // before the real turn pause; 600 ms reaches that pause without pulling in
    // unrelated sentence pauses far away.
    private const val RADIUS_SAMPLES = 600 * SAMPLE_RATE / 1000
    private const val QUIET_RATIO = 0.70f
    private const val MAX_CANDIDATES = 2

    fun snap(audio: FloatArray, cut: Int, from: Int, to: Int): Int? =
        candidates(audio, cut, from, to, 1).firstOrNull()

    fun candidates(
        audio: FloatArray,
        cut: Int,
        from: Int,
        to: Int,
        maxCount: Int = MAX_CANDIDATES,
    ): List<Int> {
        val safeFrom = from.coerceIn(0, audio.size)
        val safeTo = to.coerceIn(0, audio.size)
        if (safeTo - safeFrom < FRAME_SAMPLES) return emptyList()
        val minCut = safeFrom + FRAME_SAMPLES
        val maxCut = safeTo - FRAME_SAMPLES
        if (minCut >= maxCut) return emptyList()

        val lo = maxOf(minCut, cut - RADIUS_SAMPLES)
        val hi = minOf(maxCut, cut + RADIUS_SAMPLES)
        if (hi < lo) return emptyList()

        val positions = ArrayList<Int>()
        val levels = ArrayList<Float>()
        var p = lo
        while (p <= hi) {
            positions.add(p)
            levels.add(rms(audio, p, p + FRAME_SAMPLES))
            p += HOP_SAMPLES
        }
        if (positions.isEmpty()) return emptyList()
        val mean = levels.average().toFloat()
        if (mean <= 1e-6f) return emptyList()
        val quietThreshold = mean * QUIET_RATIO

        val found = ArrayList<SpeakerCutCandidate>()
        var i = 0
        while (i < levels.size) {
            if (levels[i] > quietThreshold) {
                i++
                continue
            }
            var j = i
            var sum = 0.0
            while (j < levels.size && levels[j] <= quietThreshold) {
                sum += levels[j]
                j++
            }
            val frames = j - i
            val avg = (sum / frames).toFloat()
            val center = (positions[i] + positions[j - 1] + FRAME_SAMPLES) / 2
            // Width rewards real pauses; depth rewards genuinely quiet ones.
            // Distance keeps a deep-but-irrelevant pause (e.g. after a short
            // leading "好，") from crowding out the candidate near the turn.
            val distance = abs(center - cut)
            val distancePenalty = 1.0 + distance.toDouble() / RADIUS_SAMPLES
            val score = frames * (mean - avg).toDouble() / distancePenalty
            found.add(SpeakerCutCandidate(center, score))
            i = j
        }
        if (found.isEmpty()) return emptyList()
        found.sortWith(compareByDescending<SpeakerCutCandidate> { it.score }.thenBy { abs(it.center - cut) })
        return found.take(maxCount.coerceAtLeast(1)).map { it.center }
    }

    private fun rms(audio: FloatArray, from: Int, to: Int): Float {
        var sum = 0.0
        for (i in from until to) {
            val v = audio[i]
            sum += v * v
        }
        return sqrt(sum / (to - from).coerceAtLeast(1)).toFloat()
    }
}