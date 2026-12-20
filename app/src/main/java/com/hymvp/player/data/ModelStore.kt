package com.hymvp.player.data

import android.content.Context
import android.net.Uri
import com.hymvp.player.BuildConfig
import com.hymvp.player.asr.AsrChoice
import com.hymvp.player.asr.AsrEngineType
import com.hymvp.player.asr.AsrModelSpec
import com.hymvp.player.asr.QnnSupport
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream

/**
 * All models live in the app's private files directory, so playback and inference
 * never depend on SD-card permissions or a network connection.
 *
 * Models arrive as one offline pack per App (`.zip` with `model-pack.json` first).
 * VoxTrans ships a single complete pack for both APK flavors: the Parakeet QNN
 * entries are marked `requires: snapdragon-htp-v75` so Dimensity / non-HTP-v75
 * devices skip them instead of failing.
 */
class ModelStore(private val context: Context) {
    private val baseDir: File = context.filesDir
    val asrDir = File(baseDir, "asr")
    val asrModel = File(asrDir, "model.int8.onnx")
    val asrTokens = File(asrDir, "tokens.txt")
    val parakeetDir = File(baseDir, "parakeet")
    val parakeetModel = File(parakeetDir, PARAKEET_MODEL_FILE)
    val parakeetQnnDir = File(baseDir, "parakeet_qnn")
    val parakeetQnnEncoder = File(parakeetQnnDir, "libencoder.so")
    val parakeetQnnDecoder = File(parakeetQnnDir, "libdecoder.so")
    val parakeetQnnJoiner = File(parakeetQnnDir, "libjoiner.so")
    val parakeetQnnTokens = File(parakeetQnnDir, "tokens.txt")
    val parakeetQnnEncoderBin = File(parakeetQnnDir, "encoder.bin")
    val parakeetQnnDecoderBin = File(parakeetQnnDir, "decoder.bin")
    val parakeetQnnJoinerBin = File(parakeetQnnDir, "joiner.bin")
    val mtDir = File(baseDir, "models")
    val mtModel = File(mtDir, BuildConfig.MT_MODEL_FILE)
    val speakerDir = File(baseDir, "speaker")
    val speakerModel = File(speakerDir, SPEAKER_MODEL_FILE)

    val hasSenseVoice: Boolean
        get() = asrModel.isFile && asrModel.length() > SENSEVOICE_MIN_BYTES &&
            asrTokens.isFile && asrTokens.length() > 1000L
    val hasParakeet: Boolean
        get() = parakeetModel.isFile && parakeetModel.length() > PARAKEET_MIN_BYTES && hasGgufMagic(parakeetModel)
    val hasParakeetQnn: Boolean
        get() = qnnPartValid(parakeetQnnEncoder, QNN_ENCODER_MIN_BYTES, elf = true) &&
            qnnPartValid(parakeetQnnDecoder, QNN_DECODER_MIN_BYTES, elf = true) &&
            qnnPartValid(parakeetQnnJoiner, QNN_JOINER_MIN_BYTES, elf = true) &&
            qnnPartValid(parakeetQnnTokens, 1000L, elf = false)
    val parakeetQnnContextReady: Boolean
        get() = parakeetQnnEncoderBin.isFile && parakeetQnnEncoderBin.length() > QNN_CONTEXT_ENCODER_MIN_BYTES &&
            parakeetQnnDecoderBin.isFile && parakeetQnnDecoderBin.length() > QNN_CONTEXT_SMALL_MIN_BYTES &&
            parakeetQnnJoinerBin.isFile && parakeetQnnJoinerBin.length() > QNN_CONTEXT_SMALL_MIN_BYTES
    val parakeetQnnBytes: Long
        get() = listOf(parakeetQnnEncoder, parakeetQnnDecoder, parakeetQnnJoiner, parakeetQnnTokens)
            .sumOf { it.length() }
    val hasMt: Boolean
        get() = mtModel.isFile && mtModel.length() > MT_MIN_BYTES && hasGgufMagic(mtModel)
    val hasAsr: Boolean get() = hasSenseVoice || hasParakeet || hasParakeetQnn
    /** Optional CAM++ voice embedding model used only for internal turn-change detection. */
    val hasSpeaker: Boolean
        get() = speakerModel.isFile && speakerModel.length() > SPEAKER_MIN_BYTES
    fun resolveSpeakerModel(): String? = if (hasSpeaker) speakerModel.absolutePath else null
    val isReady: Boolean get() = hasAsr && hasMt

    private fun qnnPartValid(file: File, minBytes: Long, elf: Boolean): Boolean {
        if (!file.isFile || file.length() <= minBytes) return false
        return !elf || hasElfMagic(file)
    }

    private fun hasElfMagic(file: File): Boolean {
        return try {
            FileInputStream(file).use { input ->
                val h = ByteArray(20)
                var got = 0
                while (got < h.size) {
                    val n = input.read(h, got, h.size - got)
                    if (n < 0) break
                    got += n
                }
                if (got < 20) return false
                val magic = h[0] == 0x7f.toByte() && h[1] == 'E'.code.toByte() &&
                    h[2] == 'L'.code.toByte() && h[3] == 'F'.code.toByte()
                // AArch64 little-endian ELF shared object: class=2, data=1, version=1, e_machine=183.
                val cls = h[4].toInt() and 0xff
                val data = h[5].toInt() and 0xff
                val version = h[6].toInt() and 0xff
                val machine = (h[18].toInt() and 0xff) or ((h[19].toInt() and 0xff) shl 8)
                magic && cls == 2 && data == 1 && version == 1 && machine == 183
            }
        } catch (_: Throwable) {
            false
        }
    }

    fun deleteParakeetQnnContext() {
        listOf(parakeetQnnEncoderBin, parakeetQnnDecoderBin, parakeetQnnJoinerBin).forEach {
            try { it.delete() } catch (_: Throwable) {}
        }
    }

    /**
     * Resolves the concrete ASR backend for a user choice. AUTO prefers SenseVoice
     * (the fast 5-language model) and falls back to Parakeet when only that model
     * is installed. Explicit selections require the selected model.
     */
    fun resolveAsr(choice: AsrChoice): AsrModelSpec? {
        val sense = if (hasSenseVoice) AsrModelSpec(AsrEngineType.SENSEVOICE, asrModel.absolutePath, asrTokens.absolutePath) else null
        val parakeet = if (hasParakeet) AsrModelSpec(AsrEngineType.PARAKEET, parakeetModel.absolutePath) else null
        val qnn = if (hasParakeetQnn && QnnSupport.isSupported(context)) {
            AsrModelSpec(
                AsrEngineType.PARAKEET_QNN,
                parakeetQnnDir.absolutePath,
                parakeetQnnTokens.absolutePath,
                // CPU fallback: prefer Parakeet CPU when imported, otherwise bundled SenseVoice.
                fallbackSpec = parakeet ?: sense,
            )
        } else null
        return when (choice) {
            AsrChoice.AUTO -> sense ?: parakeet ?: qnn
            AsrChoice.SENSEVOICE -> sense
            AsrChoice.PARAKEET -> parakeet
            AsrChoice.PARAKEET_QNN -> qnn
        }
    }

    fun statusText(choice: AsrChoice = AsrChoice.AUTO): String {
        val spec = resolveAsr(choice)
        val asr = spec?.let { "${it.displayName} 就绪" } ?: when (choice) {
            AsrChoice.PARAKEET -> "Parakeet 未导入"
            AsrChoice.PARAKEET_QNN -> if (QnnSupport.isSupported(context)) "Parakeet NPU 未导入" else "此设备不支持 Parakeet NPU"
            AsrChoice.SENSEVOICE -> "SenseVoice 未导入"
            AsrChoice.AUTO -> "未导入"
        }
        val mt = if (hasMt) BuildConfig.MT_DISPLAY_NAME else "未导入"
        return "语音 $asr · 翻译 $mt"
    }

    private data class PackTarget(
        val path: String,
        val file: File,
        val label: String,
        val minBytes: Long,
        val elf: Boolean = false,
        val qnnPart: Boolean = false,
    )

    private data class PackFile(
        val target: PackTarget,
        val size: Long,
        val sha256: String,
        val requires: String,
    )

    private data class StagedPackFile(val tmp: File, val target: File)

    /** True only on VoxTrans Snapdragon flavor + hardware backed by HTP v75. */
    private fun qnnUsable(): Boolean =
        BuildConfig.MT_ENGINE == "voxnexus" && BuildConfig.QNN_BUNDLED && QnnSupport.isSupported(context)

    private fun conditionMatches(condition: String): Boolean = when (condition.lowercase(Locale.ROOT)) {
        CONDITION_HTP_V75 -> qnnUsable()
        else -> false
    }

    private fun packTargets(): LinkedHashMap<String, PackTarget> = LinkedHashMap<String, PackTarget>().apply {
        fun add(path: String, file: File, label: String, minBytes: Long, elf: Boolean = false, qnnPart: Boolean = false) {
            put(path, PackTarget(path, file, label, minBytes, elf, qnnPart))
        }
        add("asr/model.int8.onnx", asrModel, "SenseVoice-Small", SENSEVOICE_MIN_BYTES)
        add("asr/tokens.txt", asrTokens, "SenseVoice-Small", 1000L)
        add("parakeet/$PARAKEET_MODEL_FILE", parakeetModel, "Parakeet v3", PARAKEET_MIN_BYTES)
        add("models/${BuildConfig.MT_MODEL_FILE}", mtModel, BuildConfig.MT_DISPLAY_NAME, MT_MIN_BYTES)
        // Optional since 0.5.0: older packs omit it and the pipeline degrades cleanly.
        add("speaker/$SPEAKER_MODEL_FILE", speakerModel, "声纹模型", SPEAKER_MIN_BYTES)
        // VoxTrans (both flavors) shares one complete pack whose manifest lists QNN
        // paths with `requires`; the Dimensity flavor must recognize them to skip them.
        if (BuildConfig.MT_ENGINE == "voxnexus") {
            add("parakeet_qnn/libencoder.so", parakeetQnnEncoder, "Parakeet NPU", QNN_ENCODER_MIN_BYTES, elf = true, qnnPart = true)
            add("parakeet_qnn/libdecoder.so", parakeetQnnDecoder, "Parakeet NPU", QNN_DECODER_MIN_BYTES, elf = true, qnnPart = true)
            add("parakeet_qnn/libjoiner.so", parakeetQnnJoiner, "Parakeet NPU", QNN_JOINER_MIN_BYTES, elf = true, qnnPart = true)
            add("parakeet_qnn/tokens.txt", parakeetQnnTokens, "Parakeet NPU", 1000L, qnnPart = true)
        }
    }

    /** Every file the current App's complete pack manifest must list. */
    private fun packManifestPaths(): List<String> = buildList {
        add("asr/model.int8.onnx")
        add("asr/tokens.txt")
        add("parakeet/$PARAKEET_MODEL_FILE")
        add("models/${BuildConfig.MT_MODEL_FILE}")
        if (BuildConfig.MT_ENGINE == "voxnexus") {
            add("parakeet_qnn/libencoder.so")
            add("parakeet_qnn/libdecoder.so")
            add("parakeet_qnn/libjoiner.so")
            add("parakeet_qnn/tokens.txt")
        }
    }

    private val needsQnn: Boolean get() = qnnUsable()

    /** True once every model needed on this App/device is present (both packs include Parakeet CPU). */
    val isModelPackReady: Boolean
        get() = hasSenseVoice && hasParakeet && hasMt && hasSpeaker && (!needsQnn || hasParakeetQnn)

    val modelPackMissing: List<String>
        get() = buildList {
            if (!hasSenseVoice) add("SenseVoice")
            if (!hasParakeet) add("Parakeet v3")
            if (!hasMt) add(BuildConfig.MT_DISPLAY_NAME)
            if (!hasSpeaker) add("声纹模型")
            if (needsQnn && !hasParakeetQnn) add("Parakeet NPU")
        }

    /**
     * Imports the complete offline model pack (.zip). The pack manifest must be the
     * first entry; every applicable manifest file is verified by size + SHA-256,
     * staged as `.importing`, and swapped in only after the whole pack validates.
     * Entries marked `requires: snapdragon-htp-v75` are skipped on devices that do
     * not match (Dimensity builds or non-HTP-v75 Snapdragon devices). Existing
     * models stay intact on any error. Returns a short status message.
     */
    @Synchronized
    fun importModelPack(uri: Uri, onProgress: (Long, Long, String) -> Unit = { _, _, _ -> }): String {
        val targets = packTargets()
        val expectedPaths = packManifestPaths()
        val allFiles = LinkedHashMap<String, PackFile>()
        val activeFiles = LinkedHashMap<String, PackFile>()
        var activeTotal = 0L
        var skippedCount = 0
        var skipLabelReported = false
        var qnnTouched = false
        val staged = ArrayList<StagedPackFile>()
        var copiedTotal = 0L
        var label = ""
        val input = context.contentResolver.openInputStream(uri)?.let { BufferedInputStream(it, 1024 * 1024) }
            ?: throw IOException("无法读取模型包")

        ZipInputStream(input).use { zip ->
            try {
                // 1) Manifest must be the first entry.
                val manifestEntry = nextNonDirectoryEntry(zip) ?: throw IOException("模型包为空")
                if (manifestEntry.name != PACK_MANIFEST) {
                    throw IOException("模型包格式不正确：首项应为 $PACK_MANIFEST")
                }
                val manifestBytes = readBounded(zip, MAX_MANIFEST_BYTES)
                val manifest = try {
                    JSONObject(String(manifestBytes, Charsets.UTF_8))
                } catch (_: Throwable) {
                    throw IOException("模型包清单损坏")
                }
                if (manifest.optInt("format", 0) != PACK_FORMAT) {
                    throw IOException("模型包版本不受支持")
                }
                if (manifest.optString("packId") != BuildConfig.MODEL_PACK_ID) {
                    val want = if (BuildConfig.MODEL_PACK_ID == "hymt") "HY 字幕播放器" else "VoxTrans"
                    throw IOException("这不是 ${want} 对应的模型包，请下载正确的模型包")
                }
                val arr = manifest.optJSONArray("files") ?: throw IOException("模型包清单缺少文件列表")
                if (arr.length() == 0) throw IOException("模型包清单为空")
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: throw IOException("模型包清单格式错误")
                    val path = o.optString("path")
                    val target = targets[path] ?: throw IOException("模型包包含未知文件：$path")
                    if (allFiles.containsKey(path)) throw IOException("模型包清单重复：$path")
                    val size = o.optLong("size", -1L)
                    val sha = o.optString("sha256").lowercase(Locale.ROOT)
                    if (size <= 0L || sha.length != 64) throw IOException("模型包清单条目无效：$path")
                    val requires = o.optString("requires", "").trim().lowercase(Locale.ROOT)
                    if (requires.isNotEmpty() && requires != CONDITION_HTP_V75) {
                        throw IOException("模型包包含不支持的设备条件：$requires")
                    }
                    allFiles[path] = PackFile(target, size, sha, requires)
                }
                val missing = expectedPaths.filter { !allFiles.containsKey(it) }
                if (missing.isNotEmpty()) throw IOException("模型包缺少必要文件：${missing.joinToString("、")}")

                for ((path, item) in allFiles) {
                    val applies = when {
                        item.target.qnnPart -> qnnUsable()
                        item.requires.isEmpty() -> true
                        else -> conditionMatches(item.requires)
                    }
                    if (applies) {
                        activeFiles[path] = item
                        activeTotal += item.size
                    } else {
                        skippedCount++
                    }
                }

                // 2) Reserve space before producing any large temp file.
                val usable = try { context.filesDir.usableSpace } catch (_: Throwable) { Long.MAX_VALUE }
                val wantQnn = activeFiles.values.any { it.target.qnnPart }
                val need = activeTotal + 128L * 1024 * 1024 +
                    (if (wantQnn && !parakeetQnnContextReady) QNN_CONTEXT_RESERVE_BYTES else 0L)
                if (usable in 1 until need) {
                    throw IOException("存储空间不足：导入模型包还需要约 ${mb(need)} 可用空间")
                }

                // 3) Extract applicable manifest-listed entries in stream order, hashing as we go.
                var entry: ZipEntry? = zip.nextEntry
                while (entry != null) {
                    if (!entry.isDirectory && entry.name != PACK_MANIFEST) {
                        val item = allFiles[entry.name] ?: throw IOException("模型包包含清单外文件：${entry.name}")
                        if (!activeFiles.containsKey(entry.name)) {
                            // Conditional file not applicable to this device: drain & skip.
                            if (!skipLabelReported) {
                                skipLabelReported = true
                                label = "跳过骁龙 HTP v75 专用文件"
                                onProgress(copiedTotal, activeTotal, label)
                            }
                            zip.closeEntry()
                            entry = zip.nextEntry
                            continue
                        }
                        val t = item.target
                        if (t.qnnPart) qnnTouched = true
                        val parent = t.file.parentFile ?: throw IOException("无法创建模型目录")
                        parent.mkdirs()
                        val tmp = File(parent, t.file.name + ".importing")
                        tmp.delete()
                        if (label != t.label) {
                            label = t.label
                            onProgress(copiedTotal, activeTotal, label)
                        }
                        val digest = MessageDigest.getInstance("SHA-256")
                        var copied = 0L
                        try {
                            FileOutputStream(tmp).use { out ->
                                val buf = ByteArray(1024 * 1024)
                                while (true) {
                                    val n = zip.read(buf)
                                    if (n < 0) break
                                    out.write(buf, 0, n)
                                    digest.update(buf, 0, n)
                                    copied += n
                                    copiedTotal += n
                                    if (copied > item.size + 1024 * 1024) {
                                        throw IOException("${entry.name} 大小与清单不符")
                                    }
                                    onProgress(copiedTotal, activeTotal, t.label)
                                }
                                out.flush()
                                out.fd.sync()
                            }
                            if (copied != item.size) {
                                throw IOException("${entry.name} 不完整（${mb(copied)} / ${mb(item.size)}）")
                            }
                            val sha = digest.digest().joinToString("") { b -> (b.toInt() and 0xff).toString(16).padStart(2, '0') }
                            if (sha != item.sha256) throw IOException("${entry.name} 校验失败，模型包可能已损坏")
                            if (tmp.length() <= t.minBytes) throw IOException("${entry.name} 过小，不是有效模型文件")
                            if (t.elf && !hasElfMagic(tmp)) throw IOException("${entry.name} 不是有效的模型库文件")
                            if (t.file == parakeetModel || t.file == mtModel) {
                                if (!hasGgufMagic(tmp)) throw IOException("${entry.name} 不是有效的 GGUF 模型文件")
                            }
                            staged.add(StagedPackFile(tmp, t.file))
                        } catch (e: Throwable) {
                            try { tmp.delete() } catch (_: Throwable) {}
                            throw e
                        }
                    }
                    zip.closeEntry()
                    entry = zip.nextEntry
                }
                if (staged.size != activeFiles.size) {
                    throw IOException("模型包不完整：已解压 ${staged.size} / ${activeFiles.size} 个适用文件")
                }

                // 4) Swap in only after every applicable file passed validation.
                for (s in staged) swapIn(s.tmp, s.target)
            } catch (t: Throwable) {
                for (s in staged) {
                    try { if (s.tmp.exists()) s.tmp.delete() } catch (_: Throwable) {}
                }
                throw t
            }
        }
        if (qnnTouched) deleteParakeetQnnContext()
        if (skippedCount > 0) {
            // Not applicable on this device: remove any stale QNN files from older installs.
            try { parakeetQnnDir.deleteRecursively() } catch (_: Throwable) {}
        }
        onProgress(activeTotal, activeTotal, "完成")
        val skippedNote = if (skippedCount > 0) "；已跳过 $skippedCount 个骁龙 HTP v75 专用文件" else ""
        return "模型包已加载：${staged.size} 个文件（${mb(activeTotal)}）$skippedNote"
    }

    private fun nextNonDirectoryEntry(zip: ZipInputStream): ZipEntry? {
        var e = zip.nextEntry
        while (e != null && e.isDirectory) e = zip.nextEntry
        return e
    }

    private fun readBounded(zip: ZipInputStream, maxBytes: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var total = 0
        while (true) {
            val n = zip.read(buf)
            if (n < 0) break
            total += n
            if (total > maxBytes) throw IOException("模型包清单过大")
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    /** Removes leftovers from an interrupted import; safe to call on startup. */
    fun cleanupStaleImports() {
        // Only VoxTrans on Snapdragon HTP v75 can use Parakeet QNN. Drop QNN files left
        // by a previous Snapdragon install on Dimensity or non-HTP-v75 devices.
        if (!qnnUsable()) {
            try { parakeetQnnDir.deleteRecursively() } catch (_: Throwable) {}
        }
        for (dir in listOf(asrDir, parakeetDir, parakeetQnnDir, mtDir)) {
            try {
                dir.listFiles()?.filter { it.name.endsWith(".importing") || it.name.endsWith(".bak") }?.forEach {
                    if (it.name.endsWith(".bak")) {
                        val orig = File(dir, it.name.removeSuffix(".bak"))
                        if (!orig.exists()) it.renameTo(orig) else it.delete()
                    } else {
                        it.delete()
                    }
                }
            } catch (_: Throwable) {
            }
        }
    }

    private fun swapIn(tmp: File, target: File) {
        val bak = File(target.parentFile, target.name + ".bak")
        bak.delete()
        val hadOld = target.exists()
        if (hadOld && !target.renameTo(bak)) {
            throw IOException("无法备份旧模型文件")
        }
        val moved = tmp.renameTo(target)
        if (!moved) {
            try {
                tmp.copyTo(target, overwrite = true)
                tmp.delete()
            } catch (t: Throwable) {
                target.delete()
                if (hadOld) bak.renameTo(target)
                throw IOException("保存模型失败：${t.message ?: "未知错误"}", t)
            }
        }
        bak.delete()
    }

    private fun hasGgufMagic(file: File): Boolean {
        return try {
            FileInputStream(file).use { input ->
                val magic = ByteArray(4)
                input.read(magic) == 4 && magic[0] == 'G'.code.toByte() && magic[1] == 'G'.code.toByte() &&
                    magic[2] == 'U'.code.toByte() && magic[3] == 'F'.code.toByte()
            }
        } catch (_: Throwable) {
            false
        }
    }

    private fun mb(bytes: Long): String {
        return if (bytes >= 1024L * 1024L) String.format(java.util.Locale.US, "%.1f MB", bytes / 1048576.0)
        else String.format(java.util.Locale.US, "%.0f KB", bytes / 1024.0)
    }

    companion object {
        const val PARAKEET_MODEL_FILE = "parakeet-tdt-0.6b-v3-Q4_K_M.gguf"
        const val PARAKEET_MIN_BYTES = 400_000_000L
        const val SENSEVOICE_MIN_BYTES = 100L * 1024 * 1024
        const val MT_MIN_BYTES = 100L * 1024 * 1024
        const val QNN_ENCODER_MIN_BYTES = 200L * 1024 * 1024
        const val QNN_DECODER_MIN_BYTES = 8L * 1024 * 1024
        const val QNN_JOINER_MIN_BYTES = 2L * 1024 * 1024
        const val QNN_CONTEXT_ENCODER_MIN_BYTES = 200L * 1024 * 1024
        const val QNN_CONTEXT_SMALL_MIN_BYTES = 1L * 1024 * 1024
        const val QNN_CONTEXT_RESERVE_BYTES = 700L * 1024 * 1024
        const val SPEAKER_MODEL_FILE = "3dspeaker_speech_campplus_sv_zh-cn_16k-common.onnx"
        const val SPEAKER_MIN_BYTES = 20L * 1024 * 1024
        const val PACK_MANIFEST = "model-pack.json"
        const val PACK_FORMAT = 1
        const val MAX_MANIFEST_BYTES = 256 * 1024
        const val CONDITION_HTP_V75 = "snapdragon-htp-v75"
    }
}