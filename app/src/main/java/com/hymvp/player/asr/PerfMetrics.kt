package com.hymvp.player.asr

import kotlin.math.roundToLong

/** Lightweight EWMA timings shared by the offline and live caption pipelines. */
object PerfMetrics {
    @Volatile private var asrMs = 0.0
    @Volatile private var mtMs = 0.0

    @Synchronized
    fun recordAsr(durationMs: Long) {
        if (durationMs !in 1..30_000L) return
        asrMs = if (asrMs <= 0.0) durationMs.toDouble() else asrMs * 0.75 + durationMs * 0.25
    }

    @Synchronized
    fun recordMt(durationMs: Long) {
        if (durationMs !in 1..120_000L) return
        mtMs = if (mtMs <= 0.0) durationMs.toDouble() else mtMs * 0.75 + durationMs * 0.25
    }

    fun asrMs(): Long = asrMs.roundToLong()

    fun mtMs(): Long = mtMs.roundToLong()

    fun snapshot(): Pair<Long, Long> = asrMs() to mtMs()

    /**
     * Adaptive play-ahead buffer:
     *   SenseVoice base 700 ms, Parakeet base 1800 ms.
     *   max(base, (ASR_EWMA + MT_EWMA) * 1.2), capped at 3000 ms.
     */
    fun estimatedResumeAheadMs(engineType: AsrEngineType, translationActive: Boolean): Long {
        val base = when (engineType) {
            AsrEngineType.PARAKEET -> 1800L
            AsrEngineType.PARAKEET_QNN -> 900L
            AsrEngineType.SENSEVOICE -> 700L
        }
        val a = asrMs
        val m = if (translationActive) mtMs else 0.0
        if (a <= 0.0 && m <= 0.0) return base
        return (maxOf(base.toDouble(), (a + m) * 1.2)).roundToLong().coerceIn(base, 3000L)
    }

    @Synchronized
    fun reset() {
        asrMs = 0.0
        mtMs = 0.0
    }
}