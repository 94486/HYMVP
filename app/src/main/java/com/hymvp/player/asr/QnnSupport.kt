package com.hymvp.player.asr

import android.content.Context
import android.os.Build
import com.hymvp.player.BuildConfig
import java.io.File
import java.util.Locale

/**
 * Parakeet TDT v3 的 Android QNN（Hexagon HTP）后端仅在 VoxTrans 的骁龙包中提供，
 * 且当前只打包了 SM8650（HTP v75）所需的运行库。HY 版默认使用 Hexagon 运行
 * Hy-MT3，与 QNN ASR 争用 HTP，因此不启用此路径。
 */
object QnnSupport {
    @Volatile
    private var cached: Boolean? = null

    fun isSupported(context: Context): Boolean {
        cached?.let { return it }
        val ok = computeSupported(context.applicationContext)
        cached = ok
        return ok
    }

    private fun computeSupported(context: Context): Boolean {
        if (BuildConfig.MT_ENGINE != "voxnexus" || !BuildConfig.QNN_BUNDLED) return false
        val libDir = try {
            context.applicationInfo.nativeLibraryDir
        } catch (_: Throwable) {
            return false
        }
        val required = listOf(
            "libQnnHtp.so",
            "libQnnHtpPrepare.so",
            "libQnnSystem.so",
            "libQnnHtpV75Stub.so",
            "libQnnHtpV75Skel.so",
            "libsherpa-onnx-jni.so",
        )
        if (required.any { !File(libDir, it).isFile }) return false
        val soc = try {
            if (Build.VERSION.SDK_INT >= 31) Build.SOC_MODEL.orEmpty() else ""
        } catch (_: Throwable) {
            ""
        }
        val model = soc.uppercase(Locale.ROOT)
        // Bundled runtime targets HTP v75 (Snapdragon 8 Gen 3 / 7+ Gen 3 / 8s Gen 3).
        if (model.startsWith("SM8650") || model.startsWith("SM8635") || model.startsWith("SM7675")) return true
        // Fallback for vendor images that leave SoC_MODEL empty.
        val board = (Build.BOARD.orEmpty() + " " + Build.HARDWARE.orEmpty()).lowercase(Locale.ROOT)
        return board.contains("pineapple") || board.contains("sm8650") || board.contains("sm8635") || board.contains("sm7675")
    }
}

/** Native library directory used to load QNN backend libraries from the APK. */
object QnnRuntime {
    @Volatile
    var nativeLibDir: String = ""
        private set
    @Volatile
    private var appContext: Context? = null

    fun init(context: Context, dir: String) {
        appContext = context.applicationContext
        if (dir.isNotBlank()) nativeLibDir = dir
    }

    /** Used by the HTP arbiter before initializing the QNN backend. */
    val context: Context? get() = appContext
}

/**
 * sherpa-onnx's QNN path calls exit(255) from native code when the model libraries
 * fail validation, bypassing Kotlin catch blocks. We write an "inflight" flag
 * before native init and clear it only after the session constructs; if the next
 * launch still sees it, the previous process died during QNN init, so the caller
 * falls back to CPU Parakeet instead of repeating the crash loop.
 */
object QnnGuard {
    private const val PREFS = "qnn_guard"
    private const val KEY_INFLIGHT = "init_inflight"

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun beginInit(context: Context) {
        try { prefs(context).edit().putBoolean(KEY_INFLIGHT, true).commit() } catch (_: Throwable) {}
    }

    fun markInitOk(context: Context) {
        try { prefs(context).edit().putBoolean(KEY_INFLIGHT, false).commit() } catch (_: Throwable) {}
    }

    fun consumeCrashFlag(context: Context): Boolean {
        return try {
            val p = prefs(context)
            if (!p.getBoolean(KEY_INFLIGHT, false)) return false
            p.edit().putBoolean(KEY_INFLIGHT, false).commit()
            true
        } catch (_: Throwable) {
            false
        }
    }
}