package com.hymvp.player.asr

import android.os.SystemClock
import android.util.Log
import androidx.media3.common.C
import com.hymvp.player.player.PcmPacket
import com.hymvp.player.player.PcmTap
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

enum class AsrState { STOPPED, LOADING, READY, ERROR }

interface StreamingAsrListener {
    fun onAsrState(state: AsrState, detail: String)
    fun onSpeechStart(seq: Int)

    /**
     * A stable, complete clause ready to translate and display. [utteranceFinal]
     * is true for the tail emitted when the speaker pauses or at the 12 s split.
     */
    fun onAsrClause(seq: Int, clauseIndex: Int, text: String, lang: String, utteranceFinal: Boolean)
    fun onAsrCancel()
}

/**
 * Real-time captions on top of SenseVoice-Small (an offline, non-streaming model).
 *
 *   decoded PCM -> mono 16 kHz -> energy VAD -> rolling utterance buffer
 *       -> SenseVoice every ~600 ms -> LocalAgreement-2 stable prefix commit
 *       -> silence (550 ms) / 12 s cap -> final full-utterance pass
 *
 * Nothing is sent downstream as a "final" until the utterance ends, but stable
 * clauses are emitted while the person is still speaking. That is what makes
 * captions grow continuously instead of appearing all at once.
 *
 * UI pacing (important): the 600 ms partial pass is internal only. A clause is
 * released to the UI/translator only when LocalAgreement has stabilized it AND
 * it is a complete reading unit (sentence punctuation, or ~15 CJK chars /
 * ~30 Latin letters ending at a comma/space). Short "好的。" can be released on
 * punctuation; the remainder waits for the end-of-utterance pass. Normally this
 * yields one subtitle card roughly every 3 seconds, never a 0.5 s flicker.
 */
class StreamingAsrEngine(
    private val tap: PcmTap,
    private val asrSpec: AsrModelSpec,
    private val listener: StreamingAsrListener,
    private val asrThreads: Int = 4,
) {
    @Volatile private var running = false
    private var thread: Thread? = null
    private var recognizer: OfflineAsrRecognizer? = null
    private val isParakeet = asrSpec.type == AsrEngineType.PARAKEET || asrSpec.type == AsrEngineType.PARAKEET_QNN

    // 16 kHz parameters
    private val targetRate = 16000
    private val frameSamples = 320                    // 20 ms
    private val preRollSamples = 4800                 // 300 ms
    private val minPartialSamples = ((if (isParakeet) 0.8 else 0.55) * targetRate).toInt()
    private val basePartialIntervalMs = if (isParakeet) 800 else 420
    private val partialIntervalSamples = (basePartialIntervalMs * targetRate / 1000)
    private val endSilenceSamples = ((if (isParakeet) 0.48 else 0.42) * targetRate).toInt()
    private val maxSegmentSamples = ((if (isParakeet) 5.2 else 8.0) * targetRate).toInt()
    private val carryOverSamples = (0.20 * targetRate).toInt()
    private val minFinalSamples = (0.30 * targetRate).toInt()
    private val parakeetWindowSamples = (3.8 * targetRate).toInt()

    // Resampler state
    private var resampleKey = ""
    private var resampler = Downsampler(16000, 16000)

    // VAD / utterance state (worker thread only)
    private var noiseFloor = 0.004f
    private val preRoll = ArrayDeque<FloatArray>()
    private var preRollCount = 0
    private var voiceRun = 0
    private var inSpeech = false
    private val frames = ArrayList<FloatArray>()
    private var segmentSamples = 0
    private var silenceSamples = 0
    private var lastPartialAtSamples = 0
    private var seq = 0
    private var committed = ""
    private var lastHyp = ""
    private var pendingTail = ""
    private var partialSkipLogged = false
    private var lastLang = ""
    private var emittedFinalForSeq = false
    private val emittedRaw = StringBuilder()
    private var clauseIndex = 0
    /** Session-level language continuity + noise gate; worker thread only. */
    private val languageGate = SubtitleLanguageGate()

    fun start() {
        if (running) return
        running = true
        val t = Thread({ workerLoop() }, "streaming-asr")
        thread = t
        t.start()
    }

    fun stop() {
        if (!running) return
        running = false
        tap.onFlush()
        thread?.interrupt()
        try {
            thread?.join(1800)
        } catch (_: InterruptedException) {
        }
        thread = null
    }

    private fun workerLoop() {
        listener.onAsrState(AsrState.LOADING, "正在加载 ${asrSpec.displayName}…")
        try {
            recognizer = AsrSessionCache.acquire(asrSpec, asrThreads)
            Log.i(TAG, "${asrSpec.displayName} ready threads=$asrThreads window=${if (isParakeet) "3.8s/step0.8s/cut5.2s" else "grow8.0s/step0.42s"}")
            listener.onAsrState(AsrState.READY, "${asrSpec.displayName} 语音识别就绪")
        } catch (t: Throwable) {
            Log.e(TAG, "${asrSpec.displayName} load failed", t)
            listener.onAsrState(AsrState.ERROR, "${asrSpec.displayName} 加载失败：${t.message ?: t.javaClass.simpleName}")
            running = false
            return
        }

        try {
            while (running) {
                val packet = tap.take(100) ?: continue
                if (!running) break
                if (packet.bytes == null) {
                    cancelCurrentUtterance()
                    continue
                }
                processPacket(packet)
            }
        } catch (_: InterruptedException) {
        } catch (t: Throwable) {
            Log.e(TAG, "ASR loop failed", t)
            listener.onAsrState(AsrState.ERROR, "实时识别异常：${t.message ?: t.javaClass.simpleName}")
        } finally {
            resetUtteranceState()
            try {
                recognizer?.close()
            } catch (_: Throwable) {
            }
            recognizer = null
            listener.onAsrState(AsrState.STOPPED, "语音识别已停止")
        }
    }

    private fun processPacket(packet: PcmPacket) {
        val mono = decodeToMono(packet) ?: return
        if (mono.isEmpty()) return
        val resampled = resample(packet.sampleRate, mono)
        for (sample in resampled) {
            feedSampleImpl(sample)
        }
    }

    private fun decodeToMono(packet: PcmPacket): FloatArray? {
        val bytes = packet.bytes ?: return null
        val ch = packet.channelCount
        if (ch <= 0) return null
        return when (packet.encoding) {
            C.ENCODING_PCM_16BIT -> {
                val frameBytes = 2 * ch
                val count = bytes.size / frameBytes
                if (count == 0) return FloatArray(0)
                val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
                val out = FloatArray(count)
                for (i in 0 until count) {
                    var sum = 0f
                    for (c in 0 until ch) sum += bb.short.toFloat() / 32768f
                    out[i] = sum / ch
                }
                out
            }
            C.ENCODING_PCM_FLOAT -> {
                val frameBytes = 4 * ch
                val count = bytes.size / frameBytes
                if (count == 0) return FloatArray(0)
                val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
                val out = FloatArray(count)
                for (i in 0 until count) {
                    var sum = 0f
                    for (c in 0 until ch) sum += bb.float
                    out[i] = (sum / ch).coerceIn(-1f, 1f)
                }
                out
            }
            else -> null
        }
    }

    private fun resample(inputRate: Int, mono: FloatArray): FloatArray {
        val key = "$inputRate"
        if (key != resampleKey) {
            resampleKey = key
            resampler = Downsampler(inputRate, targetRate)
        }
        return resampler.process(mono)
    }

    // Per-frame streaming is done through this smaller helper class so each packet
    // can be split into exact 20 ms VAD frames while preserving carry-over.
    private val frameBuffer = FloatArray(frameSamples)
    private var frameFill = 0

    private fun feedSampleImpl(sample: Float) {
        frameBuffer[frameFill++] = sample
        if (frameFill == frameSamples) {
            onFrame(frameBuffer.copyOf())
            frameFill = 0
        }
    }

    private fun onFrame(frame: FloatArray) {
        val rms = rms(frame)
        val threshold = max(MIN_SPEECH_RMS, noiseFloor * 3.0f)
        if (!inSpeech) {
            pushPreRoll(frame)
            if (rms > threshold) {
                voiceRun++
            } else {
                voiceRun = 0
                if (rms < 0.04f) {
                    noiseFloor = (noiseFloor * 0.995f + min(rms, 0.02f) * 0.005f).coerceIn(0.001f, 0.02f)
                }
            }
            if (voiceRun >= 3) {
                beginUtterance()
            }
            return
        }

        appendFrame(frame)
        if (rms > threshold * 0.55f) {
            silenceSamples = 0
        } else {
            silenceSamples += frame.size
        }

        when {
            silenceSamples >= endSilenceSamples -> finishUtterance()
            segmentSamples >= maxSegmentSamples -> finishUtterance(carryOver = true)
            segmentSamples >= minPartialSamples &&
                segmentSamples - lastPartialAtSamples >= effectivePartialIntervalSamples() -> runPartial()
        }
    }

    private fun beginUtterance() {
        seq++
        emittedFinalForSeq = false
        frames.clear()
        segmentSamples = 0
        for (f in preRoll) {
            frames.add(f)
            segmentSamples += f.size
        }
        preRoll.clear()
        preRollCount = 0
        voiceRun = 0
        inSpeech = true
        silenceSamples = 0
        lastPartialAtSamples = segmentSamples
        committed = ""
        lastHyp = ""
        pendingTail = ""
        partialSkipLogged = false
        lastLang = ""
        emittedRaw.setLength(0)
        clauseIndex = 0
        listener.onSpeechStart(seq)
    }

    private fun appendFrame(frame: FloatArray) {
        frames.add(frame)
        segmentSamples += frame.size
    }

    /** Slow down partials when recognition takes longer, bounded to 3 s. */
    private fun effectivePartialIntervalSamples(): Int {
        val ewma = PerfMetrics.asrMs()
        if (ewma <= 0) return partialIntervalSamples
        val adaptiveMs = (ewma * 1.6).toLong().coerceIn(basePartialIntervalMs.toLong(), 3000L)
        return (adaptiveMs * targetRate / 1000L).toInt().coerceAtLeast(partialIntervalSamples)
    }

    private fun runPartial() {
        if (segmentSamples < minPartialSamples || emittedFinalForSeq) return
        // If the ASR worker is behind, skip this partial pass and let the next
        // window (or the final pass) cover it instead of building a backlog.
        if (tap.backlogMs() > PARTIAL_BACKLOG_SKIP_MS) {
            lastPartialAtSamples = segmentSamples
            if (!partialSkipLogged) {
                Log.i(TAG, "partial skip: backlog=${tap.backlogMs()}ms seq=$seq")
                partialSkipLogged = true
            }
            return
        }
        partialSkipLogged = false
        if (isParakeet) runParakeetPartial() else runSenseVoicePartial()
    }

    private fun runSenseVoicePartial() {
        val audio = flattenFrames()
        val rec = recognize(audio) ?: return
        val hyp = rec.first
        lastPartialAtSamples = segmentSamples
        if (hyp.isEmpty()) return
        if (rec.second.isNotEmpty() && rec.second != "nospeech") lastLang = rec.second
        if (lastHyp.isNotEmpty()) {
            val common = commonPrefixLength(lastHyp, hyp)
            if (common > committed.length) {
                val boundary = stableBoundary(hyp, committed.length, common)
                if (boundary > committed.length) {
                    committed = hyp.substring(0, boundary).trimEnd()
                }
            }
        }
        lastHyp = hyp
        Log.i(TAG, "partial seq=$seq audio=${"%.2f".format(segmentSamples / 16000f)}s committed=[$committed] hyp=[$hyp]")
        emitStableClauses()
    }

    /**
     * Parakeet fixed-window streaming:
     *   trailing window <= 4.0 s, step ~1.2 s, hard split at 6.0 s, silence final 0.55 s.
     * Each window is transcribed independently. The current hypothesis is split
     * against the already-committed text using token suffix-prefix overlap, then
     * LocalAgreement-2 commits only the prefix that agrees with the previous window.
     * This keeps each recognition call at ~4 s of audio instead of growing to 12 s.
     */
    private fun runParakeetPartial() {
        val windowStart = max(0, segmentSamples - parakeetWindowSamples)
        val audio = flattenFramesRange(windowStart, segmentSamples)
        val rec = recognize(audio) ?: return
        val hyp = rec.first.trim()
        lastPartialAtSamples = segmentSamples
        if (hyp.isEmpty()) return
        if (rec.second.isNotEmpty() && rec.second != "nospeech") lastLang = rec.second
        val tail = tailAfterCommitted(committed, hyp)
        if (tail == null) {
            Log.i(TAG, "para-window seq=$seq no-overlap window=${windowStart / 16000f}-${segmentSamples / 16000f}s hyp=[$hyp]")
            return
        }
        if (committed.isEmpty() && pendingTail.isEmpty()) {
            pendingTail = tail
            Log.i(TAG, "para-window seq=$seq first window=${windowStart / 16000f}-${segmentSamples / 16000f}s pending=[$pendingTail]")
            return
        }
        val common = commonPrefixLength(pendingTail, tail)
        if (common <= 0) {
            pendingTail = tail
            Log.i(TAG, "para-window seq=$seq no-agreement window=${windowStart / 16000f}-${segmentSamples / 16000f}s pending=[$pendingTail]")
            return
        }
        val boundary = stableBoundary(tail, 0, common)
        if (boundary > 0) {
            committed += tail.substring(0, boundary)
            pendingTail = tail.substring(boundary)
        } else if (!tail.startsWith(pendingTail)) {
            pendingTail = tail
        }
        Log.i(TAG, "para-window seq=$seq window=${windowStart / 16000f}-${segmentSamples / 16000f}s committed=[$committed] pending=[$pendingTail]")
        emitStableClauses()
    }

    /**
     * Returns the part of [hyp] that lies after the token suffix of [committed]
     * matching a token prefix of [hyp], preserving original spacing. Returns null
     * when there is no usable overlap (e.g. the window jumped past committed text).
     */
    private fun tailAfterCommitted(committed: String, hyp: String): String? {
        if (committed.isBlank()) return hyp
        val cTok = overlapTokens(committed)
        val hTok = overlapTokens(hyp)
        if (cTok.isEmpty() || hTok.isEmpty()) return ""
        var maxTry = min(cTok.size, hTok.size)
        while (maxTry > 0) {
            var ok = true
            for (i in 0 until maxTry) {
                if (cTok[cTok.size - maxTry + i].norm != hTok[i].norm) {
                    ok = false
                    break
                }
            }
            if (ok) {
                if (maxTry == hTok.size) return ""
                return hyp.substring(hTok[maxTry - 1].end)
            }
            maxTry--
        }
        return null
    }

    private data class OverlapTok(val norm: String, val end: Int)

    private fun overlapTokens(s: String): List<OverlapTok> {
        val out = ArrayList<OverlapTok>()
        var i = 0
        while (i < s.length) {
            val c = s[i]
            when {
                c.isWhitespace() || !c.isLetterOrDigit() -> i++
                isCjkChar(c) -> {
                    out.add(OverlapTok(c.lowercaseChar().toString(), i + 1))
                    i++
                }
                else -> {
                    val start = i
                    while (i < s.length && s[i].isLetterOrDigit() && !isCjkChar(s[i])) i++
                    out.add(OverlapTok(s.substring(start, i).lowercase(java.util.Locale.ROOT), i))
                }
            }
        }
        return out
    }

    private fun isCjkChar(c: Char): Boolean {
        return c.code in 0x3400..0x9FFF || c.code in 0x3040..0x30FF || c.code in 0xAC00..0xD7AF
    }

    /**
     * Releases only finished reading units from the LocalAgreement-stable prefix.
     * The HUD never sees raw 0.6 s hypotheses.
     */
    private fun emitStableClauses() {
        if (committed.isEmpty()) return
        val emitted = emittedRaw.toString()
        if (emitted.isNotEmpty() && !committed.startsWith(emitted)) return
        var guard = 0
        while (guard++ < 8) {
            val from = emittedRaw.length
            if (from >= committed.length) break
            val pending = committed.substring(from)
            val cut = chooseClauseEnd(pending) ?: break
            if (cut <= 0) break
            val raw = pending.substring(0, cut)
            emittedRaw.append(raw)
            val clause = raw.trim()
            if (clause.isNotEmpty() && clause.any { it.isLetterOrDigit() }) {
                val decision = languageGate.evaluate(
                    text = clause,
                    rawLang = lastLang,
                    durationMs = segmentSamples * 1000L / targetRate,
                    nowMs = SystemClock.elapsedRealtime(),
                )
                if (decision.accept) {
                    clauseIndex++
                    Log.i(TAG, "clause seq=$seq #$clauseIndex final=false [${decision.text}] lang=${decision.lang}/${decision.reason}")
                    listener.onAsrClause(seq, clauseIndex, decision.text, decision.lang, false)
                } else {
                    Log.i(TAG, "drop clause seq=$seq final=false reason=${decision.reason} rawLang=$lastLang [$clause]")
                }
            }
        }
    }

    private fun chooseClauseEnd(text: String): Int? {
        // 1) Complete sentence punctuation: emit immediately, even for short "好的。".
        for (i in text.indices) {
            val c = text[i]
            if (c in "。！？!?；;…\n") {
                if (clauseUnits(text.substring(0, i)) >= 1.0) return i + 1
            } else if (c == '.') {
                val end = i + 1
                val boundary = end == text.length || text[end].isWhitespace()
                if (boundary && clauseUnits(text.substring(0, i)) >= 3.0) return end
            }
        }
        val total = clauseUnits(text)
        if (total < CLAUSE_UNITS) return null
        // 2) Prefer a natural comma/space boundary so a card is a full phrase.
        var i = text.length - 1
        while (i > 0) {
            val c = text[i]
            if (c in "，,、：:" || c.isWhitespace()) {
                if (clauseUnits(text.substring(0, i)) >= CLAUSE_UNITS * 0.45) return i + 1
            }
            i--
        }
        // 3) Unpunctuated speech / run-on subtitle: hard split at the unit threshold.
        if (total >= CLAUSE_UNITS * 2.2) {
            var units = 0.0
            for (j in text.indices) {
                units += charUnits(text[j])
                if (units >= CLAUSE_UNITS) return j + 1
            }
        }
        return null
    }

    private fun clauseUnits(text: String): Double {
        var u = 0.0
        for (c in text) u += charUnits(c)
        return u
    }

    private fun charUnits(c: Char): Double {
        return when {
            c.code in 0x3400..0x9FFF || c.code in 0x3040..0x30FF || c.code in 0xAC00..0xD7AF -> 1.0
            c.isLetterOrDigit() -> 0.5
            else -> 0.0
        }
    }

    /** Emits only what has not already been shown; never rewrites an emitted clause. */
    private fun emitFinalTail(finalText: String) {
        val clean = finalText.trim()
        if (clean.isEmpty()) return
        val raw = emittedRaw.toString()
        val tail = when {
            raw.isEmpty() -> clean
            clean.startsWith(raw) -> clean.substring(raw.length).trimStart()
            else -> {
                val common = commonPrefixLength(raw, clean)
                if (common == 0) clean else clean.substring(common).trimStart()
            }
        }
        if (tail.isEmpty() || tail.none { it.isLetterOrDigit() }) return
        val decision = languageGate.evaluate(
            text = tail,
            rawLang = lastLang,
            durationMs = segmentSamples * 1000L / targetRate,
            nowMs = SystemClock.elapsedRealtime(),
        )
        if (!decision.accept) {
            Log.i(TAG, "drop clause seq=$seq final=true reason=${decision.reason} rawLang=$lastLang [$tail]")
            return
        }
        var rest = decision.text
        var guard = 0
        while (rest.isNotEmpty() && guard++ < 8) {
            val cut = if (clauseUnits(rest) > CLAUSE_UNITS * 2.5) {
                chooseClauseEnd(rest) ?: rest.length
            } else rest.length
            val piece = rest.substring(0, cut.coerceIn(1, rest.length)).trim()
            if (piece.isNotEmpty() && piece.any { it.isLetterOrDigit() }) {
                clauseIndex++
                Log.i(TAG, "clause seq=$seq #$clauseIndex final=true [$piece] lang=${decision.lang}/${decision.reason}")
                listener.onAsrClause(seq, clauseIndex, piece, decision.lang, true)
            }
            rest = rest.substring(cut.coerceIn(1, rest.length)).trimStart()
        }
    }

    /**
     * Finalizes the current utterance. [carryOver] keeps the tail of the audio so a
     * long monologue is split at 12 s without dropping words at the boundary.
     */
    private fun finishUtterance(carryOver: Boolean = false) {
        if (!inSpeech || emittedFinalForSeq) {
            resetUtteranceState()
            return
        }
        emittedFinalForSeq = true
        val all = flattenFrames()
        // Trim excessive trailing silence, keeping 160 ms of natural decay.
        val keepTail = min(segmentSamples, (silenceSamples + (0.16 * targetRate).toInt()))
        val usableCount = if (silenceSamples > 0) max(0, segmentSamples - keepTail + (0.16 * targetRate).toInt()) else segmentSamples
        val audio = if (usableCount in 1 until all.size) all.copyOf(usableCount) else all
        val audioSec = segmentSamples / 16000f
        if (segmentSamples >= minFinalSamples) {
            var finalized = false
            if (isParakeet && segmentSamples > parakeetWindowSamples + (0.3 * targetRate).toInt()) {
                // Long Parakeet monologue: recognizing only the trailing window
                // costs ~30% less than a full 5 s final pass. Overlap-merge the tail
                // onto the agreements; fall back to the full pass on mismatch.
                val winStart = max(0, usableCount - parakeetWindowSamples)
                val winAudio = if (winStart in 1 until all.size) all.copyOfRange(winStart, usableCount.coerceAtMost(all.size)) else audio
                val winRec = recognize(winAudio)
                val winText = winRec?.first?.trim().orEmpty()
                if (winRec != null && winRec.second.isNotEmpty() && winRec.second != "nospeech") {
                    lastLang = winRec.second
                }
                val tail = if (winText.isNotEmpty()) tailAfterCommitted(committed, winText) else null
                if (tail != null) {
                    emitFinalTail(committed + tail)
                    finalized = true
                }
            }
            if (!finalized) {
                val rec = recognize(audio)
                val text = rec?.first ?: ""
                if (rec != null && rec.second.isNotEmpty() && rec.second != "nospeech") lastLang = rec.second
                emitFinalTail(text)
            }
        }
        var carryFrames = emptyList<FloatArray>()
        if (carryOver) {
            carryFrames = tailFrames(carryOverSamples)
        }

        // Reset before the next speech can arrive; clauses are already delivered.
        resetUtteranceState()

        if (carryOver && carryFrames.isNotEmpty()) {
            seq++
            emittedFinalForSeq = false
            frames.addAll(carryFrames)
            segmentSamples = carryFrames.sumOf { it.size }
            inSpeech = true
            silenceSamples = 0
            lastPartialAtSamples = segmentSamples
            committed = ""
            lastHyp = ""
            pendingTail = ""
            partialSkipLogged = false
            listener.onSpeechStart(seq)
        }
    }

    private fun recognize(audio: FloatArray): Pair<String, String>? {
        val r = recognizer ?: return null
        return try {
            r.recognize(audio)
        } catch (t: Throwable) {
            Log.e(TAG, "recognize failed", t)
            null
        }
    }

    private fun cancelCurrentUtterance() {
        val had = inSpeech || frames.isNotEmpty()
        resetUtteranceState()
        if (had) listener.onAsrCancel()
    }

    private fun resetUtteranceState() {
        inSpeech = false
        frames.clear()
        segmentSamples = 0
        silenceSamples = 0
        lastPartialAtSamples = 0
        committed = ""
        lastHyp = ""
        pendingTail = ""
        partialSkipLogged = false
        lastLang = ""
        emittedRaw.setLength(0)
        clauseIndex = 0
        preRoll.clear()
        preRollCount = 0
        voiceRun = 0
        frameFill = 0
        emittedFinalForSeq = false
        if (resampleKey.isNotEmpty()) {
            resampler = Downsampler(resampleKey.toInt(), targetRate)
        }
    }

    private fun flattenFrames(): FloatArray {
        val out = FloatArray(segmentSamples)
        var pos = 0
        for (f in frames) {
            System.arraycopy(f, 0, out, pos, f.size)
            pos += f.size
        }
        return out
    }

    /** Copies [startSample, endSample) of the current utterance frames. */
    private fun flattenFramesRange(startSample: Int, endSample: Int): FloatArray {
        val from = startSample.coerceIn(0, segmentSamples)
        val to = endSample.coerceIn(from, segmentSamples)
        val out = FloatArray(to - from)
        var cursor = 0
        var outPos = 0
        for (f in frames) {
            val fStart = cursor
            val fEnd = cursor + f.size
            cursor = fEnd
            if (fEnd <= from) continue
            if (fStart >= to) break
            val copyFrom = max(from, fStart) - fStart
            val copyTo = min(to, fEnd) - fStart
            val n = copyTo - copyFrom
            if (n > 0) {
                System.arraycopy(f, copyFrom, out, outPos, n)
                outPos += n
            }
        }
        return if (outPos == out.size) out else out.copyOf(outPos)
    }

    private fun tailFrames(wantSamples: Int): List<FloatArray> {
        val out = ArrayList<FloatArray>()
        var sum = 0
        for (i in frames.indices.reversed()) {
            out.add(frames[i])
            sum += frames[i].size
            if (sum >= wantSamples) break
        }
        out.reverse()
        return out
    }

    private fun pushPreRoll(frame: FloatArray) {
        preRoll.addLast(frame)
        preRollCount += frame.size
        while (preRollCount > preRollSamples && preRoll.isNotEmpty()) {
            preRollCount -= preRoll.removeFirst().size
        }
    }

    private fun rms(frame: FloatArray): Float {
        var sum = 0.0
        for (s in frame) sum += s * s
        return sqrt(sum / frame.size).toFloat()
    }

    private fun commonPrefixLength(a: String, b: String): Int {
        val n = min(a.length, b.length)
        var i = 0
        while (i < n && a[i] == b[i]) i++
        return i
    }

    /**
     * Commit only at a natural boundary. CJK can be committed per character; Latin
     * text waits for a word boundary so captions never freeze half a word.
     */
    private fun stableBoundary(text: String, from: Int, commonEnd: Int): Int {
        if (commonEnd <= from) return from
        val slice = text.substring(from, commonEnd)
        if (CJK.containsMatchIn(slice)) return commonEnd
        // If the agreed prefix is followed by whitespace/punctuation (or ends the
        // current hypothesis), it is already a complete word boundary.
        if (commonEnd == text.length) return commonEnd
        val next = text[commonEnd]
        if (next.isWhitespace() || next in ",.!?;:，。！？；：") return commonEnd
        // Otherwise common ended in the middle of a Latin word: back up to the
        // previous boundary and commit only complete words.
        var i = commonEnd - 1
        while (i >= from) {
            val c = text[i]
            if (c.isWhitespace()) return i + 1
            if (c in ",.!?;:，。！？；：") return i + 1
            i--
        }
        return from
    }

    /** Streaming mono downsampler with a moving-average anti-alias bucket. */
    private class Downsampler(private val inputRate: Int, private val outputRate: Int) {
        private val ratio = inputRate.toDouble() / outputRate.toDouble()
        private val passthrough = inputRate == outputRate
        private var pos = 0.0
        private var acc = 0.0
        private var count = 0
        private var last = 0f
        private var hasLast = false

        fun process(input: FloatArray): FloatArray {
            if (passthrough) return input
            if (inputRate > outputRate) {
                val out = ArrayList<Float>((input.size / ratio).toInt() + 2)
                for (x in input) {
                    acc += x
                    count++
                    pos += 1.0
                    if (pos >= ratio) {
                        out.add((acc / count).toFloat())
                        acc = 0.0
                        count = 0
                        pos -= ratio
                    }
                }
                return out.toFloatArray()
            }
            // Upsampling (rare): linear interpolation.
            val out = ArrayList<Float>((input.size * ratio).toInt() + 2)
            for (x in input) {
                if (!hasLast) {
                    last = x
                    hasLast = true
                    out.add(x)
                } else {
                    while (pos < 1.0) {
                        out.add((last + (x - last) * pos).toFloat())
                        pos += ratio
                    }
                    pos -= 1.0
                    last = x
                }
            }
            return out.toFloatArray()
        }
    }

    companion object {
        private const val TAG = "HY-ASR"
        private const val MIN_SPEECH_RMS = 0.007f
        private const val CLAUSE_UNITS = 15.0
        private const val PARTIAL_BACKLOG_SKIP_MS = 1000
        private val CJK = Regex("[\\u3400-\\u9fff\\u3040-\\u30ff\\uac00-\\ud7af]")
    }
}