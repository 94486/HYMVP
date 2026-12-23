package com.hymvp.player.asr

/**
 * Pure thread plan derived from the cores actually visible to the app.
 *
 * The same APK runs on 6-core cut-down Snapdragons and 8-core flagships, so the
 * plan must never be keyed on SoC brand or a fixed 4+4 split. Concurrency is
 * counted by peak simultaneous CPU load:
 *
 *   max(ASR threads, 1 CAM++ native thread) + translation threads
 *
 * CAM++ runs on the offline producer thread before ASR recognition, so it never
 * overlaps ASR and must not be deducted as an extra core. Only UI/player/system
 * cores are reserved:
 *
 *  - 6-core, SenseVoice + CPU MT: ASR 2 + MT 2 = 4 workers, 2 UI cores free
 *  - 6-core, SenseVoice + HTP MT: ASR 3 + MT 1 = 4 workers, 2 UI cores free
 *  - 8-core, SenseVoice + CPU MT: ASR 4 + MT 2 = 6 workers, 2 UI cores free
 *  - 4-core, SenseVoice + CPU MT: ASR 2 + MT 1 = 3 workers, 1 UI core free
 *
 * CPU translation is capped at 2 threads because VoxNexus Q4_0 is memory-bound
 * and reaches ~99 tok/s per core in the reference benchmark. Hexagon HTP only
 * needs 1 CPU plumbing thread, freeing one more core for ASR on HY installs.
 */
internal data class ThreadPlan(
    val cores: Int,
    val asrThreads: Int,
    val mtThreads: Int,
    val uiReserve: Int,
) {
    /** Peak concurrent ASR/translation CPU workers; CAM++ fits inside the producer slot. */
    val activeCpuThreads: Int
        get() = asrThreads + mtThreads

    /** Active workers plus reserved UI/player/system cores (may leave slack). */
    val plannedCores: Int
        get() = activeCpuThreads + uiReserve
}

internal object ThreadPlanPolicy {
    fun mtThreads(coresRaw: Int, mtOnNpu: Boolean): Int {
        val cores = coresRaw.coerceAtLeast(2)
        return if (mtOnNpu || cores < 6) 1 else 2
    }

    fun compute(
        coresRaw: Int,
        asrType: AsrEngineType,
        translationActive: Boolean,
        hasMt: Boolean,
        mtOnNpu: Boolean,
    ): ThreadPlan {
        val cores = coresRaw.coerceAtLeast(2)
        val uiReserve = when {
            cores >= 6 -> 2
            cores >= 4 -> 1
            else -> 0
        }
        val mt = if (translationActive && hasMt) mtThreads(cores, mtOnNpu) else 0
        val asrBudget = (cores - uiReserve - mt).coerceAtLeast(1)
        val asr = when (asrType) {
            // QNN runs on Hexagon; CPU threads only feed features and the decoder.
            AsrEngineType.PARAKEET_QNN -> minOf(2, asrBudget)
            // CPU Parakeet scales with threads up to 5–6 when no MT is active.
            AsrEngineType.PARAKEET -> minOf(6, asrBudget)
            // SenseVoice is non-autoregressive and saturates well by 4 threads.
            AsrEngineType.SENSEVOICE -> minOf(4, asrBudget)
        }.coerceAtLeast(1)
        return ThreadPlan(
            cores = cores,
            asrThreads = asr,
            mtThreads = mt,
            uiReserve = uiReserve,
        )
    }
}