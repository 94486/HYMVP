package com.hymvp.player.caption

import java.util.TreeMap

/** One complete semantic sentence produced by the segmentation layer. */
data class SourceSentence(
    val id: Int,
    val startMs: Long,
    val endMs: Long,
    val text: String,
    val lang: String,
)

/** One display card; long sentences may produce several cards sharing [sentenceId]. */
data class SourceCaption(
    val id: Int,
    val sentenceId: Int = id,
    val startMs: Long,
    val endMs: Long,
    val source: String,
    val lang: String,
)

data class CacheRecordResult(
    val clauses: List<SourceCaption>,
    val removedIds: List<Int>,
    val sentenceId: Int = -1,
)

/**
 * Per-media timeline cache with a sentence layer between ASR and translation.
 *
 *  - sentences: complete semantic units (one speaker turn / sentence), the unit
 *    sent to translation and cached per target language
 *  - clauses/cards: display cards split from a sentence only when it is too long
 *  - processed audio ranges: used to decide whether a seek needs decoding again
 *
 * Translation is keyed by (sentence id, target language); every display card of
 * a sentence shares its sentence translation.
 */
class CaptionTimelineCache(
    val mediaKey: String,
    private val allocateId: () -> Int,
) {
    private val lock = Any()
    private val sentences = ArrayList<SourceSentence>()
    private val sources = ArrayList<SourceCaption>()
    private val translations = HashMap<String, String>()

    /** Sorted, merged intervals [startMs, endMs] of audio already decoded + VAD'd. */
    private val ranges = ArrayList<LongArray>()

    fun recordSentence(startMs: Long, endMs: Long, text: String, lang: String): CacheRecordResult {
        synchronized(lock) {
            val duration = (endMs - startMs).coerceAtLeast(120L)
            val clauses = ClauseSplitter.splitForDisplay(text, duration)
            if (clauses.isEmpty()) return CacheRecordResult(emptyList(), emptyList())
            val times = ClauseSplitter.allocateTimes(startMs, endMs, clauses)

            val removed = ArrayList<Int>()
            val oldOverlapping = ArrayList<SourceCaption>()
            val it = sources.iterator()
            while (it.hasNext()) {
                val old = it.next()
                // Remove only cards that genuinely overlap the re-recognized
                // region (same rule as before: touching boundaries do not count).
                val overlapMs = minOf(old.endMs, endMs) - maxOf(old.startMs, startMs)
                if (overlapMs > OVERLAP_REMOVE_MIN_MS) {
                    removed.add(old.id)
                    oldOverlapping.add(old)
                    it.remove()
                }
            }

            val sid = allocateId()
            val sentence = SourceSentence(sid, startMs, endMs, text, lang)
            sentences.add(sentence)

            // Preserve translations when a boundary sentence is re-recognized after
            // a seek: match by text and near-identical start time.
            val oldSentenceIds = oldOverlapping.map { it.sentenceId }.toSet()
            val reusableOld = oldSentenceIds.mapNotNull { oldSid -> sentences.firstOrNull { it.id == oldSid } }
                .firstOrNull { it.text == text && kotlin.math.abs(it.startMs - startMs) <= REBOUND_MATCH_MS }
            if (reusableOld != null) {
                for ((k, v) in translations.entries.toList()) {
                    if (k.startsWith("${reusableOld.id}|")) {
                        translations["$sid|${k.substringAfter('|')}"] = v
                    }
                }
            }

            val created = ArrayList<SourceCaption>(clauses.size)
            for (i in clauses.indices) {
                val (s, e) = times[i]
                val cap = SourceCaption(
                    id = allocateId(),
                    sentenceId = sid,
                    startMs = s,
                    endMs = e,
                    source = clauses[i],
                    lang = lang,
                )
                created.add(cap)
                sources.add(cap)
            }

            // Drop sentences which lost all their cards to this re-recognition,
            // unless their translation was just reused for the new sentence.
            val liveSentenceIds = sources.mapTo(HashSet()) { it.sentenceId }
            val oldIt = sentences.iterator()
            while (oldIt.hasNext()) {
                val old = oldIt.next()
                if (old.id == sid) continue
                if (old.id in oldSentenceIds && old.id !in liveSentenceIds) {
                    oldIt.remove()
                    translations.keys.removeAll { it.startsWith("${old.id}|") }
                }
            }

            sources.sortBy { it.startMs }
            sentences.sortBy { it.startMs }
            while (sources.size > MAX_SOURCES) {
                val gone = sources.removeAt(0)
                if (sources.none { it.sentenceId == gone.sentenceId }) {
                    sentences.removeAll { it.id == gone.sentenceId }
                    translations.keys.removeAll { it.startsWith("${gone.sentenceId}|") }
                }
            }
            return CacheRecordResult(created, removed, sid)
        }
    }

    /** Backwards-compatible entry point; treats the utterance as one sentence. */
    fun recordUtterance(startMs: Long, endMs: Long, text: String, lang: String): CacheRecordResult =
        recordSentence(startMs, endMs, text, lang)

    fun markProcessed(startMs: Long, endMs: Long) {
        if (endMs <= startMs) return
        synchronized(lock) {
            ranges.add(longArrayOf(startMs, endMs))
            ranges.sortBy { it[0] }
            val merged = ArrayList<LongArray>()
            for (r in ranges) {
                val last = merged.lastOrNull()
                if (last != null && r[0] <= last[1] + RANGE_MERGE_GAP_MS) {
                    if (r[1] > last[1]) last[1] = r[1]
                } else {
                    merged.add(longArrayOf(r[0], r[1]))
                }
            }
            ranges.clear()
            ranges.addAll(merged)
        }
    }

    /** True while the sentence id still exists in the live timeline. */
    fun hasSentence(sentenceId: Int): Boolean {
        synchronized(lock) { return sentences.any { it.id == sentenceId } }
    }

    fun getTranslation(sentenceId: Int, targetCode: String): String? {
        synchronized(lock) { return translations["$sentenceId|$targetCode"] }
    }

    fun putTranslation(sentenceId: Int, targetCode: String, text: String) {
        if (text.isBlank()) return
        synchronized(lock) { translations["$sentenceId|$targetCode"] = text }
    }

    /** Previous sentence source text (for context-aware translation). */
    fun previousSentenceText(sentenceId: Int): String {
        synchronized(lock) {
            val idx = sentences.indexOfFirst { it.id == sentenceId }
            if (idx <= 0) return ""
            val cur = sentences[idx]
            val prev = sentences[idx - 1]
            // After a seek with look-back, the immediately preceding sentence may
            // not be cached yet; never feed a stale, far-away line as context.
            if (cur.startMs - prev.endMs > CONTEXT_MAX_GAP_MS) return ""
            return prev.text
        }
    }

    /** True when [posMs, posMs + aheadMs] is fully covered by processed audio. */
    fun covers(posMs: Long, aheadMs: Long): Boolean {
        val p = posMs.coerceAtLeast(0L)
        val need = p + aheadMs.coerceAtLeast(0L)
        synchronized(lock) {
            for (r in ranges) {
                if (r[0] <= p && r[1] >= need) return true
            }
            return false
        }
    }

    fun coversToEof(posMs: Long): Boolean {
        val p = posMs.coerceAtLeast(0L)
        synchronized(lock) {
            for (r in ranges) {
                if (r[0] <= p && r[1] >= EOF_SENTINEL) return true
            }
            return false
        }
    }

    /** True when audio from the very start through EOF has been preprocessed. */
    fun coversWholeTimeline(): Boolean {
        synchronized(lock) {
            return ranges.any { it[0] <= 0L && it[1] >= EOF_SENTINEL }
        }
    }

    /** True when there is at least one sentence and every sentence has a translation. */
    fun allTranslated(targetCode: String): Boolean {
        synchronized(lock) {
            if (sentences.isEmpty()) return false
            return sentences.all { !translations["${it.id}|$targetCode"].isNullOrBlank() }
        }
    }

    fun hasEof(): Boolean {
        synchronized(lock) {
            return ranges.any { it[1] >= EOF_SENTINEL }
        }
    }

    /**
     * End of the processed range containing [posMs], or -1 when the position is
     * outside every processed range. A value >= [EOF_SENTINEL] means end of media.
     */
    fun coveredUntil(posMs: Long): Long {
        val p = posMs.coerceAtLeast(0L)
        synchronized(lock) {
            for (r in ranges) {
                if (r[0] <= p && p <= r[1]) return r[1]
            }
            return -1L
        }
    }

    /**
     * Processed frontier at [posMs]: the end of the processed range containing it,
     * or the end of a processed range that finished at most [backMs] before it.
     * Ignores disconnected future ranges, so a seek/rewind cannot make an earlier
     * timeline look "ahead" just because a far-away region was processed before.
     */
    fun processedEndNear(posMs: Long, backMs: Long = 1_500L): Long {
        val p = posMs.coerceAtLeast(0L)
        synchronized(lock) {
            var best = -1L
            for (r in ranges) {
                if (r[0] <= p && p <= r[1]) return r[1]
                if (r[1] < p && p - r[1] <= backMs) best = maxOf(best, r[1])
                if (r[0] > p) break
            }
            return best
        }
    }

    fun snapshot(
        target: TargetLang,
        fromMs: Long = Long.MIN_VALUE,
    ): List<TimedCaption> {
        synchronized(lock) {
            val out = ArrayList<TimedCaption>(sources.size)
            for (s in sources) {
                if (s.startMs < fromMs) continue
                out.add(
                    TimedCaption(
                        id = s.id,
                        sentenceId = s.sentenceId,
                        startMs = s.startMs,
                        endMs = s.endMs,
                        source = s.source,
                        translation = translations["${s.sentenceId}|${target.code}"] ?: "",
                        targetCode = target.code,
                        targetLabel = target.label,
                    )
                )
            }
            return out
        }
    }

    fun allSources(): List<SourceCaption> {
        synchronized(lock) { return sources.toList() }
    }

    /** Complete sentences in [fromMs, untilMs] whose translation for [targetCode] is missing. */
    fun sourcesInRange(fromMs: Long, untilMs: Long, targetCode: String): List<SourceSentence> {
        synchronized(lock) {
            val out = ArrayList<SourceSentence>()
            for (s in sentences) {
                if (s.endMs < fromMs) continue
                if (s.startMs > untilMs) break
                if (translations["${s.id}|$targetCode"].isNullOrBlank()) out.add(s)
            }
            return out
        }
    }

    fun firstSourceAtOrAfter(posMs: Long): SourceCaption? {
        synchronized(lock) {
            return sources.firstOrNull { it.endMs >= posMs }
        }
    }

    fun firstSourceIn(posMs: Long, leadMs: Long, graceMs: Long): SourceCaption? {
        synchronized(lock) {
            return sources.firstOrNull {
                it.startMs - leadMs <= posMs && posMs < it.endMs + graceMs
            }
        }
    }

    fun sourceCount(): Int = synchronized(lock) { sources.size }

    fun sentenceCount(): Int = synchronized(lock) { sentences.size }

    fun clear() {
        synchronized(lock) {
            sentences.clear()
            sources.clear()
            translations.clear()
            ranges.clear()
        }
    }

    companion object {
        /** Range end marker meaning "processed through end of file". */
        const val EOF_SENTINEL = Long.MAX_VALUE / 4

        /**
         * Minimum real time intersection for an old clause to be replaced by a new
         * utterance. Touching boundaries (0 ms) and frame rounding must not count.
         * A seek restart re-recognizes from 300 ms of ASR pre-roll before the
         * frontier, so a genuinely superseded boundary clause overlaps by ~300 ms.
         */
        private const val OVERLAP_REMOVE_MIN_MS = 120L
        private const val REBOUND_MATCH_MS = 350L
        private const val CONTEXT_MAX_GAP_MS = 8_000L
        private const val RANGE_MERGE_GAP_MS = 220L
        private const val MAX_SOURCES = 20_000

        fun key(uri: String, engineKey: String): String = "$engineKey@$uri"
    }
}