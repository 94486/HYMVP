package com.hymvp.player.caption

import android.content.Context
import android.net.Uri
import android.os.SystemClock
import android.util.Log
import com.hymvp.player.asr.AsrModelSpec
import com.hymvp.player.asr.OfflineAsrRecognizer
import com.hymvp.player.asr.PerfMetrics
import com.hymvp.player.asr.SubtitleLanguageGate
import com.hymvp.player.asr.createAsrRecognizer
import com.hymvp.player.player.AudioPcmDecoder
import com.hymvp.player.translate.TranslateRequest
import com.hymvp.player.translate.TranslationEngine
import java.util.Arrays
import java.util.Locale
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.PriorityBlockingQueue
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

data class TimedCaption(
    val id: Int,
    val sentenceId: Int = id,
    val startMs: Long,
    val endMs: Long,
    val source: String,
    val translation: String,
    val targetCode: String,
    val targetLabel: String,
)

/**
 * Pre-processes the audio track ahead of playback:
 *
 *   MediaCodec audio decode (faster than realtime, seekable, incl. SMB)
 *     -> 16 kHz mono -> offline VAD utterance segmentation -> ASR once per utterance
 *     -> clause split -> source captions emitted immediately
 *     -> local MT translations applied asynchronously by caption id.
 *
 * The source timeline lives in [CaptionTimelineCache]; this worker only decodes
 * and recognizes regions that are not cached yet, and only runs a bounded
 * look-ahead window ahead of the playhead so a long movie never pegs the CPU/GPU
 * on subtitles the viewer has not reached yet. Missing translations for cached
 * source clauses are topped up in playhead order on the same MT worker.
 */
class OfflineCaptionPreprocessor(
    private val context: Context,
    private val uri: Uri,
    private val asrSpec: AsrModelSpec,
    private val serverProvider: () -> TranslationEngine?,
    private val targetProvider: () -> TargetLang,
    private val translationEnabledProvider: () -> Boolean = { true },
    private val hasTranslationModelProvider: () -> Boolean = { true },
    private val startFromMs: Long,
    /** Where ASR decoding should start; null means translation-only (timeline cached to EOF). */
    private val asrStartMs: Long? = startFromMs,
    private val seedTranslationFromMs: Long = startFromMs,
    private val translationLookaheadMs: Long = DEFAULT_TRANSLATION_LOOKAHEAD_MS,
    private val lookaheadAheadMs: Long = DEFAULT_LOOKAHEAD_AHEAD_MS,
    private val playheadProvider: () -> Long = { startFromMs },
    private val asrThreads: Int = 4,
    private val httpHeaders: Map<String, String> = emptyMap(),
    private val speakerModelPath: String = "",
    private val utteranceQueueCapacity: Int = 12,
    private val cache: CaptionTimelineCache,
    private val onProgress: (Int) -> Unit,
    private val onCaptionReady: (TimedCaption) -> Unit,
    private val onCaptionUpdated: (Int, String, String, String) -> Unit = { _, _, _, _ -> },
    private val onCaptionRemoved: (List<Int>) -> Unit = {},
    private val onFinished: (Boolean, String) -> Unit,
) {
    private val queue = LinkedBlockingQueue<Any>(utteranceQueueCapacity.coerceAtLeast(1))
    private val mtQueue = PriorityBlockingQueue<MtTask>(64, compareBy<MtTask> { it.startMs }.thenBy { it.captionId })
    private val mtLock = Any()
    private val queuedTranslationKeys = HashSet<String>()
    private val poison = Any()
    @Volatile private var running = false
    @Volatile private var stopped = false
    @Volatile private var producerError: String? = null
    @Volatile private var lastServerWaitFailedAt = 0L
    @Volatile private var decodedFrontierMs: Long = Long.MIN_VALUE
    @Volatile private var segmentSafeMs: Long = 0L
    @Volatile private var eofSignaled: Boolean = false
    @Volatile private var speakerDetector: SpeakerChangeDetector? = null
    /**
     * Speaker-detection cost controller (producer thread only):
     * 0 = full (windows + 3 boundary offsets), 1 = light (center offset only,
     * longer utterances only), 2 = off (no native speaker calls; legacy merge).
     */
    private var speakerLevel = 0
    private var speakerBadStreak = 0
    private var speakerGoodStreak = 0
    private val watermarkLock = Any()
    /** Recognized utterances not yet committed to the cache: uid -> startMs. */
    private val inflightStarts = LinkedHashMap<Long, Long>()
    private val utteranceUid = AtomicLong(0L)
    private var sessionStartMs: Long = 0L
    private var lastMarkedProcessedMs: Long = 0L
    private val retryNotBefore = HashMap<String, Long>()
    private val cancel = AtomicBoolean(false)
    private val finished = AtomicBoolean(false)
    private var started = false
    /** Session-level language continuity + noise gate; producer thread only. */
    private val languageGate = SubtitleLanguageGate()

    private data class MtTask(
        /** Sentence id: translation is produced once per complete sentence. */
        val captionId: Int,
        val startMs: Long,
        val text: String,
        val sourceLang: String,
        val target: TargetLang,
    )

    fun start() {
        if (started) return
        started = true
        running = true
        val startAsr = asrStartMs
        Log.i(
            TAG,
            "start engine=${asrSpec.displayName} threads=$asrThreads from=$startFromMs " +
                "asrStart=$startAsr seed=$seedTranslationFromMs lookahead=$lookaheadAheadMs",
        )
        // Seed translations first so cached seeks / target switches show the new
        // language as soon as possible.
        if (translationEnabledProvider() && hasTranslationModelProvider()) {
            topUpTranslations(seedTranslationFromMs)
        }
        Thread({ translationWorkerLoop() }, "caption-pre-mt").apply { isDaemon = true }.start()
        if (startAsr != null) {
            sessionStartMs = if (isLookbackStart(startAsr)) {
                // Look-back audio is context for recognizing a sentence across the
                // seek point; only the requested position onward is marked processed
                // so an earlier uncaptioned region can never be treated as covered.
                startFromMs
            } else {
                AudioPcmDecoder.effectiveStartMs(startAsr)
            }
            segmentSafeMs = sessionStartMs
            lastMarkedProcessedMs = sessionStartMs
            Thread({ dispatchLoop() }, "caption-pre-dispatch").apply { isDaemon = true }.start()
            Thread({ producerLoop(startAsr) }, "caption-pre-asr").apply { isDaemon = true }.start()
        }
    }

    private fun isLookbackStart(asrStart: Long): Boolean =
        asrStartMs != null && asrStart + LOOKBACK_DETECT_GUARD_MS < startFromMs

    private fun registerInflightUtterance(uid: Long, startMs: Long) {
        synchronized(watermarkLock) { inflightStarts[uid] = startMs }
    }

    /**
     * Marks audio processed only up to a safe watermark: the voice onset of any
     * in-progress utterance, capped by the start of any recognized-but-uncommitted
     * utterance. This guarantees that stopping the worker for a seek / target
     * switch never leaves a decoded range with missing or clipped captions.
     */
    private fun advanceWatermark() {
        if (stopped || cancel.get()) return
        synchronized(watermarkLock) {
            val earliestInflight = inflightStarts.values.minOrNull() ?: Long.MAX_VALUE
            val safe = minOf(segmentSafeMs, earliestInflight)
            if (safe >= lastMarkedProcessedMs + 350L) {
                lastMarkedProcessedMs = safe
                cache.markProcessed(sessionStartMs, safe)
            }
        }
    }

    private fun completeInflight(uids: List<Long>) {
        if (uids.isEmpty()) return
        synchronized(watermarkLock) {
            for (uid in uids) inflightStarts.remove(uid)
        }
        advanceWatermark()
    }

    /** User stopped the player / closed media. No completion callback afterwards. */
    fun stop() {
        if (!running && stopped) return
        stopped = true
        running = false
        cancel.set(true)
        queue.clear()
        queue.offer(poison)
        clearMtQueue()
        mainInterrupt()
    }

    private fun mainInterrupt() {
        // poll(120) makes workers observe running=false quickly; no extra state needed.
    }

    private fun fail(message: String) {
        if (stopped) return
        producerError = message
        Log.e(TAG, "preprocess failed: $message")
        cancel.set(true)
        queue.clear()
        queue.offer(poison)
        if (asrStartMs == null) {
            // Translation-only worker failed: report to the owner as well.
            reportFinished(false, message)
        }
    }

    private fun clearMtQueue() {
        synchronized(mtLock) {
            mtQueue.clear()
            queuedTranslationKeys.clear()
            retryNotBefore.clear()
        }
    }

    private fun producerLoop(asrStart: Long) {
        var recognizer: OfflineAsrRecognizer? = null
        var segmenter: Segmenter? = null
        var gateHeld = false
        try {
            // Single-flight native gate: a seek cancels the previous session, but
            // an in-flight native ASR call cannot be preempted. The new producer
            // waits here (polling for its own cancellation) until the old recognizer
            // has closed, so at most one ASR/CAM++ session ever owns CPU and RAM.
            val waitStart = SystemClock.elapsedRealtime()
            while (running && !cancel.get()) {
                if (asrSessionGate.tryAcquire(40, TimeUnit.MILLISECONDS)) {
                    gateHeld = true
                    break
                }
                if (SystemClock.elapsedRealtime() - waitStart >= GATE_MAX_WAIT_MS) {
                    // Bounded wait: a blocking network read or unusually long native
                    // call must not leave the new seek position without captions.
                    Log.w(TAG, "producer gate bypass waited=${SystemClock.elapsedRealtime() - waitStart}ms")
                    break
                }
            }
            if (!running || cancel.get()) return
            val gateWait = SystemClock.elapsedRealtime() - waitStart
            if (gateWait > 120L) Log.i(TAG, "producer waited ${gateWait}ms for previous session held=$gateHeld")
            recognizer = createAsrRecognizer(asrSpec, asrThreads)
            val effectiveStart = AudioPcmDecoder.effectiveStartMs(asrStart)
            val minEmitMs = if (asrStart > 0) asrStart + 120L else 0L
            // Process-wide lazy detector: no model load per preprocessor start.
            val speaker = SpeakerChangeDetector.acquire(speakerModelPath)
            speakerDetector = speaker
            Log.i(
                TAG,
                "preprocess ASR ready (${asrSpec.displayName}) from=${asrStart}ms effective=$effectiveStart " +
                    "speaker=${when { speaker == null -> "off"; speaker.isLoaded -> "loaded"; else -> "lazy" }} " +
                    "gateWait=${gateWait}ms",
            )
            val lookback = isLookbackStart(asrStart)
            val seg = Segmenter(
                recognizer, effectiveStart, minEmitMs, speaker,
                discardLeadingEdge = lookback,
                seekAnchorMs = startFromMs,
            )
            segmenter = seg
            AudioPcmDecoder.decode(
                context = context,
                uri = uri,
                running = { shouldContinue(seg, effectiveStart) },
                onPcm16k = { pcm ->
                    if (running && !cancel.get()) {
                        seg.feed(pcm)
                        decodedFrontierMs = seg.processedMs()
                        segmentSafeMs = seg.safePrefixMs()
                        advanceWatermark()
                    }
                },
                onProgress = { pct -> if (running && !cancel.get()) onProgress(pct) },
                startAtMs = asrStart,
                httpHeaders = httpHeaders,
            )
            if (running && !cancel.get()) {
                seg.flush()
                decodedFrontierMs = seg.processedMs()
                segmentSafeMs = seg.safePrefixMs()
                advanceWatermark()
                // End-of-file marker is written by dispatchLoop after every queued
                // utterance has been committed to the cache.
                eofSignaled = true
            }
        } catch (t: Throwable) {
            if (!stopped && !cancel.get()) {
                fail(t.message ?: t.javaClass.simpleName)
            } else {
                Log.w(TAG, "producer stopped: ${t.message}")
            }
        } finally {
            try { recognizer?.close() } catch (_: Throwable) {}
            if (!stopped && !cancel.get() && asrStartMs != null) {
                enqueueControl(poison)
            }
            if (gateHeld) asrSessionGate.release()
        }
    }

    /**
     * Returns false only when the preprocessor should stop. While the decoded
     * audio is more than [lookaheadAheadMs] ahead of the playhead, parks here
     * (sleeping in short slices) so decoding and ASR pause until playback advances.
     */
    private fun shouldContinue(seg: Segmenter, effectiveStartMs: Long): Boolean {
        if (!running || cancel.get()) return false
        if (lookaheadAheadMs <= 0L) return true
        while (running && !cancel.get()) {
            val playhead = playheadProvider().coerceAtLeast(0L)
            val decoded = max(seg.processedMs(), effectiveStartMs)
            if (decoded <= playhead + lookaheadAheadMs) return true
            try {
                Thread.sleep(90)
            } catch (_: InterruptedException) {
                return false
            }
        }
        return false
    }

    private fun enqueueControl(obj: Any) {
        while (!stopped && running) {
            if (queue.offer(obj, 100, TimeUnit.MILLISECONDS)) return
        }
    }

    private data class SentenceDraft(
        val startMs: Long,
        val endMs: Long,
        val text: String,
        val lang: String,
        val uids: List<Long>,
        val lastEmb: FloatArray?,
        val lastForcedCut: Boolean,
        /** True when the next utterance belongs to another speaker (detected turn). */
        val noJoinAfter: Boolean = false,
    )

    private fun draftOf(utt: PreprocUtterance): SentenceDraft = SentenceDraft(
        startMs = utt.startMs,
        endMs = utt.endMs,
        text = utt.text,
        lang = utt.lang,
        uids = utt.uids,
        lastEmb = utt.emb,
        lastForcedCut = utt.forcedCut,
        noJoinAfter = utt.noJoinAfter,
    )

    private fun isTerminalPunctuation(text: String): Boolean {
        val c = text.trimEnd().lastOrNull() ?: return false
        return c in "。！？!?…." || c == '”' && text.trimEnd().dropLast(1).trimEnd().lastOrNull()?.let { it in "。！？!?…." } == true
    }

    /** Same-speaker continuation with a short pause and no sentence-ending punctuation. */
    private fun canJoinSentence(p: SentenceDraft, obj: PreprocUtterance): Boolean {
        if (p.noJoinAfter) return false
        val gap = obj.startMs - p.endMs
        if (gap < -80L || gap > SENTENCE_JOIN_GAP_MS) return false
        if (obj.endMs - p.startMs > SENTENCE_MAX_DURATION_MS) return false
        if (ClauseSplitter.units(p.text) + ClauseSplitter.units(obj.text) > SENTENCE_MAX_UNITS) return false
        // A finished sentence stays finished unless the previous VAD segment was
        // forcibly cut at the max-length boundary mid-sentence.
        if (isTerminalPunctuation(p.text) && !p.lastForcedCut) return false
        val sim = speakerDetector?.similarity(p.lastEmb, obj.emb)
        if (sim != null && sim < SpeakerChangeDetector.SAME_SPEAKER_MERGE_THRESHOLD) return false
        return true
    }

    private fun commitDraft(d: SentenceDraft): Boolean {
        val utt = PreprocUtterance(
            d.startMs, d.endMs, d.text, d.lang, d.uids, null, d.lastForcedCut, d.noJoinAfter,
        )
        return emitSentence(utt)
    }

    private fun dispatchLoop() {
        var produced = 0
        var pending: SentenceDraft? = null
        fun flushPending() {
            val p = pending ?: return
            pending = null
            if (commitDraft(p)) produced++
        }
        try {
            while (running && !cancel.get()) {
                val obj = queue.poll(60, TimeUnit.MILLISECONDS)
                if (obj === poison) {
                    flushPending()
                    if (eofSignaled && !stopped && !cancel.get() && producerError == null) {
                        cache.markProcessed(sessionStartMs, CaptionTimelineCache.EOF_SENTINEL)
                    }
                    break
                }
                if (obj is PreprocUtterance) {
                    val p = pending
                    if (p != null) {
                        if (canJoinSentence(p, obj)) {
                            // Keep the language of the longer piece so a short
                            // foreign tail cannot change the source-language hint
                            // of an otherwise Chinese/English sentence.
                            val joinedLang = when {
                                p.lang.isBlank() -> obj.lang
                                obj.lang.isBlank() -> p.lang
                                ClauseSplitter.units(p.text) >= ClauseSplitter.units(obj.text) -> p.lang
                                else -> obj.lang
                            }
                            val joined = p.copy(
                                endMs = obj.endMs,
                                text = joinUtterance(p.text, obj.text),
                                lang = joinedLang,
                                uids = p.uids + obj.uids,
                                lastEmb = obj.emb ?: p.lastEmb,
                                lastForcedCut = obj.forcedCut,
                                noJoinAfter = obj.noJoinAfter,
                            )
                            pending = joined
                            if (isTerminalPunctuation(joined.text) && !obj.forcedCut) flushPending()
                            continue
                        }
                        flushPending()
                    }
                    val d = draftOf(obj)
                    pending = d
                    if (isTerminalPunctuation(d.text) && !obj.forcedCut) flushPending()
                    continue
                }
                val p = pending
                if (p != null && decodedFrontierMs > p.endMs + SENTENCE_JOIN_GAP_MS + SENTENCE_FLUSH_GRACE_MS) {
                    flushPending()
                }
            }
            flushPending()
        } catch (t: Throwable) {
            Log.e(TAG, "dispatcher loop failed", t)
            if (!stopped) {
                if (producerError == null) producerError = t.message ?: "字幕预处理失败"
                cancel.set(true)
                queue.clear()
                queue.offer(poison)
            }
        } finally {
            if (cancel.get()) clearMtQueue()
            reportFinished(producerError == null, producerError ?: "")
        }
        Log.i(TAG, "dispatch finished, new utterances=$produced")
    }

    private fun reportFinished(ok: Boolean, message: String) {
        if (asrStartMs == null) return
        if (finished.compareAndSet(false, true) && !stopped) {
            if (ok) Log.i(TAG, "preprocess finished")
            onFinished(ok, message)
        }
    }

    /**
 * Simplified-Chinese source + Simplified-Chinese target needs no MT pass.
 * Limited to zh/zh because Parakeet's language tag is heuristic and could
 * misclassify a short Latin-script line as English.
 */
    private fun isSameLanguageTarget(sourceLang: String, targetCode: String): Boolean {
        val src = sourceLang.trim().lowercase(Locale.ROOT).substringBefore('-').substringBefore('_')
        val tgt = targetCode.trim().lowercase(Locale.ROOT)
        return src == "zh" && tgt == "zh"
    }

    private fun joinUtterance(a: String, b: String): String {
        val x = a.trim()
        val y = b.trim()
        if (x.isEmpty()) return y
        if (y.isEmpty()) return x
        val needSpace = x.last().let { it.isLetterOrDigit() && it.code < 0x2E80 } &&
            y.first().let { it.isLetterOrDigit() && it.code < 0x2E80 }
        return if (needSpace) "$x $y" else x + y
    }

    /**
     * Commits one complete sentence: splits it into one display card (or a few
     * punctuation cards when too long), writes every card to the cache and emits
     * them immediately, then queues one translation for the whole sentence.
     */
    private fun emitSentence(utt: PreprocUtterance): Boolean {
        if (!running || cancel.get()) return false
        // ASR sometimes returns pure punctuation ("." / "。") for music and other
        // non-speech segments; those are not captions and only waste MT slots.
        if (utt.text.none { it.isLetterOrDigit() }) {
            Log.i(TAG, "skip non-speech sentence ${utt.startMs}-${utt.endMs}ms [${utt.text}]")
            if (running && !cancel.get()) completeInflight(utt.uids)
            return false
        }
        val result = cache.recordSentence(utt.startMs, utt.endMs, utt.text, utt.lang)
        if (result.clauses.isEmpty()) {
            if (running && !cancel.get()) completeInflight(utt.uids)
            return false
        }
        if (result.removedIds.isNotEmpty()) onCaptionRemoved(result.removedIds)
        val target = targetProvider()
        val canTranslate = translationEnabledProvider() && hasTranslationModelProvider()
        val sentenceId = result.sentenceId
        if (canTranslate && isSameLanguageTarget(utt.lang, target.code)) {
            // Chinese→Chinese / English→English needs no MT pass: keep the exact
            // ASR text and skip the model call (faster and no wording drift).
            cache.putTranslation(sentenceId, target.code, utt.text)
            Log.i(TAG, "sentence #$sentenceId same-language target=${target.code}; reuse source")
        }
        val cachedSentenceTr = cache.getTranslation(sentenceId, target.code).orEmpty()
        for (cap in result.clauses) {
            if (!running || cancel.get()) break
            val cachedTr = cachedSentenceTr.ifEmpty { cache.getTranslation(cap.sentenceId, target.code).orEmpty() }
            val timed = TimedCaption(
                id = cap.id,
                sentenceId = cap.sentenceId,
                startMs = cap.startMs,
                endMs = cap.endMs,
                source = cap.source,
                translation = cachedTr,
                targetCode = target.code,
                targetLabel = target.label,
            )
            Log.i(TAG, "card #${cap.id} s#$sentenceId ${cap.startMs}-${cap.endMs}ms [${cap.source}] tr=[${cachedTr.take(40)}]")
            onCaptionReady(timed)
        }
        if (canTranslate && cachedSentenceTr.isBlank()) {
            enqueueTranslation(sentenceId, utt.startMs, utt.text, utt.lang, target)
        }
        if (running && !cancel.get()) completeInflight(utt.uids)
        Log.i(TAG, "sentence #$sentenceId ${utt.startMs}-${utt.endMs}ms cards=${result.clauses.size} [${utt.text}]")
        return true
    }

    // ------------------------------------------------------------ speaker budget

    /**
     * Cost governor for CAM++ (producer thread only). See [SpeakerBudgetPolicy]:
     * soft overruns only degrade when lookahead is low; hard overruns and falling
     * behind the playhead still degrade immediately. Recovery needs a sustained
     * low-cost, high-buffer streak so a temporary dip does not pin LIGHT forever.
     */
    private fun onSpeakerDetectCost(costMs: Long, audioMs: Long, bufferAheadMs: Long) {
        val oldLevel = speakerLevel
        val result = SpeakerBudgetPolicy.evaluate(
            level = oldLevel,
            badStreak = speakerBadStreak,
            goodStreak = speakerGoodStreak,
            costMs = costMs,
            audioMs = audioMs,
            bufferAheadMs = bufferAheadMs,
        )
        if (result.level != oldLevel) {
            Log.i(
                TAG,
                "speaker-budget level=$oldLevel->${result.level} reason=${result.reason} cost=${costMs}ms " +
                    "audio=${audioMs}ms buffer=${bufferAheadMs}ms " +
                    "soft=${SpeakerBudgetPolicy.softBudgetMs(oldLevel, audioMs)}ms",
            )
        }
        speakerLevel = result.level
        speakerBadStreak = result.badStreak
        speakerGoodStreak = result.goodStreak
    }

    private fun maybeRecoverSpeakerFromOff(utteranceIndex: Int, bufferAheadMs: Long) {
        if (speakerLevel < 2) return
        if (utteranceIndex > 1 && utteranceIndex % OFF_PROBE_EVERY == 0 && bufferAheadMs > 2500L) {
            speakerLevel = 1
            speakerBadStreak = 0
            speakerGoodStreak = 0
            Log.i(TAG, "speaker-budget level=2->1 reason=probe buffer=${bufferAheadMs}ms")
        }
    }

    // ------------------------------------------------------------ translation

    private fun enqueueTranslation(
        sentenceId: Int,
        startMs: Long,
        text: String,
        sourceLang: String,
        target: TargetLang,
    ) {
        if (cache.getTranslation(sentenceId, target.code) != null) return
        if (isSameLanguageTarget(sourceLang, target.code)) {
            cache.putTranslation(sentenceId, target.code, text)
            Log.i(TAG, "sentence #$sentenceId same-language target=${target.code}; reuse source")
            onCaptionUpdated(sentenceId, text, target.code, target.label)
            return
        }
        val key = "$sentenceId|${target.code}"
        val now = SystemClock.uptimeMillis()
        synchronized(mtLock) {
            if (retryNotBefore.size > 512) {
                val it = retryNotBefore.entries.iterator()
                while (it.hasNext()) {
                    if (it.next().value <= now) it.remove()
                }
            }
            val retryAt = retryNotBefore[key] ?: 0L
            if (now < retryAt) return
            if (!queuedTranslationKeys.add(key)) return
        }
        mtQueue.offer(MtTask(sentenceId, startMs, text, sourceLang, target))
    }

    /** Queues missing translations for cached sentences inside the playhead window, nearest first. */
    private fun topUpTranslations(originMs: Long) {
        if (!translationEnabledProvider() || !hasTranslationModelProvider()) return
        val target = targetProvider()
        val playhead = playheadProvider().coerceAtLeast(0L)
        val from = minOf(originMs.coerceAtLeast(0L), playhead).coerceAtLeast(0L)
        val until = maxOf(playhead, originMs.coerceAtLeast(0L)) + translationLookaheadMs
        val missing = cache.sourcesInRange(from, until, target.code)
        for (s in missing) enqueueTranslation(s.id, s.startMs, s.text, s.lang, target)
    }

    /** Translates emitted captions in playhead order and backfills them by caption id. */
    private fun translationWorkerLoop() {
        var lastTopUpAt = 0L
        try {
            while (running && !cancel.get()) {
                val now = SystemClock.uptimeMillis()
                if (mtQueue.isEmpty() && now - lastTopUpAt >= 320L) {
                    lastTopUpAt = now
                    topUpTranslations(playheadProvider().coerceAtLeast(0L))
                }
                val task = mtQueue.poll(120, TimeUnit.MILLISECONDS)
                if (task == null) continue
                val key = "${task.captionId}|${task.target.code}"
                try {
                    if (!running || cancel.get()) continue
                    if (!translationEnabledProvider() || !hasTranslationModelProvider()) continue
                    // A re-recognized sentence may have replaced this id while the
                    // task was queued; skip obsolete work instead of translating twice.
                    if (!cache.hasSentence(task.captionId)) {
                        synchronized(mtLock) { retryNotBefore.remove(key) }
                        continue
                    }
                    val existing = cache.getTranslation(task.captionId, task.target.code)
                    if (existing != null) {
                        synchronized(mtLock) { retryNotBefore.remove(key) }
                        onCaptionUpdated(task.captionId, existing, task.target.code, task.target.label)
                        continue
                    }
                    val readyNow = readyServerNow()
                    val server = if (readyNow != null) {
                        readyNow
                    } else if (SystemClock.uptimeMillis() - lastServerWaitFailedAt < 3000L) {
                        null
                    } else {
                        waitForServer(MT_READY_WAIT_MS).also {
                            if (it == null) lastServerWaitFailedAt = SystemClock.uptimeMillis()
                        }
                    }
                    if (server == null) {
                        if (running && !cancel.get() && translationEnabledProvider() && hasTranslationModelProvider()) {
                            synchronized(mtLock) {
                                retryNotBefore[key] = SystemClock.uptimeMillis() + MT_NOT_READY_RETRY_MS
                            }
                        }
                        continue
                    }
                    if (!running || cancel.get() || !translationEnabledProvider()) continue
                    val t0 = SystemClock.elapsedRealtime()
                    val translation = try {
                        server.translate(
                            TranslateRequest(
                                text = task.text,
                                targetCode = task.target.code,
                                targetPromptName = task.target.promptName,
                                sourceLang = task.sourceLang,
                                context = cache.previousSentenceText(task.captionId),
                            ),
                            cancel,
                        ) { }
                            ?.trim().orEmpty()
                    } catch (t: Throwable) {
                        Log.w(TAG, "translate caption #${task.captionId} failed: ${t.message}")
                        ""
                    }
                    if (translation.isEmpty()) {
                        if (running && !cancel.get() && translationEnabledProvider()) {
                            synchronized(mtLock) {
                                retryNotBefore[key] = SystemClock.uptimeMillis() + TRANSLATION_RETRY_MS
                            }
                        }
                        continue
                    }
                    PerfMetrics.recordMt(SystemClock.elapsedRealtime() - t0)
                    cache.putTranslation(task.captionId, task.target.code, translation)
                    synchronized(mtLock) { retryNotBefore.remove(key) }
                    if (!running || cancel.get() || !translationEnabledProvider()) continue
                    Log.i(TAG, "sentence #${task.captionId} translated -> [${translation.take(80)}]")
                    onCaptionUpdated(task.captionId, translation, task.target.code, task.target.label)
                } finally {
                    synchronized(mtLock) { queuedTranslationKeys.remove(key) }
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "translation worker stopped: ${t.message}")
        }
    }

    private fun readyServerNow(): TranslationEngine? {
        val s = serverProvider()
        return if (s != null && s.isReady) s else null
    }

    private fun waitForServer(timeoutMs: Long): TranslationEngine? {
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        while (running && !cancel.get() && translationEnabledProvider() && hasTranslationModelProvider() &&
            SystemClock.uptimeMillis() < deadline
        ) {
            val s = readyServerNow()
            if (s != null) return s
            try {
                Thread.sleep(120)
            } catch (_: InterruptedException) {
                return null
            }
        }
        return readyServerNow()
    }

    private data class PreprocUtterance(
        val startMs: Long,
        val endMs: Long,
        val text: String,
        val lang: String,
        val uids: List<Long>,
        /** Normalized speaker embedding (internal only, never shown in UI). */
        val emb: FloatArray? = null,
        /** True when the VAD had to cut at max segment length mid-speech. */
        val forcedCut: Boolean = false,
        /** True when a detected speaker turn follows this piece (never merge across). */
        val noJoinAfter: Boolean = false,
    )

    /** Offline VAD: all work happens on the producer thread. */
    private inner class Segmenter(
        private val recognizer: OfflineAsrRecognizer,
        baseStartMs: Long,
        private val minEmitMs: Long,
        private val detector: SpeakerChangeDetector?,
        private val discardLeadingEdge: Boolean = false,
        private val seekAnchorMs: Long = 0L,
    ) {
        private val targetRate = 16000
        private val frameSamples = 320
        private val preRollSamples = 4800          // 300 ms, ASR context only
        private val endSilenceSamples = (0.36 * targetRate).toInt()
        private val maxSegmentSamples = (MAX_ASR_SEGMENT_MS * targetRate / 1000L).toInt()
        private val windowStartMs = baseStartMs
        private var leadingEdgeChecked = !discardLeadingEdge
        private var utteranceCount = 0
        private val minFinalSamples = (0.18 * targetRate).toInt()

        private val frameBuf = FloatArray(frameSamples)
        private var frameFill = 0
        private var processedSamples = baseStartMs * targetRate / 1000L

        private val noiseWindow = FloatArray(NOISE_WINDOW_FRAMES)
        private val noiseScratch = FloatArray(NOISE_WINDOW_FRAMES)
        private var noiseWindowPos = 0
        private var noiseWindowCount = 0
        private var noiseFrameCount = 0
        private var noiseFloor = DEFAULT_NOISE_FLOOR
        private val preRoll = ArrayDeque<FloatArray>()
        private var preRollCount = 0
        private var voiceRun = 0
        private var carryVoiced = false
        private var voiceOnsetSample = 0L
        private var inSpeech = false
        private val frames = ArrayList<FloatArray>()
        private var segmentSamples = 0
        /** Media sample index of frames[0] (includes pre-roll). */
        private var segmentArrayStartSample = 0L
        /** Media sample index of the first voiced frame (caption start). */
        private var utterStartSample = 0L
        private var silenceSamples = 0
        /**
         * Latest media time up to which audio contains no unfinished speech: audio
         * before this point is either silence or belongs to already finalized
         * utterances. Never advances past the onset of active/candidate speech.
         */
        @Volatile private var safePrefixValue: Long = baseStartMs

        fun processedMs(): Long = processedSamples * 1000L / targetRate

        fun safePrefixMs(): Long = safePrefixValue

        fun feed(pcm: FloatArray) {
            var offset = 0
            while (offset < pcm.size) {
                val n = min(frameSamples - frameFill, pcm.size - offset)
                System.arraycopy(pcm, offset, frameBuf, frameFill, n)
                frameFill += n
                offset += n
                if (frameFill == frameSamples) {
                    val frame = frameBuf.copyOf()
                    frameFill = 0
                    processFrame(frame)
                }
            }
        }

        private fun processFrame(frame: FloatArray) {
            processedSamples += frame.size
            val rms = rms(frame)
            updateNoiseFloor(rms)
            val threshold = max(MIN_SPEECH_RMS, noiseFloor * NOISE_THRESHOLD_RATIO)

            if (!inSpeech) {
                pushPreRoll(frame)
                if (rms >= threshold) {
                    if (voiceRun == 0 || carryVoiced) voiceOnsetSample = processedSamples - frame.size
                    carryVoiced = false
                    voiceRun++
                    // Keep the processed watermark at the candidate speech onset
                    // until this utterance is recognized and committed.
                    safePrefixValue = voiceOnsetSample * 1000L / targetRate
                } else {
                    voiceRun = 0
                    carryVoiced = false
                    safePrefixValue = processedSamples * 1000L / targetRate
                }
                if (voiceRun >= 3) {
                    inSpeech = true
                    frames.clear()
                    frames.addAll(preRoll)
                    segmentSamples = preRollCount
                    segmentArrayStartSample = processedSamples - preRollCount
                    utterStartSample = voiceOnsetSample.coerceAtLeast(segmentArrayStartSample)
                    safePrefixValue = utterStartSample * 1000L / targetRate
                    silenceSamples = 0
                    preRoll.clear()
                    preRollCount = 0
                }
                return
            }

            frames.add(frame)
            segmentSamples += frame.size
            if (rms < threshold * 0.75f) silenceSamples += frame.size else silenceSamples = 0
            if (silenceSamples >= endSilenceSamples) {
                finishUtterance(keepTailSilence = true, forcedCut = false)
                safePrefixValue = processedSamples * 1000L / targetRate
            } else if (segmentSamples >= maxSegmentSamples) {
                val tail = copyFrames(frames).let { all ->
                    val keep = min(all.size, (0.25 * targetRate).toInt())
                    all.copyOfRange(all.size - keep, all.size)
                }
                finishUtterance(keepTailSilence = false, forcedCut = true)
                seedCarry(tail)
                safePrefixValue = processedSamples * 1000L / targetRate
            }
        }

        /**
         * Tracks the background noise level as a rolling low percentile of recent
         * frame RMS (~8 s window), rate-limited both ways. The previous tracker
         * only adapted while frames were already quiet; movie scenes with a
         * continuous music/ambience bed stayed above the fixed threshold forever,
         * so VAD never saw sentence gaps and chopped the whole scene into
         * back-to-back max-length ASR segments.
         */
        private fun updateNoiseFloor(frameRms: Float) {
            noiseWindow[noiseWindowPos] = frameRms
            noiseWindowPos = (noiseWindowPos + 1) % NOISE_WINDOW_FRAMES
            if (noiseWindowCount < NOISE_WINDOW_FRAMES) noiseWindowCount++
            noiseFrameCount++
            if (noiseFrameCount % NOISE_RECALC_EVERY_FRAMES != 0 || noiseWindowCount < NOISE_WINDOW_MIN_FRAMES) {
                return
            }
            System.arraycopy(noiseWindow, 0, noiseScratch, 0, noiseWindowCount)
            Arrays.sort(noiseScratch, 0, noiseWindowCount)
            val percentile = noiseScratch[(noiseWindowCount * NOISE_FLOOR_PERCENTILE) / 100]
            val delta = (percentile - noiseFloor).coerceIn(-NOISE_FLOOR_MAX_STEP, NOISE_FLOOR_MAX_STEP)
            noiseFloor += delta
        }

        private fun pushPreRoll(frame: FloatArray) {
            preRoll.addLast(frame)
            preRollCount += frame.size
            while (preRollCount > preRollSamples && preRoll.isNotEmpty()) {
                preRollCount -= preRoll.removeFirst().size
            }
        }

        private fun seedCarry(tail: FloatArray) {
            preRoll.clear()
            preRollCount = 0
            var from = 0
            while (from < tail.size) {
                val n = min(frameSamples, tail.size - from)
                val f = FloatArray(frameSamples)
                System.arraycopy(tail, from, f, 0, n)
                preRoll.addLast(f)
                preRollCount += frameSamples
                from += n
            }
            while (preRollCount > preRollSamples && preRoll.isNotEmpty()) {
                preRollCount -= preRoll.removeFirst().size
            }
            voiceRun = 3
            carryVoiced = true
            voiceOnsetSample = processedSamples.coerceAtLeast(0)
        }

        fun flush() {
            if (inSpeech) {
                if (segmentSamples >= minFinalSamples) {
                    finishUtterance(keepTailSilence = false, forcedCut = false)
                }
                safePrefixValue = processedSamples * 1000L / targetRate
            }
        }

        private fun finishUtterance(keepTailSilence: Boolean, forcedCut: Boolean) {
            if (!inSpeech) return
            val all = copyFrames(frames)
            val usable = if (keepTailSilence) {
                // Short tail helps ASR finish the final consonant; captions end
                // right after speech instead of lingering into the silence.
                val keepTrailing = (0.08 * targetRate).toInt()
                (segmentSamples - silenceSamples + keepTrailing).coerceIn(0, all.size)
            } else all.size
            val speechFrom = (utterStartSample - segmentArrayStartSample).toInt().coerceIn(0, usable)
            val speechSpan = (usable - speechFrom).coerceAtLeast(0)
            val startMs = utterStartSample * 1000 / targetRate
            val endMs = (segmentArrayStartSample + usable) * 1000 / targetRate

            inSpeech = false
            frames.clear()
            segmentSamples = 0
            silenceSamples = 0
            voiceRun = 0
            carryVoiced = false

            if (speechSpan >= minFinalSamples && endMs > minEmitMs && endMs > startMs && running && !cancel.get()) {
                if (!leadingEdgeChecked) {
                    leadingEdgeChecked = true
                    // The decoder window starts mid-speech when seeking backwards into
                    // the look-back range; a caption that begins at the window edge and
                    // ends before the seek target is a clipped tail, not a real line.
                    if (windowStartMs > 0L &&
                        startMs <= windowStartMs + LOOKBACK_EDGE_TOLERANCE_MS &&
                        endMs < seekAnchorMs - LOOKBACK_ANCHOR_GUARD_MS
                    ) {
                        Log.i(TAG, "skip lookback edge fragment ${startMs}-${endMs}ms")
                        return
                    }
                }
                val audio = all.copyOfRange(0, usable)
                val isFirst = utteranceCount == 0
                utteranceCount++
                val bufferAhead = processedMs() - playheadProvider().coerceAtLeast(0L)
                maybeRecoverSpeakerFromOff(utteranceCount, bufferAhead)
                val level = speakerLevel
                val durationMs = (usable - speechFrom) * 1000L / targetRate
                val minDetectMs = if (level >= 1) LIGHT_MIN_DETECT_MS else 2600L
                // Skip change detection on the first utterance after a start /
                // seek only when lookahead is too small to hide its cost; with
                // >= 6 s buffered, detecting keeps the opening speaker turns
                // from being merged without delaying the visible caption.
                val det = detector
                val allowFirst = !isFirst || SpeakerBudgetPolicy.shouldDetectFirst(bufferAhead)
                val doDetect = det != null && det.available && allowFirst &&
                    level < 2 && durationMs >= minDetectMs
                val tDetect = SystemClock.elapsedRealtime()
                val rawCuts = if (doDetect) {
                    det!!.detectChangePoints(
                        audio, speechFrom, usable,
                        cancelled = { !running || cancel.get() },
                        fastMode = level >= 1,
                    )
                } else emptyList()
                val cuts = if (isFirst && rawCuts.isNotEmpty()) {
                    SpeakerBudgetPolicy.filterFirstDetectCuts(rawCuts, speechFrom, usable).also {
                        if (it.size != rawCuts.size) {
                            Log.i(TAG, "first-detect rejected short chunk cuts=$rawCuts kept=$it")
                        }
                    }
                } else rawCuts
                if (doDetect) {
                    val costMs = SystemClock.elapsedRealtime() - tDetect
                    // First-utterance detection is a one-off quality prelude gated on
                    // >= 6 s lookahead. A short opening utterance has a tiny audio
                    // budget, so charging it would push the following full utterance
                    // into LIGHT on slower CPUs. Absorb it only while it fits inside
                    // the already-buffered lookahead.
                    if (isFirst && costMs < bufferAhead) {
                        Log.i(TAG, "first-detect cost=${costMs}ms hidden in ${bufferAhead}ms lookahead")
                    } else {
                        onSpeakerDetectCost(costMs, durationMs, bufferAhead)
                    }
                }
                if (!running || cancel.get()) return
                val embLevel = speakerLevel
                val baseSample = segmentArrayStartSample
                val bounds = ArrayList<Int>(cuts.size + 2)
                bounds.add(speechFrom)
                for (c in cuts) {
                    // Ignore cuts that would leave a tiny chunk instead of dropping
                    // that chunk's audio entirely; nearby speech stays in one piece.
                    if (c - bounds.last() < MIN_SPEAKER_CHUNK_SAMPLES) continue
                    if (usable - c < MIN_SPEAKER_CHUNK_SAMPLES) continue
                    bounds.add(c)
                }
                if (bounds.size == 1) {
                    val (text, lang) = recognize(audio)
                    if (!running || cancel.get()) return
                    val emb = if (det != null && det.available && embLevel < 2) {
                        det.utteranceEmbedding(audio, speechFrom, usable) { !running || cancel.get() }
                    } else null
                    if (!running || cancel.get()) return
                    emitPiece(text, lang, startMs, endMs, forcedCut, emb)
                } else {
                    bounds.add(usable)
                    Log.i(TAG, "speaker-split ${startMs}-${endMs}ms chunks=${bounds.size - 1} cuts=$cuts")
                    for (i in 0 until bounds.size - 1) {
                        if (!running || cancel.get()) break
                        val cs = bounds[i]
                        val ce = bounds[i + 1]
                        val from = if (i == 0) 0 else cs
                        val wav = audio.copyOfRange(from, ce)
                        val (text, lang) = recognize(wav)
                        if (!running || cancel.get()) break
                        // cs / ce index into `audio`, which starts at
                        // segmentArrayStartSample. Add that base so split captions
                        // carry media-time timestamps instead of ~0-6 s and get
                        // discarded by minEmitMs during normal playback.
                        val cStart = (baseSample + cs) * 1000L / targetRate
                        val cEnd = (baseSample + ce) * 1000L / targetRate
                        if (cEnd <= minEmitMs || cEnd <= cStart) {
                            Log.w(TAG, "skip speaker chunk ${cStart}-${cEnd}ms minEmit=$minEmitMs")
                            continue
                        }
                        val lastChunk = i == bounds.size - 2
                        // Only the last chunk can merge with the next utterance; earlier
                        // chunks are a speaker turn and must never be joined.
                        val emb = if (lastChunk && det != null && det.available && embLevel < 2) {
                            det.utteranceEmbedding(audio, cs, ce) { !running || cancel.get() }
                        } else null
                        if (!running || cancel.get()) break
                        if (text.isBlank()) {
                            Log.w(TAG, "blank speaker chunk ${cStart}-${cEnd}ms")
                            continue
                        }
                        emitPiece(
                            text, lang, cStart, cEnd, forcedCut && ce >= usable, emb,
                            noJoinAfter = !lastChunk,
                        )
                    }
                }
            }
        }

        private fun emitPiece(
            text: String,
            lang: String,
            startMs: Long,
            endMs: Long,
            forcedCut: Boolean,
            emb: FloatArray?,
            noJoinAfter: Boolean = false,
        ) {
            if (text.isBlank()) return
            val decision = languageGate.evaluate(
                text = text,
                rawLang = lang,
                durationMs = (endMs - startMs).coerceAtLeast(0L),
                nowMs = startMs,
            )
            if (!decision.accept) {
                Log.i(
                    TAG,
                    "drop utterance ${startMs}-${endMs}ms reason=${decision.reason} " +
                        "rawLang=$lang observed=${decision.observedLang} [$text]",
                )
                return
            }
            val uid = utteranceUid.incrementAndGet()
            registerInflightUtterance(uid, startMs)
            val utt = PreprocUtterance(
                startMs, endMs, decision.text, decision.lang, listOf(uid), emb, forcedCut, noJoinAfter,
            )
            Log.i(
                TAG,
                "utterance ${startMs}-${endMs}ms forced=$forcedCut turnEnd=$noJoinAfter " +
                    "[${decision.text}] lang=${decision.lang}/${decision.reason}",
            )
            offerUtterance(utt)
        }

        private fun offerUtterance(utt: PreprocUtterance): Boolean {
            while (running && !cancel.get()) {
                if (queue.offer(utt, 100, TimeUnit.MILLISECONDS)) return true
            }
            return false
        }

        private fun copyFrames(list: List<FloatArray>): FloatArray {
            var total = 0
            for (f in list) total += f.size
            val out = FloatArray(total)
            var p = 0
            for (f in list) {
                System.arraycopy(f, 0, out, p, f.size)
                p += f.size
            }
            return out
        }

        private fun recognize(audio: FloatArray): Pair<String, String> {
            return try {
                recognizer.recognize(audio)
            } catch (t: Throwable) {
                Log.e(TAG, "recognize failed", t)
                "" to ""
            }
        }

        private fun rms(frame: FloatArray): Float {
            var sum = 0.0
            for (v in frame) sum += v * v
            return sqrt(sum / frame.size).toFloat()
        }
    }

    companion object {
        private const val TAG = "HY-Preproc"
        /**
         * Process-wide single-flight gate for the native ASR + speaker stages.
         * A seek cancels the old session, but an in-flight native call cannot be
         * interrupted; the new producer waits here until the old one has closed
         * its recognizer. This keeps at most one ASR/CAM++ session alive.
         */
        private val asrSessionGate = Semaphore(1, true)
        /** ASR hard segment cap (was 6.2 s); sentence assembly still joins same-speaker pieces. */
        private const val MAX_ASR_SEGMENT_MS = 5800L
        private const val LOOKBACK_DETECT_GUARD_MS = 1000L
        private const val LOOKBACK_EDGE_TOLERANCE_MS = 600L
        private const val LOOKBACK_ANCHOR_GUARD_MS = 200L
        /** Speaker-check soft budgets live in [SpeakerBudgetPolicy]. */
        private const val LIGHT_MIN_DETECT_MS = 3600L
        private const val OFF_PROBE_EVERY = 16
        /** Max time a new producer waits for the previous native session to close. */
        private const val GATE_MAX_WAIT_MS = 1200L
        /** How long the background MT worker waits for a lazily-loaded engine. */
        private const val MT_READY_WAIT_MS = 10_000L
        private const val MT_NOT_READY_RETRY_MS = 1_500L
        private const val TRANSLATION_RETRY_MS = 3_000L
        /** Decode/ASR is parked beyond this many seconds ahead of the playhead. */
        const val DEFAULT_LOOKAHEAD_AHEAD_MS = 45_000L
        /** Cached source clauses are translated this far ahead of the playhead. */
        const val DEFAULT_TRANSLATION_LOOKAHEAD_MS = 90_000L
        private const val SENTENCE_JOIN_GAP_MS = 700L
        private const val SENTENCE_MAX_DURATION_MS = 12_000L
        private const val SENTENCE_MAX_UNITS = 72.0
        private const val SENTENCE_FLUSH_GRACE_MS = 300L
        private const val MIN_SPEAKER_CHUNK_SAMPLES = 450 * 16000 / 1000
        // Offline VAD noise tracker (20 ms frames).
        private const val DEFAULT_NOISE_FLOOR = 0.004f
        private const val MIN_SPEECH_RMS = 0.006f
        private const val NOISE_THRESHOLD_RATIO = 3.2f
        private const val NOISE_WINDOW_FRAMES = 400          // ~8 s
        private const val NOISE_WINDOW_MIN_FRAMES = 20       // wait for 0.4 s of frames
        private const val NOISE_FLOOR_PERCENTILE = 15
        private const val NOISE_RECALC_EVERY_FRAMES = 10     // ~200 ms
        private const val NOISE_FLOOR_MAX_STEP = 0.001f      // per recalculation
    }
}