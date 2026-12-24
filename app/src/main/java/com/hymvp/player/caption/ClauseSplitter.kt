package com.hymvp.player.caption

import kotlin.math.max

/**
 * Shared reading-unit logic for the offline preprocessor. Splits a finished
 * utterance into sentence/phrase cards of ~15 CJK characters (or ~30 Latin
 * letters), preferring punctuation boundaries. Each card is shown whole.
 */
object ClauseSplitter {
    const val CLAUSE_UNITS = 15.0

    fun charUnits(c: Char): Double = when {
        c.code in 0x3400..0x9FFF || c.code in 0x3040..0x30FF || c.code in 0xAC00..0xD7AF -> 1.0
        c.isLetterOrDigit() -> 0.5
        else -> 0.0
    }

    fun units(text: String): Double {
        var u = 0.0
        for (c in text) u += charUnits(c)
        return u
    }

    fun split(text: String): List<String> {
        val out = ArrayList<String>()
        var rest = text.trim()
        var guard = 0
        while (rest.isNotEmpty() && guard++ < 48) {
            // 1) A complete sentence that is not overly long becomes one card.
            var strongEnd = -1
            var strongUnits = 0.0
            for (i in rest.indices) {
                val c = rest[i]
                var candidate = -1
                if (c in "。！？!?；;…\n") {
                    if (units(rest.substring(0, i)) >= 1.0) candidate = i + 1
                } else if (c == '.') {
                    val end = i + 1
                    val boundary = end == rest.length || rest[end].isWhitespace()
                    if (boundary && units(rest.substring(0, i)) >= 3.0) candidate = end
                }
                if (candidate > 0) {
                    strongEnd = candidate
                    strongUnits = units(rest.substring(0, candidate))
                    break
                }
            }
            if (strongEnd > 0 && strongUnits <= CLAUSE_UNITS * 2.0) {
                val piece = rest.substring(0, strongEnd).trim()
                if (piece.isNotEmpty()) out.add(piece)
                rest = rest.substring(strongEnd).trimStart()
                continue
            }

            val total = units(rest)
            if (total <= CLAUSE_UNITS * 1.55) {
                val piece = rest.trim()
                if (piece.isNotEmpty()) out.add(piece)
                break
            }

            // 2) Long run-on: choose a comma/space near the target reading unit.
            var acc = 0.0
            var soft = -1
            for (i in rest.indices) {
                val c = rest[i]
                if (c in "，,、：:" || c.isWhitespace()) {
                    if (acc >= CLAUSE_UNITS * 0.6 && acc <= CLAUSE_UNITS * 1.6) {
                        soft = i + 1
                        break
                    }
                }
                acc += charUnits(c)
                if (acc > CLAUSE_UNITS * 1.7) break
            }
            val cut = if (soft > 0) soft else {
                var u = 0.0
                var hard = rest.length
                for (i in rest.indices) {
                    u += charUnits(rest[i])
                    if (u >= CLAUSE_UNITS) {
                        hard = i + 1
                        break
                    }
                }
                hard
            }
            val piece = rest.substring(0, cut).trim()
            if (piece.isNotEmpty()) out.add(piece)
            rest = rest.substring(cut).trimStart()
        }
        return if (out.isEmpty() && text.isNotBlank()) listOf(text.trim()) else out
    }

    /**
     * 0.5.0 display rule: a complete semantic sentence stays on one card. Only
     * sentences too long for two comfortable lines are split into balanced cards
     * at punctuation boundaries; those cards share the sentence's translation.
     *
     * When [durationMs] > 0 the partition also prefers every card to last at
     * least [MIN_CARD_DISPLAY_MS], so a long sentence does not flash a tiny tail
     * card (e.g. "...，好了。") for a fraction of a second.
     */
    fun splitForDisplay(text: String, durationMs: Long = 0L): List<String> {
        val clean = text.trim()
        if (clean.isEmpty()) return emptyList()
        val totalUnits = units(clean)
        if (totalUnits <= SENTENCE_CARD_MAX_UNITS) return listOf(clean)
        val parts = split(clean).toMutableList()
        if (parts.size <= 1) return parts
        val n = parts.size
        val u = DoubleArray(n) { units(parts[it]) }
        val pref = DoubleArray(n + 1)
        for (i in 0 until n) pref[i + 1] = pref[i] + u[i]
        val total = pref[n]

        // Greedy gives the minimum number of contiguous cards under the unit cap.
        var kMin = 1
        var acc = 0.0
        for (i in 0 until n) {
            if (acc + u[i] > SENTENCE_CARD_MAX_UNITS + 1e-6 && acc > 0.0) {
                kMin++
                acc = 0.0
            }
            acc += u[i]
        }
        val duration = durationMs.coerceAtLeast(0L)
        val minUnits = if (duration > 0L) total * MIN_CARD_DISPLAY_MS / duration.toDouble() else 0.0
        val target = total / kMin.coerceAtLeast(1)

        // DP over contiguous parts: minimize squared deviation from the balanced
        // target, with a heavy soft penalty for cards shorter than minUnits.
        val dp = Array(kMin + 1) { DoubleArray(n + 1) { Double.MAX_VALUE } }
        val prev = Array(kMin + 1) { IntArray(n + 1) { -1 } }
        dp[0][0] = 0.0
        for (k in 1..kMin) {
            for (j in 1..n) {
                for (i in k - 1 until j) {
                    if (dp[k - 1][i] == Double.MAX_VALUE) continue
                    val gu = pref[j] - pref[i]
                    if (gu > SENTENCE_CARD_MAX_UNITS + 1e-6) continue
                    var cost = (gu - target) * (gu - target)
                    if (minUnits > 0.0 && gu < minUnits) {
                        cost += 10_000.0 * (minUnits - gu) * (minUnits - gu)
                    }
                    val cand = dp[k - 1][i] + cost
                    if (cand < dp[k][j]) {
                        dp[k][j] = cand
                        prev[k][j] = i
                    }
                }
            }
        }
        if (dp[kMin][n] == Double.MAX_VALUE) return parts
        val bounds = ArrayList<Int>(kMin + 1)
        var j = n
        var k = kMin
        bounds.add(n)
        while (k > 0) {
            val i = prev[k][j]
            if (i < 0) return parts
            bounds.add(i)
            j = i
            k--
        }
        bounds.reverse()
        val out = ArrayList<String>(kMin)
        for (i in 0 until bounds.size - 1) {
            val piece = joinTextParts(parts, bounds[i], bounds[i + 1])
            if (piece.isNotEmpty()) out.add(piece)
        }
        return if (out.isEmpty()) parts else out
    }

    private fun joinTextParts(parts: List<String>, from: Int, toExclusive: Int): String {
        var acc = parts[from].trim()
        for (i in from + 1 until toExclusive) acc = joinText(acc, parts[i])
        return acc
    }

    /**
     * Splits and merges pieces for a speech interval of [durationMs] so no card
     * flashes briefly. A very short sentence ("好的。") is joined with the next
     * clause instead of becoming a 0.4 s card; overly long run-ons stay split.
     */
    fun splitTimed(text: String, durationMs: Long): List<String> {
        val parts = split(text).toMutableList()
        if (parts.size <= 1) return parts
        var changed = true
        while (changed && parts.size > 1) {
            changed = false
            val total = parts.sumOf { pieceWeight(it) }.coerceAtLeast(0.001)
            for (i in parts.indices) {
                val est = durationMs * pieceWeight(parts[i]) / total
                if (est >= MIN_CARD_MS) continue
                val mergeWithNext = i < parts.lastIndex &&
                    units(parts[i]) + units(parts[i + 1]) <= MAX_MERGED_UNITS
                val mergeWithPrev = i > 0 &&
                    units(parts[i - 1]) + units(parts[i]) <= MAX_MERGED_UNITS
                when {
                    mergeWithNext -> {
                        parts[i] = joinText(parts[i], parts[i + 1])
                        parts.removeAt(i + 1)
                        changed = true
                        break
                    }
                    mergeWithPrev -> {
                        parts[i - 1] = joinText(parts[i - 1], parts[i])
                        parts.removeAt(i)
                        changed = true
                        break
                    }
                }
            }
        }
        return parts
    }

    /**
     * Distributes [startMs, endMs] across clauses by reading weight, giving
     * punctuation a small pause bonus so a following clause does not appear
     * before the speaker has actually reached it. Returns inclusive ranges.
     */
    fun allocateTimes(startMs: Long, endMs: Long, clauses: List<String>): List<Pair<Long, Long>> {
        if (clauses.isEmpty()) return emptyList()
        // Guarantee at least 120 ms total and at least 1 ms per card so a zero/very
        // short ASR segment with several clauses can never make coerceIn throw.
        val safeEnd = maxOf(endMs, startMs + maxOf(120L, clauses.size.toLong()))
        val totalDur = safeEnd - startMs
        val weights = clauses.map { pieceWeight(it) }
        val totalWeight = weights.sum().coerceAtLeast(0.001)
        val out = ArrayList<Pair<Long, Long>>(clauses.size)
        var cursor = 0.0
        var prevEnd = startMs
        for (i in clauses.indices) {
            cursor += weights[i]
            val end = if (i == clauses.lastIndex) {
                safeEnd.coerceAtLeast(prevEnd + 1)
            } else {
                val raw = startMs + (totalDur * (cursor / totalWeight)).toLong()
                raw.coerceIn(prevEnd + 1, safeEnd - (clauses.size - 1 - i))
            }
            out.add(prevEnd to end)
            prevEnd = end
        }
        return out
    }

    private fun pieceWeight(text: String): Double {
        val u = units(text).coerceAtLeast(0.5)
        val tail = text.trimEnd().lastOrNull() ?: return u
        val pause = when (tail) {
            '。', '！', '？', '!', '?', '；', ';', '…', '.' -> 0.8
            '，', ',', '、', '：', ':' -> 0.35
            else -> 0.0
        }
        return u + pause
    }

    private fun joinText(a: String, b: String): String {
        val x = a.trim()
        val y = b.trim()
        if (x.isEmpty()) return y
        if (y.isEmpty()) return x
        val needSpace = x.last().let { it.isLetterOrDigit() && it.code < 0x2E80 } &&
            y.first().let { it.isLetterOrDigit() && it.code < 0x2E80 }
        return if (needSpace) "$x $y" else x + y
    }

    /** Comfortable reading time for a bilingual card, clamped for UI pacing. */
    fun displayDurationMs(source: String, translation: String): Long {
        val a = readingSeconds(source)
        val b = if (translation.isBlank()) 0.0 else readingSeconds(translation)
        val ms = 600L + (max(a, b) * 1000.0).toLong()
        return ms.coerceIn(1800L, 6500L)
    }

    private const val MIN_CARD_MS = 950L
    /** Bilingual cards shorter than this flash too fast to read. */
    const val MIN_CARD_DISPLAY_MS = 1600L
    private const val MAX_MERGED_UNITS = 26.0
    /** Two lines hold roughly 30–36 CJK characters; longer sentences are split. */
    private const val SENTENCE_CARD_MAX_UNITS = 34.0
    private const val TAG = "ClauseSplitter"

    private fun readingSeconds(text: String): Double {
        var cjk = 0
        var other = 0
        for (c in text) {
            when {
                c.code in 0x3400..0x9FFF || c.code in 0x3040..0x30FF || c.code in 0xAC00..0xD7AF -> cjk++
                c.isLetterOrDigit() -> other++
            }
        }
        return cjk / 4.5 + other / 18.0
    }
}