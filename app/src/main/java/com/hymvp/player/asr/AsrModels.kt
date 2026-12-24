package com.hymvp.player.asr

import com.hytrans.app.ParakeetEngine
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineSenseVoiceModelConfig
import com.k2fsa.sherpa.onnx.OfflineTransducerModelConfig
import com.k2fsa.sherpa.onnx.QnnConfig
import android.util.Log
import java.util.Locale

enum class AsrEngineType {
    SENSEVOICE,
    PARAKEET,
    PARAKEET_QNN;

    val displayName: String
        get() = when (this) {
            SENSEVOICE -> "SenseVoice-Small"
            PARAKEET -> "Parakeet v3"
            PARAKEET_QNN -> "Parakeet v3 · NPU"
        }
}

/** User-facing ASR preference stored in SharedPreferences. */
enum class AsrChoice(val key: String, val label: String) {
    AUTO("auto", "自动"),
    SENSEVOICE("sensevoice", "SenseVoice"),
    PARAKEET("parakeet", "Parakeet v3"),
    PARAKEET_QNN("parakeet_qnn", "Parakeet v3 · NPU");

    val description: String
        get() = when (this) {
            AUTO -> "优先使用 SenseVoice，缺失时使用 Parakeet"
            SENSEVOICE -> "中 / 英 / 日 / 韩 / 粤，速度快"
            PARAKEET -> "25 种欧洲语言（按需导入）"
            PARAKEET_QNN -> "骁龙 HTP 加速（按需导入）；失败回退 CPU"
        }

    companion object {
        fun fromKey(raw: String?): AsrChoice {
            val k = raw?.trim()?.lowercase(Locale.ROOT).orEmpty()
            return entries.firstOrNull { it.key == k } ?: AUTO
        }
    }
}

data class AsrModelSpec(
    val type: AsrEngineType,
    val modelPath: String,
    val tokensPath: String? = null,
    /** CPU fallback when the QNN backend cannot be initialised or fails decoding. */
    val fallbackSpec: AsrModelSpec? = null,
) {
    val displayName: String get() = type.displayName
}

/** Small common surface over SenseVoice (sherpa-onnx) and Parakeet (transcribe.cpp JNI). */
interface OfflineAsrRecognizer : AutoCloseable {
    /** Returns (text, source language tag). Called from a single worker thread. */
    fun recognize(samples: FloatArray): Pair<String, String>
    /** Runs a tiny silent pass to page in native kernels without touching perf stats. */
    fun warmUp() {}
    override fun close()
}

internal interface NativeAsrSession : AutoCloseable {
    fun recognize(samples: FloatArray): Pair<String, String>
    override fun close()
}

private class SenseVoiceNativeSession(
    modelPath: String,
    tokensPath: String,
    threads: Int,
) : NativeAsrSession {
    private val recognizer: OfflineRecognizer = OfflineRecognizer(
        config = OfflineRecognizerConfig(
            featConfig = FeatureConfig(sampleRate = 16000, featureDim = 80),
            modelConfig = OfflineModelConfig(
                senseVoice = OfflineSenseVoiceModelConfig(
                    model = modelPath,
                    // Keep auto for mixed-language dialogue; spurious language
                    // flips / noise are filtered after decoding instead.
                    language = "auto",
                    useInverseTextNormalization = true,
                ),
                tokens = tokensPath,
                numThreads = threads.coerceIn(1, 8),
                provider = "cpu",
                debug = false,
            ),
            decodingMethod = "greedy_search",
        )
    )

    override fun recognize(samples: FloatArray): Pair<String, String> {
        val stream = recognizer.createStream()
        return try {
            stream.acceptWaveform(samples, 16000)
            recognizer.decode(stream)
            val r = recognizer.getResult(stream)
            val lang = parseSenseVoiceLang(r.lang)
            val text = SubtitleLanguageGate.cleanText(r.text)
            // SenseVoice labels background music / applause / laughter with an
            // event tag instead of speech. Those segments routinely carry a few
            // hallucinated characters, so never let them reach the caption layer.
            if (lang == "nospeech" || SubtitleLanguageGate.isNonSpeechEvent(r.event)) {
                "" to lang.ifEmpty { "nospeech" }
            } else {
                text to lang
            }
        } finally {
            try { stream.release() } catch (_: Throwable) {}
        }
    }

    private fun parseSenseVoiceLang(raw: String): String {
        val tokens = raw
            .replace("<|", " ")
            .replace("|>", " ")
            .trim()
            .lowercase(Locale.ROOT)
            .split(Regex("\\s+"))
            .filter { it.isNotEmpty() }
        return tokens.firstOrNull { it in SENSEVOICE_LANGS } ?: tokens.firstOrNull().orEmpty()
    }

    private companion object {
        val SENSEVOICE_LANGS = setOf("zh", "en", "ja", "ko", "yue", "nospeech")
    }

    override fun close() {
        try { recognizer.release() } catch (_: Throwable) {}
    }
}

private class ParakeetNativeSession(
    private val modelPath: String,
    threads: Int,
) : NativeAsrSession {
    init {
        val err = ParakeetEngine.init(modelPath, threads)
        if (err.isNotEmpty()) throw IllegalStateException(err)
    }

    override fun recognize(samples: FloatArray): Pair<String, String> {
        val text = ParakeetEngine.recognize(samples, "").trim()
        return text to LangGuess.guess(text)
    }

    override fun close() {
        try { ParakeetEngine.reset() } catch (_: Throwable) {}
    }
}

private class ParakeetQnnNativeSession(
    modelDir: String,
    tokensPath: String,
    nativeLibDir: String,
) : NativeAsrSession {
    private val recognizer: OfflineRecognizer
    private val dir = modelDir.trimEnd('/')
    private val libDir = nativeLibDir.trimEnd('/')

    init {
        require(libDir.isNotEmpty()) { "缺少 QNN 运行库目录" }
        OfflineRecognizer.prependAdspLibraryPath(libDir)
        recognizer = OfflineRecognizer(
            config = OfflineRecognizerConfig(
                featConfig = FeatureConfig(sampleRate = 16000, featureDim = 80),
                modelConfig = OfflineModelConfig(
                    transducer = OfflineTransducerModelConfig(
                        encoder = "$dir/libencoder.so",
                        decoder = "$dir/libdecoder.so",
                        joiner = "$dir/libjoiner.so",
                        qnnConfig = QnnConfig(
                            backendLib = "$libDir/libQnnHtp.so",
                            systemLib = "$libDir/libQnnSystem.so",
                            contextBinary = "$dir/encoder.bin,$dir/decoder.bin,$dir/joiner.bin",
                            htpPerfMode = true,
                        ),
                    ),
                    tokens = tokensPath,
                    numThreads = 2,
                    provider = "qnn",
                    modelType = "nemo_transducer",
                    debug = false,
                ),
                decodingMethod = "greedy_search",
            )
        )
    }

    override fun recognize(samples: FloatArray): Pair<String, String> {
        // QNN 模型是固定 10 秒输入窗口；超长时按窗口分块，短音频由运行时补齐。
        val text = if (samples.size <= MAX_QNN_WINDOW_SAMPLES) {
            decode(samples)
        } else {
            val parts = ArrayList<String>()
            var offset = 0
            while (offset < samples.size) {
                val end = minOf(offset + MAX_QNN_WINDOW_SAMPLES, samples.size)
                val part = decode(samples.copyOfRange(offset, end)).trim()
                if (part.isNotEmpty()) parts.add(part)
                offset = end
            }
            parts.joinToString(" ").trim()
        }
        return text to LangGuess.guess(text)
    }

    private fun decode(samples: FloatArray): String {
        val stream = recognizer.createStream()
        return try {
            stream.acceptWaveform(samples, 16000)
            recognizer.decode(stream)
            recognizer.getResult(stream).text.trim()
        } finally {
            try { stream.release() } catch (_: Throwable) {}
        }
    }

    override fun close() {
        try { recognizer.release() } catch (_: Throwable) {}
    }

    private companion object {
        const val MAX_QNN_WINDOW_SAMPLES = 10 * 16000
    }
}

internal fun createNativeAsrSession(spec: AsrModelSpec, threads: Int): NativeAsrSession {
    return when (spec.type) {
        AsrEngineType.SENSEVOICE -> {
            val tokens = spec.tokensPath ?: throw IllegalStateException("缺少 tokens.txt")
            SenseVoiceNativeSession(spec.modelPath, tokens, threads)
        }
        AsrEngineType.PARAKEET -> ParakeetNativeSession(spec.modelPath, threads)
        AsrEngineType.PARAKEET_QNN -> {
            val appCtx = QnnRuntime.context
            try {
                val tokens = spec.tokensPath ?: throw IllegalStateException("缺少 QNN tokens.txt")
                // Ask HY (or another sibling) to release the shared Hexagon HTP first.
                QnnRuntime.context?.let { HtpArbiter.requestPeerRelease(it) }
                appCtx?.let { QnnGuard.beginInit(it) }
                val session = ParakeetQnnNativeSession(spec.modelPath, tokens, QnnRuntime.nativeLibDir)
                appCtx?.let { QnnGuard.markInitOk(it) }
                session
            } catch (t: Throwable) {
                appCtx?.let { QnnGuard.markInitOk(it) }
                val fallback = spec.fallbackSpec
                Log.w("HY-Asr", "Parakeet QNN init failed: ${t.message}")
                if (fallback != null) {
                    Log.w("HY-Asr", "Parakeet QNN -> ${fallback.displayName} CPU fallback active")
                    QnnFallbackSession(null, fallback, threads, firstError = t)
                } else {
                    throw IllegalStateException("Parakeet QNN 初始化失败：${t.message ?: t}", t)
                }
            }
        }
    }
}

/**
 * Keeps QNN as the preferred backend but transparently loads CPU Parakeet if the
 * HTP runtime fails either during init or on the first decode (driver, power or
 * memory pressure). The session key stays stable so the fallback remains cached.
 */
private class QnnFallbackSession(
    primary: ParakeetQnnNativeSession?,
    private val fallbackSpec: AsrModelSpec,
    private val threads: Int,
    firstError: Throwable? = null,
) : NativeAsrSession {
    private var qnn: ParakeetQnnNativeSession? = primary
    private var cpu: NativeAsrSession? = null

    init {
        if (qnn == null && firstError != null) {
            // Init already failed; fall back eagerly so the caller gets a working session.
            cpu = createNativeAsrSession(fallbackSpec, threads)
        }
    }

    override fun recognize(samples: FloatArray): Pair<String, String> {
        val active = qnn
        if (active != null) {
            try {
                return active.recognize(samples)
            } catch (t: Throwable) {
                Log.w("HY-Asr", "Parakeet QNN decode failed, falling back to ${fallbackSpec.displayName}: ${t.message}")
                try { active.close() } catch (_: Throwable) {}
                qnn = null
            }
        }
        val c = cpu ?: createNativeAsrSession(fallbackSpec, threads).also {
                    cpu = it
                    Log.w("HY-Asr", "Parakeet QNN -> ${fallbackSpec.displayName} CPU fallback active (decode)")
                }
        return c.recognize(samples)
    }

    override fun close() {
        try { qnn?.close() } catch (_: Throwable) {}
        qnn = null
        try { cpu?.close() } catch (_: Throwable) {}
        cpu = null
    }
}

/**
 * Returns a lease on a cached native ASR session. Reusing the session across
 * seeks / background-return avoids the 0.2-0.7 s model reload.
 */
fun createAsrRecognizer(spec: AsrModelSpec, threads: Int): OfflineAsrRecognizer {
    return AsrSessionCache.acquire(spec, threads)
}

/**
 * Parakeet's JNI returns text only (no language metadata). Translation backends
 * mainly need a hint to pick the right source language, so approximate it from
 * script / high-frequency function words. Falls back to English for Latin text.
 */
object LangGuess {
    private val FR = Regex("\\b(le|la|les|des|une|est|dans|pour|que|qui|pas|avec|vous|nous|je|il|elle|et)\\b")
    private val DE = Regex("\\b(der|die|das|und|ist|nicht|ich|du|wir|sie|mit|für|ein|eine|auf|von|zu)\\b")
    private val ES = Regex("\\b(el|la|los|las|que|de|en|un|una|es|por|para|con|no|se|del|al|como)\\b")
    private val IT = Regex("\\b(il|lo|la|gli|le|che|di|un|una|è|per|con|non|sono|questo|della|del)\\b")
    private val PT = Regex("\\b(o|a|os|as|que|de|em|um|uma|é|para|com|não|do|da|dos|das|se)\\b")
    private val NL = Regex("\\b(de|het|een|en|van|is|niet|ik|je|we|zijn|met|voor|op|dat|die)\\b")

    fun guess(text: String): String {
        val t = text.lowercase(Locale.ROOT)
        if (t.isBlank()) return ""
        if (t.any { it in '\u3040'..'\u30ff' }) return "ja"
        if (t.any { it in '\uac00'..'\ud7af' }) return "ko"
        if (t.any { it in '\u4e00'..'\u9fff' }) return "zh"
        if (t.any { it in '\u0400'..'\u04ff' }) {
            return if (t.contains('і') || t.contains('ї') || t.contains('є') || t.contains('ґ')) "uk" else "ru"
        }
        if (t.any { it in '\u0370'..'\u03ff' }) return "el"
        if (t.contains('ß') || t.contains('ä') || t.contains('ö') || t.contains('ü')) return "de"
        if (t.contains('ñ') || t.contains('¿') || t.contains('¡')) return "es"
        if (t.contains('ã') || t.contains('õ')) return "pt"
        if (t.contains('ł') || t.contains('ą') || t.contains('ę') || t.contains('ś') || t.contains('ż')) return "pl"
        if (t.contains('ř') || t.contains('ě') || t.contains('ů')) return "cs"
        if (t.contains('ő') || t.contains('ű')) return "hu"
        if (t.contains('ă') || t.contains('ș') || t.contains('ț')) return "ro"
        if (t.contains('å') || t.contains('æ') || t.contains('ø')) return "da"
        // High-frequency Latin-script function words.
        val words = t.split(Regex("[^\\p{L}']+")).filter { it.isNotBlank() }.take(60).joinToString(" ")
        val scores = linkedMapOf(
            "fr" to FR.findAll(words).count(),
            "de" to DE.findAll(words).count(),
            "es" to ES.findAll(words).count(),
            "it" to IT.findAll(words).count(),
            "pt" to PT.findAll(words).count(),
            "nl" to NL.findAll(words).count(),
        )
        val best = scores.maxByOrNull { it.value }
        return if (best != null && best.value >= 2) best.key else "en"
    }
}
