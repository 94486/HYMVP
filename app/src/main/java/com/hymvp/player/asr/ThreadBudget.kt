package com.hymvp.player.asr

import android.content.Context
import android.os.Build
import com.hymvp.player.BuildConfig
import java.io.File
import java.util.Locale

/**
 * Unified thread budget for ASR + CPU translation + CAM++ on the current device.
 *
 * The plan is driven by Runtime.availableProcessors() and engine type rather
 * than the SoC brand: a 6-core Snapdragon must not receive the same 4+4 split
 * as an 8-core flagship. See [ThreadPlanPolicy] for the exact reservation rules.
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

    private fun plan(translationActive: Boolean, hasMt: Boolean, asrType: AsrEngineType): ThreadPlan {
        ensureInit()
        return ThreadPlanPolicy.compute(cores, asrType, translationActive, hasMt, hexagon)
    }

    fun asrThreads(type: AsrEngineType, translationActive: Boolean, hasMt: Boolean): Int {
        return plan(translationActive, hasMt, type).asrThreads
    }

    /** CPU threads passed to the translation backend (1 on <6 cores or HTP; 2 otherwise). */
    fun mtThreads(): Int {
        ensureInit()
        return ThreadPlanPolicy.mtThreads(cores, hexagon)
    }

    fun preprocQueueCapacity(translationActive: Boolean, hasMt: Boolean): Int {
        return if (isMtCpuBound(translationActive, hasMt)) 4 else 12
    }

    fun describe(translationActive: Boolean, hasMt: Boolean, asrType: AsrEngineType): String {
        ensureInit()
        val cpuMt = isMtCpuBound(translationActive, hasMt)
        val p = plan(translationActive, hasMt, asrType)
        return "soc=${if (qualcomm) "qualcomm" else "other"} cores=$cores hex=$hexagon " +
            "uiReserve=${p.uiReserve} camSerialized=true " +
            "asr=${p.asrThreads} mt=${p.mtThreads} mtCfg=${mtThreads()} " +
            "activeCpu=${p.activeCpuThreads} mtCpu=$cpuMt " +
            "queue=${preprocQueueCapacity(translationActive, hasMt)}"
    }
}