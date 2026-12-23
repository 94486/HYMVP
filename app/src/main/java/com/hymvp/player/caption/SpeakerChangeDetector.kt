package com.hymvp.player.caption

import android.util.Log
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractor
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractorConfig
import kotlin.math.PI
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Internal speaker-change detector (never shown in the UI).
 *
 * Uses the CAM++ speaker embedding model through sherpa-onnx's JNI binding to
 * decide whether two parts of the audio belong to the same voice. It only needs
 * "did the speaker change here?", not identities, so no clustering / numbering
 * is performed.
 *
 * Lifecycle / performance contract:
 *  - the native extractor is process-wide and lazily loaded on first use, so
 *    seeking or starting playback never reloads the 28 MB model;
 *  - all native calls are serialized under [ioLock]; at most one embedding
 *    runs at a time;
 *  - every loop checks [cancelled] before the next embedding, so a seek aborts
 *    a check after at most one in-flight native call (~tens of ms);
 *  - the candidate search uses 1.2 s windows, then verifies around the best
 *    boundary with aggregated left/right embeddings. An optional fast mode
 *    only checks the centre offset for devices that are under CPU pressure.
 */
class SpeakerChangeDetector private constructor(
    private val modelPath: String,
) {
    private val ioLock = Any()
    private var extractor: SpeakerEmbeddingExtractor? = null
    private var loadAttempted = false

    @Volatile private var failed = false

    val available: Boolean get() = !failed

    /** True once the native model session has been created successfully. */
    val isLoaded: Boolean get() = synchronized(ioLock) { extractor != null }

    /** Cosine similarity helper shared by the merge heuristics. */
    fun similarity(a: FloatArray?, b: FloatArray?): Float? {
        if (a == null || b == null) return null
        return cosine(a, b)
    }

    private fun embedding(
        audio: FloatArray,
        fromSample: Int,
        toSample: Int,
        cancelled: () -> Boolean,
    ): FloatArray? {
        if (failed || cancelled()) return null
        val from = fromSample.coerceIn(0, audio.size)
        val to = toSample.coerceIn(0, audio.size)
        if (to - from < MIN_EMBED_SAMPLES) return null
        val slice = if (from == 0 && to == audio.size) audio else audio.copyOfRange(from, to)
        synchronized(ioLock) {
            if (failed || cancelled()) return null
            val ex = ensureLoadedLocked() ?: return null
            if (cancelled()) return null
            return try {
                val stream = ex.createStream()
                try {
                    stream.acceptWaveform(slice, SAMPLE_RATE)
                    stream.inputFinished()
                    if (!ex.isReady(stream)) return null
                    val emb = ex.compute(stream)
                    if (emb.isEmpty()) return null
                    normalize(emb)
                } finally {
                    stream.release()
                }
            } catch (t: Throwable) {
                failed = true
                try { ex.release() } catch (_: Throwable) {}
                extractor = null
                Log.w(TAG, "speaker embedding failed, disabling: ${t.message}")
                null
            }
        }
    }

    /** Must be called with [ioLock] held. */
    private fun ensureLoadedLocked(): SpeakerEmbeddingExtractor? {
        extractor?.let { return it }
        if (failed || loadAttempted) return null
        loadAttempted = true
        return try {
            val t0 = android.os.SystemClock.elapsedRealtime()
            val ex = SpeakerEmbeddingExtractor(
                config = SpeakerEmbeddingExtractorConfig(
                    model = modelPath,
                    numThreads = 1,
                    debug = false,
                    provider = "cpu",
                )
            )
            val probe = ex.createStream()
            val ready: Boolean
            val dim: Int
            try {
                val n = SAMPLE_RATE / 2
                probe.acceptWaveform(
                    FloatArray(n) { i -> (0.02 * sin(2.0 * PI * 220.0 * i / SAMPLE_RATE)).toFloat() },
                    SAMPLE_RATE,
                )
                probe.inputFinished()
                ready = ex.isReady(probe)
                dim = if (ready) ex.dim() else 0
            } finally {
                probe.release()
            }
            val cost = android.os.SystemClock.elapsedRealtime() - t0
            Log.i(
                TAG,
                "speaker model loaded=${modelPath.substringAfterLast('/')} ready=$ready dim=$dim cost=${cost}ms",
            )
            if (!ready) {
                ex.release()
                failed = true
                null
            } else {
                extractor = ex
                ex
            }
        } catch (t: Throwable) {
            failed = true
            Log.w(TAG, "speaker model unavailable: ${t.message}")
            null
        }
    }

    fun utteranceEmbedding(
        audio: FloatArray,
        fromSample: Int,
        toSample: Int,
        cancelled: () -> Boolean = { false },
    ): FloatArray? {
        val from = fromSample.coerceIn(0, audio.size)
        val to = toSample.coerceIn(0, audio.size)
        if (to - from < MIN_UTTERANCE_EMBED_SAMPLES) return null
        return embedding(audio, from, to, cancelled)
    }

    /**
     * Finds internal speaker-change boundaries inside [speechFrom]/[speechTo]
     * (sample indices into [audio]). Returns absolute sample offsets, sorted.
     */
    fun detectChangePoints(
        audio: FloatArray,
        speechFrom: Int,
        speechTo: Int,
        cancelled: () -> Boolean = { false },
        fastMode: Boolean = false,
    ): List<Int> {
        if (!available || cancelled()) return emptyList()
        val out = ArrayList<Int>()
        detectRecursive(audio, speechFrom, speechTo, 0, out, cancelled, fastMode)
        out.sort()
        return out
    }

    private fun detectRecursive(
        audio: FloatArray,
        from: Int,
        to: Int,
        depth: Int,
        out: MutableList<Int>,
        cancelled: () -> Boolean,
        fastMode: Boolean,
    ) {
        if (depth >= MAX_DEPTH || !available || cancelled()) return
        if ((to - from) * 1000L / SAMPLE_RATE < MIN_DETECT_MS) return
        val cut = detectOne(audio, from, to, cancelled, fastMode) ?: return
        out.add(cut)
        detectRecursive(audio, from, cut, depth + 1, out, cancelled, fastMode)
        detectRecursive(audio, cut, to, depth + 1, out, cancelled, fastMode)
    }

    private fun detectOne(
        audio: FloatArray,
        from: Int,
        to: Int,
        cancelled: () -> Boolean,
        fastMode: Boolean,
    ): Int? {
        val len = to - from
        if (len < WINDOW_SAMPLES + HOP_SAMPLES) return null
        val t0 = android.os.SystemClock.elapsedRealtime()
        val starts = ArrayList<Int>()
        var p = from
        while (p + WINDOW_SAMPLES <= to) {
            starts.add(p)
            p += HOP_SAMPLES
        }
        if (starts.size < 3) return null
        val winRms = starts.map { rms(audio, it, it + WINDOW_SAMPLES) }
        val maxRms = winRms.maxOrNull() ?: return null
        if (maxRms <= 1e-6f) return null

        var embsUsed = 0
        val embs = ArrayList<FloatArray?>(starts.size)
        for (i in starts.indices) {
            if (cancelled()) {
                Log.i(TAG, "speaker-check cancelled ${from * 1000L / SAMPLE_RATE}-${to * 1000L / SAMPLE_RATE}ms embs=$embsUsed")
                return null
            }
            // Skip silent / pause windows: their embeddings are unrelated to any voice.
            val e = if (winRms[i] >= maxRms * LOW_ENERGY_RATIO) {
                embsUsed++
                embedding(audio, starts[i], starts[i] + WINDOW_SAMPLES, cancelled)
            } else null
            embs.add(e)
            if (failed) return null
        }

        var bestPairSim = Float.MAX_VALUE
        var tCandidate = -1
        for (i in starts.indices) {
            val ei = embs[i] ?: continue
            for (j in i + 1 until starts.size) {
                val gap = starts[j] - starts[i]
                if (gap < MIN_PAIR_GAP_SAMPLES) continue
                if (gap > MAX_PAIR_GAP_SAMPLES) break
                val ej = embs[j] ?: continue
                val sim = cosine(ei, ej)
                if (sim < bestPairSim) {
                    bestPairSim = sim
                    tCandidate = (starts[i] + starts[j]) / 2 + WINDOW_SAMPLES / 2
                }
            }
        }
        if (tCandidate < 0) return null

        // Verification stage: compare aggregated left/right audio around the
        // candidate boundary. Only windows within a small radius are tried.
        val minCut = from + MIN_EDGE_SAMPLES
        val maxCut = to - MIN_EDGE_SAMPLES
        if (minCut >= maxCut) return null
        val center = tCandidate.coerceIn(minCut, maxCut)
        val offsets = if (fastMode) intArrayOf(0) else REFINE_OFFSET_SAMPLES
        var bestAgg = Float.MAX_VALUE
        var cut = -1
        var lastT = -1
        for (off in offsets) {
            if (cancelled()) {
                Log.i(TAG, "speaker-check cancelled ${from * 1000L / SAMPLE_RATE}-${to * 1000L / SAMPLE_RATE}ms embs=$embsUsed")
                return null
            }
            val t = (center + off).coerceIn(minCut, maxCut)
            if (t == lastT) continue
            lastT = t
            val lFrom = maxOf(from, t - VERIFY_SIDE_SAMPLES)
            val rTo = minOf(to, t + VERIFY_SIDE_SAMPLES)
            if (t - lFrom < MIN_VERIFY_SIDE_SAMPLES || rTo - t < MIN_VERIFY_SIDE_SAMPLES) continue
            embsUsed += 2
            val le = embedding(audio, lFrom, t, cancelled) ?: continue
            if (cancelled()) return null
            val re = embedding(audio, t, rTo, cancelled) ?: continue
            val sim = cosine(le, re)
            if (sim < bestAgg) {
                bestAgg = sim
                cut = t
            }
        }
        val elapsedBeforeSnap = android.os.SystemClock.elapsedRealtime() - t0
        if (cut < 0 || bestAgg > CHANGE_THRESHOLD) {
            Log.i(
                TAG,
                "speaker-check none ${from * 1000L / SAMPLE_RATE}-${to * 1000L / SAMPLE_RATE}ms " +
                    "windows=${starts.size} pairSim=${"%.2f".format(bestPairSim)} aggSim=${"%.2f".format(bestAgg)} " +
                    "embs=$embsUsed${if (fastMode) " fast" else ""} cost=${elapsedBeforeSnap}ms",
            )
            return null
        }
        val rawCut = cut
        val snapCandidates = SpeakerCutSnap.candidates(audio, cut, from, to, MAX_SNAP_CANDIDATES)
        var refined: Int? = null
        val snapTrace = StringBuilder()
        if (snapCandidates.size == 1) {
            refined = snapCandidates[0]
        } else if (snapCandidates.size > 1) {
            // Energy alone cannot tell a turn pause from a longer sentence-internal
            // pause (e.g. after a short leading "好，"). Check local left/right
            // speaker similarity for the top valleys and prefer a real voice change.
            var bestCand = -1
            var bestSim = Float.MAX_VALUE
            for (cand in snapCandidates) {
                if (cancelled()) return null
                val lf = maxOf(from, cand - SNAP_SIDE_SAMPLES)
                val rt = minOf(to, cand + SNAP_SIDE_SAMPLES)
                if (cand - lf < MIN_EMBED_SAMPLES || rt - cand < MIN_EMBED_SAMPLES) continue
                embsUsed += 2
                val le = embedding(audio, lf, cand, cancelled) ?: continue
                if (cancelled()) return null
                val re = embedding(audio, cand, rt, cancelled) ?: continue
                val sim = cosine(le, re)
                if (snapTrace.isNotEmpty()) snapTrace.append(' ')
                snapTrace.append("${cand * 1000L / SAMPLE_RATE}(${"%.2f".format(sim)})")
                val bestDist = if (bestCand >= 0) kotlin.math.abs(bestCand - cut) else Int.MAX_VALUE
                val better = sim < bestSim - 1e-4 ||
                    (kotlin.math.abs(sim - bestSim) <= 1e-4 && kotlin.math.abs(cand - cut) < bestDist)
                if (better) {
                    bestSim = sim
                    bestCand = cand
                }
            }
            refined = if (bestCand >= 0) bestCand else snapCandidates[0]
        }
        val elapsed = android.os.SystemClock.elapsedRealtime() - t0
        // Ambiguous scores without an actual pause are usually window noise on a
        // single speaker; cutting mid-sentence would hurt ASR more than a miss.
        if (refined == null && bestAgg > PAUSE_GATE_ABOVE) {
            Log.i(
                TAG,
                "speaker-check none ${from * 1000L / SAMPLE_RATE}-${to * 1000L / SAMPLE_RATE}ms " +
                    "pairSim=${"%.2f".format(bestPairSim)} aggSim=${"%.2f".format(bestAgg)} noPause embs=$embsUsed cost=${elapsed}ms",
            )
            return null
        }
        if (refined != null) cut = refined.coerceIn(minCut, maxCut)
        Log.i(
            TAG,
            "speaker-CHANGE ${from * 1000L / SAMPLE_RATE}-${to * 1000L / SAMPLE_RATE}ms " +
                "pairSim=${"%.2f".format(bestPairSim)} aggSim=${"%.2f".format(bestAgg)} " +
                "rawCut=${rawCut * 1000L / SAMPLE_RATE}ms cut=${cut * 1000L / SAMPLE_RATE}ms " +
                "refined=${refined != null} snap=[$snapTrace] embs=$embsUsed${if (fastMode) " fast" else ""} cost=${elapsed}ms",
        )
        return cut
    }

    private fun rms(audio: FloatArray, from: Int, to: Int): Float {
        var sum = 0.0
        for (i in from until to) {
            val v = audio[i]
            sum += v * v
        }
        return sqrt(sum / (to - from).coerceAtLeast(1)).toFloat()
    }

    private fun normalize(v: FloatArray): FloatArray {
        var n = 0.0
        for (x in v) n += x * x
        n = sqrt(n)
        if (n <= 1e-9) return v
        val out = FloatArray(v.size)
        val inv = (1.0 / n).toFloat()
        for (i in v.indices) out[i] = v[i] * inv
        return out
    }

    /** Releases the native session (only used when the shared model path changes). */
    private fun close() {
        synchronized(ioLock) {
            try { extractor?.release() } catch (_: Throwable) {}
            extractor = null
            loadAttempted = false
        }
    }

    companion object {
        private const val TAG = "HY-Speaker"
        private const val SAMPLE_RATE = 16000
        private const val WINDOW_SAMPLES = 1200 * SAMPLE_RATE / 1000   // 1.2 s
        private const val HOP_SAMPLES = 500 * SAMPLE_RATE / 1000       // 0.5 s
        private const val MIN_EMBED_SAMPLES = 500 * SAMPLE_RATE / 1000
        private const val MIN_UTTERANCE_EMBED_SAMPLES = 800 * SAMPLE_RATE / 1000
        private const val MIN_DETECT_MS = 2600L
        private const val MIN_EDGE_SAMPLES = 550 * SAMPLE_RATE / 1000
        private const val MIN_PAIR_GAP_SAMPLES = 800 * SAMPLE_RATE / 1000
        private const val MAX_PAIR_GAP_SAMPLES = 2600 * SAMPLE_RATE / 1000
        private const val VERIFY_SIDE_SAMPLES = 2400 * SAMPLE_RATE / 1000
        private const val MIN_VERIFY_SIDE_SAMPLES = 500 * SAMPLE_RATE / 1000
        private const val SNAP_SIDE_SAMPLES = 800 * SAMPLE_RATE / 1000
        private const val MAX_SNAP_CANDIDATES = 2
        // Host sweep: centre ±0.4 s matches a 0.2 s grid in accuracy on the 40-mix
        // set while cutting verify embeddings from 10 to 6.
        private val REFINE_OFFSET_SAMPLES = intArrayOf(-6400, 0, 6400)
        private const val MAX_DEPTH = 2
        private const val LOW_ENERGY_RATIO = 0.25f

        /**
         * Aggregate left/right similarity below this marks a speaker turn.
         * Measured on real Mandarin voices: same-speaker >= 0.50, cross-speaker
         * (including similar male voices) <= 0.42.
         */
        const val CHANGE_THRESHOLD = 0.42f

        /** Ambiguous aggregate scores additionally require a real pause to cut. */
        private const val PAUSE_GATE_ABOVE = 0.36f

        /** Adjacent utterances are merged into one sentence only when this similar. */
        const val SAME_SPEAKER_MERGE_THRESHOLD = 0.42f

        @Volatile private var shared: SpeakerChangeDetector? = null

        /**
         * Returns the process-wide lazy detector for [modelPath]. Does not load
         * the model yet: the first embedding call creates the native session.
         */
        @Synchronized fun acquire(modelPath: String): SpeakerChangeDetector? {
            if (modelPath.isBlank()) return null
            val cur = shared
            if (cur != null && cur.modelPath == modelPath) return cur
            cur?.close()
            val fresh = SpeakerChangeDetector(modelPath)
            shared = fresh
            return fresh
        }

        fun cosine(a: FloatArray, b: FloatArray): Float {
            if (a.size != b.size) return 0f
            var dot = 0.0
            var na = 0.0
            var nb = 0.0
            for (i in a.indices) {
                dot += a[i] * b[i]
                na += a[i] * a[i]
                nb += b[i] * b[i]
            }
            val d = sqrt(na) * sqrt(nb)
            return if (d <= 1e-9) 0f else (dot / d).toFloat()
        }
    }
}