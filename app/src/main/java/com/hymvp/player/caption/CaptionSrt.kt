package com.hymvp.player.caption

import java.util.Locale
import kotlin.math.abs

/**
 * Pure SRT export helpers. Kept free of Android dependencies so the ordering,
 * de-duplication and timestamp rules stay unit-tested.
 */
object CaptionSrt {
    private const val DEDUP_WINDOW_MS = 400L
    private const val MIN_CARD_MS = 1200L

    fun normalizeForCompare(s: String): String {
        val sb = StringBuilder()
        for (c in s) {
            if (c.isLetterOrDigit()) sb.append(c.lowercaseChar())
        }
        return sb.toString()
    }

    fun srtTime(ms: Long): String {
        val t = ms.coerceAtLeast(0)
        val h = t / 3600000
        val m = (t % 3600000) / 60000
        val s = (t % 60000) / 1000
        val milli = t % 1000
        return String.format(Locale.US, "%02d:%02d:%02d,%03d", h, m, s, milli)
    }

    /**
     * Seeks can add captions slightly out of insertion order around overlap points:
     * always sort by time, then drop exact/near duplicate cards at the same spot.
     * Every card is padded to at least [MIN_CARD_MS] for readability.
     */
    fun entriesToSrt(entries: List<CaptionEntry>): String {
        val sb = StringBuilder()
        var index = 1
        var lastKey = ""
        var lastStart = Long.MIN_VALUE
        for (e in entries.sortedWith(compareBy({ it.startMs }, { it.endMs }))) {
            val src = e.source.trim()
            val dst = e.translation.trim()
            if (src.isEmpty() && dst.isEmpty()) continue
            val key = normalizeForCompare(src) + "|" + normalizeForCompare(dst)
            if (key == lastKey && abs(e.startMs - lastStart) <= DEDUP_WINDOW_MS) continue
            lastKey = key
            lastStart = e.startMs
            val label = TARGET_LANGS.firstOrNull { it.code == e.targetCode }?.label.orEmpty()
            sb.append(index++).append('\n')
            sb.append(srtTime(e.startMs)).append(" --> ")
                .append(srtTime(maxOf(e.endMs, e.startMs + MIN_CARD_MS))).append('\n')
            if (dst.isNotEmpty()) sb.append('[').append(label).append("] ").append(dst).append('\n')
            sb.append(src).append("\n\n")
        }
        return sb.toString().trimEnd() + if (sb.isNotEmpty()) "\n" else ""
    }
}
