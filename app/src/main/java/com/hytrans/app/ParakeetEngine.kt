package com.hytrans.app

/**
 * 外语语音识别：NVIDIA Parakeet TDT 0.6B v3（Q4_K_M GGUF）+ transcribe.cpp。
 * 非流式，仅支持 16kHz 单声道 float PCM；同一模型不支持并发计算，由本对象串行调用。
 */
object ParakeetEngine {
    init {
        if (supportsArmV82()) {
            System.loadLibrary("parakeet_jni")
        } else {
            System.loadLibrary("parakeet_jni_base")
        }
    }

    private fun supportsArmV82(): Boolean {
        return try {
            val features = java.io.File("/proc/cpuinfo").useLines { lines ->
                lines.firstOrNull { it.startsWith("Features") } ?: ""
            }
            features.contains("asimddp") && features.contains("i8mm") &&
                features.contains("asimdhp") && features.contains("fphp")
        } catch (_: Throwable) {
            false
        }
    }

    @Volatile
    private var ready = false

    @Volatile
    var lastError: String = ""
        private set

    @Synchronized
    fun init(modelPath: String, threads: Int = 4): String {
        if (ready) return ""
        val err = try {
            nativeOpen(modelPath, threads.coerceIn(1, 8))
        } catch (t: Throwable) {
            t.message ?: t.toString()
        }
        if (err.isEmpty()) {
            ready = true
            lastError = ""
        } else {
            lastError = err
        }
        return err
    }

    @Synchronized
    fun recognize(samples: FloatArray, language: String = ""): String {
        if (!ready) throw IllegalStateException(lastError.ifEmpty { "Parakeet 模型尚未加载" })
        val text = nativeRun(samples, samples.size, language)
        if (text.isEmpty()) {
            val err = nativeLastError()
            if (err.isNotEmpty()) {
                lastError = err
                throw IllegalStateException(err)
            }
        }
        return text.trim()
    }

    @Synchronized
    fun reset() {
        try {
            nativeClose()
        } catch (_: Throwable) {
        }
        ready = false
        lastError = ""
    }

    val isReady: Boolean
        get() = ready

    private external fun nativeOpen(modelPath: String, threads: Int): String
    private external fun nativeRun(pcm: FloatArray, nsamples: Int, language: String): String
    private external fun nativeLastError(): String
    private external fun nativeClose()
}