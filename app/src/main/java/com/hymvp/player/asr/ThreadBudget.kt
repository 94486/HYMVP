package com.hymvp.player.asr

import android.content.Context
import android.os.Build
import com.hymvp.player.BuildConfig
import java.io.File
import java.util.Locale
import kotlin.math.max
import kotlin.math.min

/**
 * Unified thread budget for ASR + translation on the current device.
 *
 * Qualcomm (TB730FU / SM8650Q):
 *   - Hy-MT3 runs on Hexagon HTP (4 CPU threads are only request plumbing), ASR 4.
 *   - VoxNexus is CPU-only; ASR stays 4, VoxNexus gets 4.
 *
 * MediaTek (Dimensity 9400+ / MT6991) or other non-Qualcomm SoCs with CPU MT:
 *   - Keep ASR + MT below the 8-core count so ExoPlayer/UI retains a core:
 *     Parakeet 4 + CPU MT 3 (7 total), SenseVoice 2 + CPU MT 3.
 *   - With translation disabled there is no MT contention, so Parakeet can use 6.
 */
object ThreadBudget {
    @Volatile private var initialized = false
    @Volatile private var qualcomm = false
    @Volatile private var hexagon = false
    @Volatile private var cores = 8

    @Synchronized
    fun init(context: Context) {
        if (initialized) return
        val app = context.applicationContext
        val hw = Build.HARDWARE?.lowercase(Locale.ROOT).orEmpty()
        var q = hw.contains("qcom") || hw.contains("qualcomm")
        if (!q) {
            try {
                if (Build.VERSION.SDK_INT >= 31) {
                    val soc = Build.SOC_MANUFACTURER?.lowercase(Locale.ROOT).orEmpty()
                    if (soc.contains("qualcomm") || soc == "qti") q = true
                }
            } catch (_: Throwable) {
            }
        }
        if (!q) {
            val mfr = Build.MANUFACTURER?.lowercase(Locale.ROOT).orEmpty()
            q = mfr.contains("qualcomm")
        }
        val dir = app.applicationInfo.nativeLibraryDir
        val hasLibs = File(dir, "libggml-hexagon.so").isFile &&
            File(dir).listFiles()?.any {
                it.name.startsWith("libggml-htp-v") && it.name.endsWith(".so") && it.length() > 100 * 1024
            } == true
        qualcomm = q
        hexagon = q && BuildConfig.MT_ENGINE == "hymt" && hasLibs
        cores = Runtime.getRuntime().availableProcessors().coerceAtLeast(2)
        initialized = true
    }

    private fun ensureInit() {
        if (initialized) return
        val hw = Build.HARDWARE?.lowercase(Locale.ROOT).orEmpty()
        var q = hw.contains("qcom") || hw.contains("qualcomm")
        if (!q) {
            val mfr = Build.MANUFACTURER?.lowercase(Locale.ROOT).orEmpty()
            q = mfr.contains("qualcomm")
        }
        qualcomm = q
        hexagon = false
        cores = Runtime.getRuntime().availableProcessors().coerceAtLeast(2)
        initialized = true
    }

    fun isQualcomm(): Boolean {
        ensureInit()
        return qualcomm
    }

    /** True when Hy-MT3 can use the Hexagon HTP backend on this install/device. */
    fun mtUsesHexagon(): Boolean {
        ensureInit()
        return hexagon
    }

    /**
     * Whether the active translation engine competes with ASR for CPU cores.
     * Hy-MT3 on Hexagon HTP does not; VoxNexus and CPU llama-server do.
     */
    fun isMtCpuBound(translationActive: Boolean, hasMt: Boolean): Boolean {
        ensureInit()
        return translationActive && hasMt && !hexagon
    }

    fun asrThreads(type: AsrEngineType, translationActive: Boolean, hasMt: Boolean): Int {
        ensureInit()
        if (type == AsrEngineType.PARAKEET_QNN) return 2
        val cpuMt = isMtCpuBound(translationActive, hasMt)
        val raw = when {
            qualcomm -> 4
            type == AsrEngineType.PARAKEET -> when {
                cpuMt -> 4
                cores >= 8 -> 6
                cores >= 6 -> 4
                else -> max(2, min(4, cores))
            }
            else -> if (cpuMt) 2 else if (cores >= 6) 4 else max(2, min(4, cores - 1))
        }
        // Leave at least one core for the player/UI while CPU MT is active.
        val maxAllowed = if (cpuMt) max(1, cores - 1) else max(1, cores)
        return raw.coerceIn(1, min(8, maxAllowed))
    }

    /** CPU threads passed to the translation backend. */
    fun mtThreads(): Int {
        ensureInit()
        return if (qualcomm) 4 else 3
    }

    fun preprocQueueCapacity(translationActive: Boolean, hasMt: Boolean): Int {
        return if (isMtCpuBound(translationActive, hasMt)) 4 else 12
    }

    fun describe(translationActive: Boolean, hasMt: Boolean, asrType: AsrEngineType): String {
        ensureInit()
        val cpuMt = isMtCpuBound(translationActive, hasMt)
        return "soc=${if (qualcomm) "qualcomm" else "other"} cores=$cores hex=$hexagon " +
            "asr=${asrThreads(asrType, translationActive, hasMt)} mt=${mtThreads()} " +
            "mtCpu=$cpuMt queue=${preprocQueueCapacity(translationActive, hasMt)}"
    }
}