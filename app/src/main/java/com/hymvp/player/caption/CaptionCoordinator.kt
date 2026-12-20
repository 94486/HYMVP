package com.hymvp.player.caption

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import com.hymvp.player.asr.PerfMetrics
import com.hymvp.player.translate.TranslateRequest
import com.hymvp.player.translate.TranslationEngine
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

data class TargetLang(val code: String, val label: String, val promptName: String)

val TARGET_LANGS = listOf(
    TargetLang("zh", "中文", "简体中文"),
    TargetLang("en", "EN", "英语"),
    TargetLang("ja", "日本語", "日语"),
    TargetLang("ko", "한국어", "韩语"),
    TargetLang("zh-TW", "繁體", "繁体中文"),
)

data class CaptionEntry(
    val id: Int,
    val startMs: Long,
    var endMs: Long,
    var source: String,
    var translation: String,
    var targetCode: String,
    /** Sentence id for offline captions; several cards may share one translation. */
    val sentenceId: Int = id,
)

data class CaptionUiState(
    val visible: Boolean,
    val source: String = "",
    val translation: String = "",
    val targetLabel: String = "",
)

interface CaptionUiListener {
    fun onCaptionState(state: CaptionUiState)
    fun onCaptionLogChanged()
    fun onTranslationError(message: String)
}

/**
 * Clause-based bilingual subtitle presenter.
 *
 * Design rule learned from real-device testing: never repaint the HUD on every
 * 0.5-0.6 s ASR hypothesis. It is unreadable. Instead:
 *
 *   ASR stable clause -> translate the whole clause -> enqueue a finished
 *   bilingual card -> show one card at a time for a reading-time-based duration.
 *
 * A shown card is never rewritten. New clauses wait in a queue, and a long
 * speech is split into natural clauses by [com.hymvp.player.asr.StreamingAsrEngine].
 */
class CaptionCoordinator(
    private val serverProvider: () -> TranslationEngine?,
    private val positionProvider: () -> Long,
    private val listener: CaptionUiListener,
    targetIndex: Int = 0,
) {
    private val main = Handler(Looper.getMainLooper())
    private val translateExec = Executors.newSingleThreadExecutor { r -> Thread(r, "caption-mt").apply { isDaemon = true } }

    private val targets = TARGET_LANGS
    private var targetIndex = targetIndex.coerceIn(0, targets.size - 1)
    val target: TargetLang get() = targets[targetIndex]

    private class Item(
        val id: Int,
        val seq: Int,
        val clauseIndex: Int,
        val startMs: Long,
        val source: String,
        val target: TargetLang,
        val sourceLang: String,
        var translation: String = "",
        var queued: Boolean = false,
        var displayed: Boolean = false,
        var sourceOnly: Boolean = false,
    ) {
        val targetLabel: String get() = target.label
    }

    val entries = ArrayList<CaptionEntry>()
    private val pending = HashMap<Int, Item>()
    private val displayQueue = ArrayDeque<Item>()
    private var currentDisplay: Item? = null
    private var currentShownAt = 0L
    private var activeClockMs = 0L
    private var lastResumeAt = SystemClock.elapsedRealtime()
    @Volatile private var playbackActive = true
    private var nextEntryId = 1

    @Volatile private var translationEnabled = true
    @Volatile private var sessionGeneration = 0
    private val activeCancels = ArrayList<AtomicBoolean>()

    private val advanceRunnable = Runnable { advanceDisplay() }
    private val hideRunnable = Runnable {
        if (currentDisplay == null) {
            listener.onCaptionState(CaptionUiState(visible = false, targetLabel = target.label))
        }
    }

    /**
     * Freezes the caption clock while the player is paused or buffering, so queued
     * cards and hide timers never drift ahead of the video in live (URL/SMB) mode.
     */
    fun setPlaybackActive(active: Boolean) {
        main.post {
            if (playbackActive == active) return@post
            val nowRt = SystemClock.elapsedRealtime()
            if (playbackActive) {
                activeClockMs += (nowRt - lastResumeAt).coerceAtLeast(0)
            }
            playbackActive = active
            if (active) lastResumeAt = nowRt
            main.removeCallbacks(advanceRunnable)
            main.removeCallbacks(hideRunnable)
            if (!active) return@post
            val cur = currentDisplay
            if (cur != null) {
                val elapsed = (activeClockMs - currentShownAt).coerceAtLeast(0)
                val remain = displayDuration(cur) - elapsed
                if (remain > 0) main.postDelayed(advanceRunnable, remain) else advanceDisplay()
            } else if (displayQueue.isNotEmpty()) {
                advanceDisplay()
            } else {
                main.postDelayed(hideRunnable, HIDE_AFTER_MS)
            }
        }
    }

    private fun activeNow(): Long {
        val nowRt = SystemClock.elapsedRealtime()
        return activeClockMs + if (playbackActive) (nowRt - lastResumeAt).coerceAtLeast(0) else 0L
    }

    fun setTranslationEnabled(enabled: Boolean) {
        translationEnabled = enabled
        if (!enabled) {
            sessionGeneration++
            cancelActiveTranslations()
            // Do not lose clauses already waiting for a translation: show them source-only, in order.
            val waiting = pending.values.toList()
            for (item in waiting) {
                if (!item.displayed && !item.queued) {
                    item.sourceOnly = true
                    enqueue(item)
                }
            }
        }
    }

    /**
     * Applies to future clauses only. Already displayed or already translated
     * cards are deliberately left untouched so the screen never rewrites itself.
     */
    fun setTargetIndex(index: Int) {
        targetIndex = index.coerceIn(0, targets.size - 1)
    }

    fun targetIndex(): Int = targetIndex

    fun nextTarget(): TargetLang {
        setTargetIndex((targetIndex + 1) % targets.size)
        return target
    }

    fun onSpeechStart(seq: Int) {
        main.post {
            // Keep the previous caption on screen while the next clause is being
            // recognized/translated; this avoids a blank flash between sentences.
            main.removeCallbacks(hideRunnable)
        }
    }

    /**
     * A stable, complete clause from the ASR engine. [utteranceFinal] is true when
     * this is the tail emitted at end of speech / 12 s split.
     */
    fun onClause(seq: Int, clauseIndex: Int, text: String, lang: String, utteranceFinal: Boolean) {
        main.post {
            val clean = text.trim()
            if (clean.isEmpty()) return@post
            main.removeCallbacks(hideRunnable)

            val nowPos = positionProvider().coerceAtLeast(0)
            // Close the duration of the previous live caption at this clause boundary
            // so exported SRT has realistic end times instead of a fixed 1.2 s.
            val prev = entries.lastOrNull {
                it.endMs <= it.startMs && it.startMs <= nowPos && nowPos - it.startMs in 0..20_000
            }
            if (prev != null) {
                prev.endMs = maxOf(prev.startMs + 400, nowPos)
            }
            val targetAtClause = target
            val entry = CaptionEntry(
                id = nextEntryId++,
                startMs = nowPos,
                endMs = 0L,
                source = clean,
                translation = "",
                targetCode = targetAtClause.code,
            )
            entries.add(entry)
            if (entries.size > MAX_ENTRIES) entries.removeAt(0)
            listener.onCaptionLogChanged()

            val item = Item(entry.id, seq, clauseIndex, nowPos, clean, targetAtClause, lang)
            pending[item.id] = item
            val gen = sessionGeneration

            if (!translationEnabled) {
                item.sourceOnly = true
                enqueue(item)
                return@post
            }

            // Readability guarantee: if the local MT engine is still loading or is
            // slower than this deadline, show the original alone instead of making
            // the viewer wait or later mutating the line.
            main.postDelayed({
                if (gen == sessionGeneration && pending[item.id] === item && !item.queued && !item.displayed) {
                    item.sourceOnly = true
                    enqueue(item)
                }
            }, SOURCE_FALLBACK_MS)

            submitTranslation(item, clean, gen)
        }
    }

    private fun submitTranslation(item: Item, text: String, gen: Int) {
        val cancel = AtomicBoolean(false)
        synchronized(activeCancels) { activeCancels.add(cancel) }
        val promptName = item.target.promptName
        Log.d(TAG, "translate clause id=${item.id} target=$promptName text=[$text]")
        translateExec.execute {
            try {
                if (cancel.get() || gen != sessionGeneration) return@execute
                // If the queue backed up, do not burn CPU translating clauses the
                // viewer has already passed; show them source-only and catch up.
                if (!item.displayed && !item.queued &&
                    positionProvider() - item.startMs > STALE_TRANSLATION_MS
                ) {
                    main.post { if (gen == sessionGeneration) fallbackSource(item, "") }
                    return@execute
                }
                val server = serverProvider()
                if (server == null || !server.isReady) {
                    val msg = server?.lastError?.takeIf { it.isNotBlank() } ?: "翻译引擎尚未就绪"
                    main.post { if (gen == sessionGeneration) fallbackSource(item, msg) }
                    return@execute
                }
                val req = TranslateRequest(text, item.target.code, promptName, item.sourceLang)
                val mtT0 = android.os.SystemClock.elapsedRealtime()
                val result = server.translate(req, cancel) { /* wait for the complete clause */ }
                if (!result.isNullOrBlank()) {
                    PerfMetrics.recordMt(android.os.SystemClock.elapsedRealtime() - mtT0)
                }
                if (cancel.get() || gen != sessionGeneration) return@execute
                main.post {
                    if (gen == sessionGeneration) onClauseTranslated(item, result.orEmpty())
                }
            } catch (t: Throwable) {
                if (cancel.get() || gen != sessionGeneration) return@execute
                Log.e(TAG, "translate failed", t)
                val msg = t.message ?: "翻译失败"
                main.post { if (gen == sessionGeneration) fallbackSource(item, msg) }
            } finally {
                synchronized(activeCancels) { activeCancels.remove(cancel) }
            }
        }
    }

    private fun onClauseTranslated(item: Item, result: String) {
        val clean = result.trim()
        if (clean.isNotEmpty()) {
            item.translation = clean
            val entry = entries.firstOrNull { it.id == item.id }
            if (entry != null) {
                entry.translation = clean
                entry.targetCode = item.target.code
                listener.onCaptionLogChanged()
            }
            Log.d(TAG, "translated clause id=${item.id} text=[$clean]")
        }
        // If it is still waiting, enqueue it; if it is already displayed source-only,
        // leave the screen untouched (only the saved transcript gains the translation).
        if (!item.displayed && !item.queued) enqueue(item)
    }

    private fun fallbackSource(item: Item, message: String) {
        if (item.displayed || item.queued) return
        item.sourceOnly = true
        enqueue(item)
        if (message.isNotBlank()) listener.onTranslationError(message)
    }

    /** Queues a finished card. This is the only place that can make a card visible. */
    private fun enqueue(item: Item) {
        if (item.displayed || item.queued) return
        pending.remove(item.id)
        item.queued = true
        displayQueue.addLast(item)
        advanceDisplay()
    }

    private fun advanceDisplay() {
        main.removeCallbacks(advanceRunnable)
        if (!playbackActive) return
        val now = activeNow()

        val cur = currentDisplay
        if (cur != null) {
            // If a backlog is forming, slightly compress the current card while
            // still keeping it on screen long enough to read.
            val base = displayDuration(cur)
            val duration = if (displayQueue.size >= 2) maxOf(MIN_DISPLAY_MS, (base * 0.65f).toLong()) else base
            val elapsed = now - currentShownAt
            if (elapsed < duration) {
                main.postDelayed(advanceRunnable, duration - elapsed)
                return
            }
            currentDisplay = null
        }

        main.removeCallbacks(hideRunnable)
        var next = displayQueue.removeFirstOrNull()
        val livePos = positionProvider().coerceAtLeast(0)
        while (next != null && !next.displayed && livePos - next.startMs > STALE_CARD_MS) {
            next.queued = false
            pending.remove(next.id)
            next = displayQueue.removeFirstOrNull()
        }
        if (next == null) {
            // The card stays visible for HIDE_AFTER_MS after its reading time,
            // then fades out if no new clause arrives.
            main.postDelayed(hideRunnable, HIDE_AFTER_MS)
            return
        }
        next.queued = false
        next.displayed = true
        currentDisplay = next
        currentShownAt = now
        val shownTranslation = if (next.sourceOnly) "" else next.translation
        listener.onCaptionState(
            CaptionUiState(
                visible = true,
                source = next.source,
                translation = shownTranslation,
                targetLabel = next.targetLabel,
            )
        )
        main.postDelayed(advanceRunnable, displayDuration(next))
    }

    private fun displayDuration(item: Item): Long {
        val srcSec = readingSeconds(item.source)
        val trSec = if (item.sourceOnly || item.translation.isBlank()) 0.0 else readingSeconds(item.translation)
        val ms = 600L + (maxOf(srcSec, trSec) * 1000.0).toLong()
        return ms.coerceIn(MIN_DISPLAY_MS, MAX_DISPLAY_MS)
    }

    /** Approximate comfortable reading time: CJK 4.5 chars/s, Latin 18 chars/s. */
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

    fun onCancel() {
        main.post { resetAndHide() }
    }

    /** Called when the user seeks or stops; abandons queued and in-flight captions. */
    fun onSeek() {
        main.post { resetAndHide() }
    }

    private fun resetAndHide() {
        sessionGeneration++
        cancelActiveTranslations()
        pending.clear()
        displayQueue.clear()
        currentDisplay = null
        main.removeCallbacks(advanceRunnable)
        main.removeCallbacks(hideRunnable)
        listener.onCaptionState(CaptionUiState(visible = false, targetLabel = target.label))
    }

    private fun cancelActiveTranslations() {
        synchronized(activeCancels) {
            for (c in activeCancels) c.set(true)
            activeCancels.clear()
        }
    }

    fun clearLog() {
        entries.clear()
        listener.onCaptionLogChanged()
    }

    fun toSrt(): String {
        val sb = StringBuilder()
        var index = 1
        for (e in entries.sortedBy { it.startMs }) {
            val src = e.source.trim()
            val dst = e.translation.trim()
            if (src.isEmpty() && dst.isEmpty()) continue
            val label = TARGET_LANGS.firstOrNull { it.code == e.targetCode }?.label.orEmpty()
            sb.append(index++).append('\n')
            sb.append(srtTime(e.startMs)).append(" --> ").append(srtTime(maxOf(e.endMs, e.startMs + 1200))).append('\n')
            if (dst.isNotEmpty()) sb.append('[').append(label).append("] ").append(dst).append('\n')
            sb.append(src).append("\n\n")
        }
        return sb.toString().trimEnd() + if (sb.isNotEmpty()) "\n" else ""
    }

    private fun srtTime(ms: Long): String {
        val t = ms.coerceAtLeast(0)
        val h = t / 3600000
        val m = (t % 3600000) / 60000
        val s = (t % 60000) / 1000
        val milli = t % 1000
        return String.format(Locale.US, "%02d:%02d:%02d,%03d", h, m, s, milli)
    }

    fun release() {
        sessionGeneration++
        cancelActiveTranslations()
        main.removeCallbacksAndMessages(null)
        pending.clear()
        displayQueue.clear()
        currentDisplay = null
        translateExec.shutdownNow()
    }

    companion object {
        private const val TAG = "HY-Caption"
        private const val SOURCE_FALLBACK_MS = 2600L
        private const val STALE_TRANSLATION_MS = 5200L
        private const val STALE_CARD_MS = 9000L
        private const val MIN_DISPLAY_MS = 1800L
        private const val MAX_DISPLAY_MS = 6500L
        private const val HIDE_AFTER_MS = 4500L
        private const val MAX_ENTRIES = 500
    }
}