package com.hymvp.player.translate

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.hymvp.player.BuildConfig
import com.hymvp.player.asr.HtpArbiter
import com.hymvp.player.asr.ThreadBudget
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.ServerSocket
import java.net.URL
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

enum class MtState { STOPPED, LOADING, READY, ERROR }

/**
 * Runs the same llama.cpp server binary and Hy-MT3 GGUF that were verified in
 * HyTrans. Loopback only. On Snapdragon devices the Hexagon HTP backend is used
 * automatically; every other device (and any failure) falls back to tuned CPU.
 */
class LlamaServer(
    private val context: Context,
    private val modelPath: String,
    private val listener: (MtState, String, String) -> Unit,
) : TranslationEngine {
    private val main = Handler(Looper.getMainLooper())
    private val logFile = File(context.filesDir, "llama-server.log")

    @Volatile private var state: MtState = MtState.STOPPED
    @Volatile private var port: Int = 0
    @Volatile private var backend: String = "cpu"
    @Volatile private var process: Process? = null
    @Volatile private var generation = 0
    @Volatile private var error: String = ""

    override val isReady: Boolean get() = state == MtState.READY && port > 0
    override val backendLabel: String get() = if (backend == "hexagon") "Hexagon NPU" else "CPU"
    val backendId: String get() = backend
    override val lastError: String get() = error

    // start()/stop() are serialized so a retry or HTP-guard release racing the UI
    // cannot spawn two llama-server processes and leak the overwritten handle.
    @Synchronized
    override fun start() {
        if (state == MtState.LOADING || state == MtState.READY) return
        val bin = File(context.applicationInfo.nativeLibraryDir, "libllama_server.so")
        val model = File(modelPath)
        if (!bin.isFile) {
            fail("内置翻译引擎缺失：${bin.absolutePath}")
            return
        }
        if (!model.isFile) {
            fail("翻译模型不存在：${modelPath}")
            return
        }
        val gen = ++generation
        stopProcess()
        val useHex = isHexagonAvailable()
        backend = if (useHex) "hexagon" else "cpu"
        val mtThreads = ThreadBudget.mtThreads()
        val p = pickPort()
        port = p
        state = MtState.LOADING
        error = ""
        emit(MtState.LOADING, "正在加载 ${BuildConfig.MT_DISPLAY_NAME} · $backendLabel", backend)
        Thread({
            try {
                if (useHex) {
                    // VoxTrans QNN uses the same Hexagon HTP: ask it to unload first.
                    HtpArbiter.requestPeerRelease(context.applicationContext)
                    if (gen != generation) return@Thread
                }
                val cmd = mutableListOf(
                    bin.absolutePath,
                    "-m", modelPath,
                    "--host", "127.0.0.1",
                    "--port", p.toString(),
                    "-c", "2048",
                    "-t", mtThreads.toString(),
                    "-ngl", if (useHex) "99" else "0",
                    "--device", if (useHex) "HTP0" else "none",
                    "--jinja",
                    "--alias", "hy-mt3",
                    "-b", "512",
                    "-ub", "512",
                )
                val pb = ProcessBuilder(cmd)
                val libDir = context.applicationInfo.nativeLibraryDir
                pb.environment()["LD_LIBRARY_PATH"] = if (useHex) "$libDir:/vendor/lib64" else libDir
                pb.environment()["GGML_BACKEND_PATH"] = libDir
                if (useHex) {
                    pb.environment()["GGML_HEXAGON_DEVICES"] = "HTP0"
                    pb.environment()["GGML_HEXAGON_LIBHTP_DIR"] = libDir
                }
                pb.redirectErrorStream(true)
                val proc = pb.start()
                if (gen != generation) {
                    proc.destroyForcibly()
                    return@Thread
                }
                process = proc
                Thread({
                    try {
                        proc.inputStream.use { input ->
                            FileOutputStream(logFile, false).use { out ->
                                val buf = ByteArray(8192)
                                while (true) {
                                    val n = input.read(buf)
                                    if (n < 0) break
                                    out.write(buf, 0, n)
                                    out.flush()
                                }
                            }
                        }
                    } catch (_: Exception) {
                    }
                }, "llama-log").start()

                var ready = false
                for (i in 0 until 240) {
                    if (gen != generation) return@Thread
                    if (!proc.isAlive) {
                        fail("翻译引擎进程退出（${proc.exitValue()}）：${tailLog()}")
                        return@Thread
                    }
                    if (health(p)) {
                        ready = true
                        break
                    }
                    Thread.sleep(500)
                }
                if (gen != generation) return@Thread
                if (!ready) {
                    proc.destroy()
                    fail("翻译模型加载超时：${tailLog()}")
                    return@Thread
                }
                state = MtState.READY
                emit(MtState.READY, "翻译就绪 · $backendLabel", backend)
                val code = proc.waitFor()
                if (gen == generation && state == MtState.READY) {
                    fail("翻译引擎运行中退出（$code）：${tailLog()}")
                }
            } catch (t: Throwable) {
                if (gen == generation) fail("启动翻译引擎失败：${t.message ?: t.javaClass.simpleName}")
            }
        }, "llama-start").start()
    }

    @Synchronized
    override fun stop() {
        generation++
        stopProcess()
        state = MtState.STOPPED
        port = 0
        emit(MtState.STOPPED, "翻译引擎已停止", backend)
    }

    private fun fail(message: String) {
        error = message
        state = MtState.ERROR
        Log.e(TAG, message)
        emit(MtState.ERROR, message, backend)
    }

    private fun stopProcess() {
        val p = process
        process = null
        if (p != null) {
            try {
                p.destroy()
                if (!p.waitFor(1500, java.util.concurrent.TimeUnit.MILLISECONDS)) p.destroyForcibly()
            } catch (_: Exception) {
                try {
                    p.destroyForcibly()
                } catch (_: Exception) {
                }
            }
        }
    }

    private fun emit(s: MtState, detail: String, b: String) {
        main.post { listener(s, detail, b) }
    }

    private fun isHexagonAvailable(): Boolean {
        return ThreadBudget.mtUsesHexagon()
    }

    /**
     * Blocking streaming translation. Must only be called from one worker thread.
     * Returns null when [cancel] was set, otherwise the full translated text.
     */
    @Throws(Exception::class)
    override fun translate(request: TranslateRequest, cancel: AtomicBoolean, onDelta: (String) -> Unit): String? {
        val text = request.text.trim()
        val targetZh = request.targetPromptName
        if (!isReady) throw IllegalStateException(if (error.isNotEmpty()) error else "翻译引擎尚未就绪")
        if (cancel.get()) return null
        if (text.isEmpty()) return ""
        val primaryPrompt = buildPrompt(text, targetZh, request.context)
        val raw = requestCompletion(primaryPrompt, cancel, onDelta) ?: return null
        val cleaned = HyMtPrompt.clean(raw, text)
        if (!HyMtPrompt.looksLikePromptLeak(cleaned, text)) return cleaned
        // Never let prompt echo reach the subtitle cache: retry once with the
        // official no-context template, then fail so the worker retries later.
        Log.w(TAG, "translation echoed prompt instructions; retrying with plain template")
        if (cancel.get()) return null
        val retryRaw = requestCompletion(HyMtPrompt.build(text, targetZh, ""), cancel) { } ?: return null
        val retry = HyMtPrompt.clean(retryRaw, text)
        if (HyMtPrompt.looksLikePromptLeak(retry, text)) {
            throw IllegalStateException("翻译输出包含指令残留")
        }
        return retry
    }

    @Throws(Exception::class)
    private fun requestCompletion(
        prompt: String,
        cancel: AtomicBoolean,
        onDelta: (String) -> Unit,
    ): String? {
        val body = JSONObject().apply {
            put("model", "hy-mt3")
            put("messages", JSONArray().put(JSONObject().apply {
                put("role", "user")
                put("content", prompt)
            }))
            put("temperature", 0.4)
            put("top_p", 0.6)
            put("top_k", 20)
            put("repeat_penalty", 1.05)
            put("max_tokens", 320)
            put("stream", true)
            put("stream_options", JSONObject().put("include_usage", true))
        }.toString()

        var conn: HttpURLConnection? = null
        try {
            conn = (URL("http://127.0.0.1:$port/v1/chat/completions").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 4000
                readTimeout = 90000
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                setRequestProperty("Accept", "text/event-stream")
            }
            OutputStreamWriter(conn.outputStream, StandardCharsets.UTF_8).use { it.write(body) }
            val code = conn.responseCode
            if (code != 200) {
                val detail = try {
                    conn.errorStream?.bufferedReader(StandardCharsets.UTF_8)?.use { it.readText() }?.take(300).orEmpty()
                } catch (_: Exception) {
                    ""
                }
                throw IllegalStateException("推理请求失败（HTTP $code）$detail")
            }
            val full = StringBuilder()
            BufferedReader(InputStreamReader(conn.inputStream, StandardCharsets.UTF_8)).use { reader ->
                while (true) {
                    if (cancel.get()) return null
                    val line = reader.readLine() ?: break
                    val trimmed = line.trim()
                    if (!trimmed.startsWith("data:")) continue
                    val data = trimmed.substring(5).trim()
                    if (data.isEmpty() || data == "[DONE]") continue
                    try {
                        val j = JSONObject(data)
                        val choices = j.optJSONArray("choices") ?: continue
                        val choice = choices.optJSONObject(0) ?: continue
                        val delta = choice.optJSONObject("delta") ?: continue
                        // The first SSE chunk often carries "content": null (role only).
                        // Android's org.json optString would turn JSONObject.NULL into "null".
                        val content = delta.opt("content")
                        val piece = if (content is String) content else ""
                        if (piece.isNotEmpty()) {
                            if (cancel.get()) return null
                            full.append(piece)
                            onDelta(full.toString())
                        }
                    } catch (_: Exception) {
                    }
                }
            }
            if (cancel.get()) return null
            return full.toString().trim()
        } catch (t: Throwable) {
            if (cancel.get()) return null
            throw t
        } finally {
            try {
                conn?.disconnect()
            } catch (_: Exception) {
            }
        }
    }

    private fun buildPrompt(text: String, targetZh: String, context: String): String =
        HyMtPrompt.build(text, targetZh, context)

    private fun pickPort(): Int {
        return try {
            ServerSocket(0).use { it.reuseAddress = true; it.localPort }
        } catch (_: Exception) {
            18081
        }
    }

    private fun health(p: Int): Boolean {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL("http://127.0.0.1:$p/health").openConnection() as HttpURLConnection).apply {
                connectTimeout = 500
                readTimeout = 800
            }
            conn.responseCode == 200
        } catch (_: Exception) {
            false
        } finally {
            try {
                conn?.disconnect()
            } catch (_: Exception) {
            }
        }
    }

    private fun tailLog(): String {
        return try {
            FileInputStream(logFile).use { input ->
                val len = input.channel.size()
                input.channel.position((len - 700).coerceAtLeast(0))
                val bytes = input.readBytes()
                String(bytes, StandardCharsets.UTF_8).trim().takeLast(600)
            }
        } catch (_: Exception) {
            ""
        }
    }

    companion object {
        private const val TAG = "HY-MT"
    }
}

/**
 * Official Hy-MT3 prompt templates (Chinese prompt + Chinese full target name).
 * Keeping the prompt minimal and instruction-shaped matters: longer custom
 * wrappers caused Hy-MT3 to translate the instructions themselves when the
 * target language was English.
 */
internal object HyMtPrompt {
    private const val MAX_CONTEXT_CHARS = 160

    fun build(text: String, targetZh: String, context: String): String {
        val src = text.trim()
        val ctx = context.replace(Regex("\\s+"), " ").trim().takeLast(MAX_CONTEXT_CHARS)
        return if (ctx.isEmpty()) {
            "将以下文本翻译为${targetZh}，注意只需要输出翻译后的结果，不要额外解释：\n\n${src}"
        } else {
            "${ctx}\n参考上面的信息，把下面的文本翻译成${targetZh}，注意不需要翻译上文，也不要额外解释：\n${src}"
        }
    }

    /** Removes accidental whole-output quote wrapping without touching inner dialogue quotes. */
    fun clean(raw: String, source: String): String {
        val s = raw.replace("\u0000", "").trim()
        val src = source.trim()
        val sourceQuoted = src.length >= 2 &&
            ((src.first() == '"' && src.last() == '"') ||
                (src.first() == '“' && src.last() == '”') ||
                (src.first() == '「' && src.last() == '」'))
        if (!sourceQuoted) {
            val m = Regex("^[\"“「『]([\\s\\S]*)[\"”」』]$").matchEntire(s)
            if (m != null) return m.groupValues[1].trim()
        }
        return s
    }

    private val LEAK_PHRASES = listOf(
        "将以下文本翻译为",
        "注意只需要输出翻译后的结果",
        "参考上面的信息，把下面的文本翻译成",
        "不需要翻译上文",
        "也不要额外解释",
        "上文台词",
        "请翻译引号内的一句台词",
        "translate the line in quotes",
        "refer to the above text",
        "translate the following text",
        "only output the translated result",
        "without any additional explanation",
        "note that you should only output",
    )

    /** True when the model echoed prompt instructions that were not in the source line. */
    fun looksLikePromptLeak(output: String, source: String): Boolean {
        if (output.isBlank()) return false
        val out = output.lowercase(Locale.ROOT)
        val src = source.lowercase(Locale.ROOT)
        return LEAK_PHRASES.any { phrase ->
            val p = phrase.lowercase(Locale.ROOT)
            out.contains(p) && !src.contains(p)
        }
    }
}