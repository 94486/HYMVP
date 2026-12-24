package com.hymvp.player.translate

import android.content.Context
import android.os.Handler
import android.os.Looper
import com.hymvp.player.BuildConfig
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * VoxNexus-MT backend (0.6B T5Gemma2 encoder-decoder, Q4_0, CPU).
 *
 * The upstream VoxNexus integration ships a CLI binary that keeps one process per
 * source/target language pair: write a line to stdin, read one translated line from
 * stdout. We reuse that exact binary and model (copied from HyTrans), manage a small
 * worker pool, and expose the same [TranslationEngine] contract as [LlamaServer].
 *
 * No server port / SSE here: results are returned as a complete string and [onDelta]
 * is invoked once at the end. That is fine for the caption pipelines which always
 * wait for the complete clause.
 */
class VoxNexusEngine(
    private val context: Context,
    private val modelPath: String,
    private val listener: (MtState, String, String) -> Unit,
) : TranslationEngine {
    private val libDir: String = context.applicationInfo.nativeLibraryDir
    private val bin = File(libDir, "libvoxnexus_cli.so")
    private val model = File(modelPath)
    private val logFile = File(context.filesDir, "voxnexus.log")
    private val workers = LinkedHashMap<String, VxWorker>()
    private val main = Handler(Looper.getMainLooper())

    @Volatile private var state: MtState = MtState.STOPPED
    @Volatile private var error: String = ""

    override val isReady: Boolean get() = state == MtState.READY
    override val backendLabel: String get() = "VoxNexus CPU"
    override val lastError: String get() = error

    // Serialized like LlamaServer so a retry/release race cannot interleave
    // state transitions with worker teardown.
    @Synchronized
    override fun start() {
        if (state == MtState.LOADING || state == MtState.READY) return
        if (!bin.isFile) {
            fail("内置 VoxNexus 引擎缺失：${bin.absolutePath}")
            return
        }
        if (!model.isFile) {
            fail("翻译模型不存在：${modelPath}")
            return
        }
        error = ""
        state = MtState.READY
        // Workers are spawned lazily on the first translation so the process is
        // created with the actual detected source language.
        emit(MtState.READY, "翻译就绪 · $backendLabel", "cpu")
    }

    @Synchronized
    override fun stop() {
        synchronized(workers) {
            for (w in workers.values) destroyWorker(w)
            workers.clear()
        }
        state = MtState.STOPPED
        emit(MtState.STOPPED, "翻译引擎已停止", "cpu")
    }

    private fun fail(message: String) {
        error = message
        state = MtState.ERROR
        emit(MtState.ERROR, message, "cpu")
    }

    private fun emit(s: MtState, detail: String, backend: String) {
        // Same contract as LlamaServer: state callbacks always land on the main thread,
        // even when stop() is invoked from the background teardown thread.
        main.post { listener(s, detail, backend) }
    }

    override fun translate(request: TranslateRequest, cancel: AtomicBoolean, onDelta: (String) -> Unit): String? {
        if (!isReady) throw IllegalStateException(if (error.isNotEmpty()) error else "翻译引擎尚未就绪")
        if (cancel.get()) return null
        val clean = request.text.replace('\r', ' ').replace('\n', ' ').trim()
        if (clean.isEmpty()) return ""
        val tgt = toVoxCode(request.targetCode, target = true)
        var src = toVoxSource(request.sourceLang)
        if (src.isEmpty()) src = if (tgt == "zh-Hans" || tgt == "zh-Hant") "en" else "zh-Hans"
        // Same language -> nothing to translate; avoids spawning a redundant worker
        // (important for VoxNexus which expects a concrete src/tgt pair).
        if (src == tgt) {
            if (!cancel.get()) onDelta(clean)
            return if (cancel.get()) null else clean
        }
        val join = if (tgt == "zh-Hans" || tgt == "zh-Hant" || tgt == "ja") "" else " "
        val pieces = splitLine(clean)
        val full = StringBuilder()
        for ((idx, piece) in pieces.withIndex()) {
            if (cancel.get()) return null
            val translated = translatePiece(piece, src, tgt, cancel) ?: return null
            if (idx > 0) full.append(join)
            full.append(translated)
        }
        val result = full.toString().replace(Regex("\\r?\\n+"), " ").trim()
        if (cancel.get()) return null
        onDelta(result)
        return result
    }

    private fun toVoxSource(lang: String): String {
        // Accept raw SenseVoice tags as well as plain codes: "<|zh|>" -> "zh".
        val l = lang.replace("<|", " ").replace("|>", " ").trim().lowercase(Locale.ROOT)
            .split(Regex("\\s+"))
            .firstOrNull { it.matches(Regex("[a-z]{2,3}(-[a-z0-9]+)?")) }
            .orEmpty()
        if (l.isEmpty()) return ""
        return when {
            l == "zh" || l == "zh-cn" || l == "zh_cn" || l == "zh-hans" || l.startsWith("cmn") -> "zh-Hans"
            l == "yue" || l == "zh-tw" || l == "zh_tw" || l == "zh-hant" || l == "zh-hk" -> "zh-Hant"
            l == "tl" -> "fil"
            else -> l
        }
    }

    private fun toVoxCode(code: String, target: Boolean): String {
        val l = code.trim().lowercase(Locale.ROOT)
        return when {
            l == "zh" || l == "zh-cn" || l == "zh-hans" -> "zh-Hans"
            l == "zh-tw" || l == "zh-hant" || l == "yue" -> "zh-Hant"
            l == "tl" -> "fil"
            l == "en" -> "en"
            l == "ja" -> "ja"
            l == "ko" -> "ko"
            else -> l
        }
    }

    /** Same chunking rule as HyTrans' splitVoxLine: keep pieces <= 120 chars on natural boundaries. */
    private fun splitLine(line: String, maxLen: Int = 120): List<String> {
        val out = ArrayList<String>()
        var rest = line.trim()
        if (rest.isEmpty()) return out
        val stops = "。！？!?；;，,、. "
        while (rest.length > maxLen) {
            var cut = -1
            for (i in minOf(maxLen, rest.length) - 1 downTo 12) {
                if (stops.indexOf(rest[i]) >= 0) {
                    cut = i + 1
                    break
                }
            }
            if (cut <= 0) cut = maxLen
            val head = rest.substring(0, cut).trim()
            if (head.isNotEmpty()) out.add(head)
            rest = rest.substring(cut).trim()
        }
        if (rest.isNotEmpty()) out.add(rest)
        return out
    }

    private fun translatePiece(piece: String, src: String, tgt: String, cancel: AtomicBoolean, retry: Boolean = true): String? {
        val raw = try {
            translateOne(piece, src, tgt, cancel)
        } catch (e: IllegalStateException) {
            val msg = e.message.orEmpty()
            if (retry && !cancel.get() && isDeadWorkerError(msg)) {
                // A stale worker can be torn down by a cancelled request that shared
                // the same language pair; transparently respawn and retry once.
                return translatePiece(piece, src, tgt, cancel, retry = false)
            }
            throw e
        } ?: return null
        val errMsg = raw.second
        if (raw.first != null) return raw.first
        val msg = errMsg ?: "VoxNexus 翻译失败"
        if (retry && !cancel.get() && isDeadWorkerError(msg)) {
            return translatePiece(piece, src, tgt, cancel, retry = false)
        }
        if (Regex("too long|token|length|exceed|长度|过长|超过", RegexOption.IGNORE_CASE).containsMatchIn(msg) && piece.length > 24) {
            val mid = piece.length / 2
            val a = translatePiece(piece.substring(0, mid), src, tgt, cancel) ?: return null
            val b = translatePiece(piece.substring(mid), src, tgt, cancel) ?: return null
            val join = if (tgt == "zh-Hans" || tgt == "zh-Hant" || tgt == "ja") "" else " "
            return a + join + b
        }
        throw IllegalStateException(msg)
    }

    private fun isDeadWorkerError(msg: String): Boolean {
        return msg.contains("已退出") || msg.contains("进程通信失败")
    }

    /** Returns (translation, null) on success, or (null, errorMessage) on engine-level failure. */
    private fun translateOne(text: String, src: String, tgt: String, cancel: AtomicBoolean): Pair<String?, String?>? {
        val line = text.replace('\r', ' ').replace('\n', ' ').trim()
        if (line.isEmpty()) return Pair("", null)
        val key = "$src->$tgt"
        val worker = obtainWorker(key, src, tgt)
        synchronized(worker) {
            try {
                worker.lastError = ""
                worker.stdin.write(line)
                worker.stdin.write("\n")
                worker.stdin.flush()
                val deadline = System.currentTimeMillis() + WORKER_TIMEOUT_MS
                while (true) {
                    if (cancel.get()) {
                        dropWorker(worker, kill = true)
                        return null
                    }
                    val item = worker.lines.poll(100, TimeUnit.MILLISECONDS)
                    if (item == null) {
                        if (System.currentTimeMillis() > deadline) {
                            dropWorker(worker, kill = true)
                            throw IllegalStateException("VoxNexus 翻译超时")
                        }
                        continue
                    }
                    if (item === EOF) {
                        val err = worker.lastError.takeIf { it.isNotBlank() } ?: "VoxNexus 引擎已退出"
                        dropWorker(worker, kill = true)
                        return Pair(null, err)
                    }
                    val out = (item as String).trim()
                    if (out.isEmpty()) {
                        // CLI signals failure by printing an empty line; stderr carries the reason.
                        try {
                            Thread.sleep(60)
                        } catch (_: InterruptedException) {
                        }
                        val err = worker.lastError.takeIf { it.isNotBlank() } ?: "VoxNexus 翻译失败"
                        dropWorker(worker, kill = true)
                        return Pair(null, err)
                    }
                    return Pair(out, null)
                }
            } catch (e: IOException) {
                dropWorker(worker, kill = true)
                throw IllegalStateException("VoxNexus 进程通信失败：${e.message ?: e.javaClass.simpleName}")
            }
        }
    }

    private fun obtainWorker(key: String, src: String, tgt: String): VxWorker {
        synchronized(workers) {
            val existing = workers[key]
            if (existing != null && existing.process.isAlive) return existing
            if (existing != null) {
                destroyWorker(existing)
                workers.remove(key)
            }
            while (workers.size >= MAX_WORKERS) {
                val it = workers.entries.iterator()
                if (!it.hasNext()) break
                val e = it.next()
                destroyWorker(e.value)
                it.remove()
            }
            val w = spawnWorker(src, tgt)
            workers[key] = w
            return w
        }
    }

    private fun dropWorker(worker: VxWorker, kill: Boolean) {
        synchronized(workers) {
            val it = workers.entries.iterator()
            while (it.hasNext()) {
                val e = it.next()
                if (e.value === worker) {
                    it.remove()
                    break
                }
            }
        }
        if (kill) destroyWorker(worker)
    }

    private fun spawnWorker(src: String, tgt: String): VxWorker {
        val threads = com.hymvp.player.asr.ThreadBudget.mtThreads().toString()
        val cmd = listOf(
            bin.absolutePath,
            "-m", modelPath,
            "-s", src,
            "-t", tgt,
            "--max-input-tokens", "512",
            "--max-output-tokens", "512",
            "--threads", threads,
            "--threads-batch", threads,
        )
        val pb = ProcessBuilder(cmd)
        pb.environment()["LD_LIBRARY_PATH"] = libDir
        pb.environment()["GGML_BACKEND_PATH"] = libDir
        val proc = try {
            pb.start()
        } catch (t: Throwable) {
            throw IllegalStateException("启动 VoxNexus 失败：${t.message ?: t.javaClass.simpleName}")
        }
        val w = VxWorker(proc)
        w.stdin = BufferedWriter(OutputStreamWriter(proc.outputStream, StandardCharsets.UTF_8))
        Thread({
            try {
                BufferedReader(InputStreamReader(proc.inputStream, StandardCharsets.UTF_8)).use { reader ->
                    while (true) {
                        val line = reader.readLine() ?: break
                        w.lines.offer(line)
                    }
                }
            } catch (_: Throwable) {
            }
            w.lines.offer(EOF)
        }, "vox-out").apply { isDaemon = true }.start()

        Thread({
            val logLock = Any()
            try {
                BufferedReader(InputStreamReader(proc.errorStream, StandardCharsets.UTF_8)).use { reader ->
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.contains("error", ignoreCase = true) || line.contains("失败") || line.contains("exceed", ignoreCase = true)) {
                            w.lastError = line.take(240)
                        }
                        synchronized(logLock) {
                            try {
                                FileOutputStream(logFile, true).use { fos ->
                                    fos.write((line + "\n").toByteArray(StandardCharsets.UTF_8))
                                }
                            } catch (_: Throwable) {
                            }
                        }
                    }
                }
            } catch (_: Throwable) {
            }
        }, "vox-err").apply { isDaemon = true }.start()
        return w
    }

    private fun destroyWorker(w: VxWorker) {
        try {
            w.stdin.close()
        } catch (_: Throwable) {
        }
        try {
            w.process.destroy()
            if (!w.process.waitFor(800, TimeUnit.MILLISECONDS)) w.process.destroyForcibly()
        } catch (_: Throwable) {
            try {
                w.process.destroyForcibly()
            } catch (_: Throwable) {
            }
        }
    }

    private class VxWorker(val process: Process) {
        lateinit var stdin: BufferedWriter
        val lines = LinkedBlockingQueue<Any>()
        @Volatile var lastError: String = ""
    }

    companion object {
        private const val TAG = "VX-MT"
        private const val MAX_WORKERS = 3
        private const val WORKER_TIMEOUT_MS = 60_000L
        private val EOF = Any()
    }
}