package com.hymvp.player.net

import android.media.MediaDataSource
import android.net.Uri
import android.util.Log
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import jcifs.CIFSContext
import jcifs.config.PropertyConfiguration
import jcifs.context.BaseContext
import jcifs.smb.NtlmPasswordAuthenticator
import jcifs.smb.SmbFile
import jcifs.smb.SmbRandomAccessFile
import java.io.IOException
import java.util.Properties

data class SmbConnection(
    val host: String,
    val user: String,
    val password: String,
    val domain: String,
    val allowSmb1: Boolean = false,
)

data class SmbEntry(
    val name: String,
    val path: String,
    val isDir: Boolean,
    val size: Long,
)

/**
 * Thin wrapper around jcifs-ng (SMB2/3 + optional legacy SMB1) for the LAN browser
 * and Media3 DataSource. Security defaults: SMB2/3 only, secure negotiation,
 * signing preferred, encryption enabled, no plaintext passwords and no silent
 * guest fallback. Only the latest connection is kept; credentials are stored
 * encrypted per server by SmbServerStore when the user chooses to remember them.
 */
object SmbManager {
    private val SYSTEM_DIR_NAMES = setOf(
        "#recycle", "#recycle.bin", "\$recycle.bin", "@eadir", "#snapshot",
        "@recently-snapshot", "system volume information",
    )
    @Volatile private var conn: SmbConnection? = null
    @Volatile private var ctx: CIFSContext? = null

    @Throws(IllegalArgumentException::class)
    fun normalizeHost(raw: String): String {
        var s = raw.trim()
        if (s.startsWith("smb://", ignoreCase = true)) s = s.substring(6)
        s = s.trimEnd('/')
        if (s.isEmpty()) throw IllegalArgumentException("请输入服务器地址")
        if (s.contains('@')) throw IllegalArgumentException("服务器地址中不要包含用户名或密码")
        if (s.any { it.isWhitespace() } || s.contains('/') || s.contains('?') || s.contains('#')) {
            throw IllegalArgumentException("服务器地址格式不正确")
        }
        val colon = s.indexOf(':')
        var hostPart = s
        var portPart: String? = null
        if (colon >= 0) {
            if (s.indexOf(':', colon + 1) >= 0) throw IllegalArgumentException("服务器地址格式不正确")
            hostPart = s.substring(0, colon)
            portPart = s.substring(colon + 1)
            val port = portPart.toIntOrNull()
            if (port == null || port !in 1..65535) throw IllegalArgumentException("端口号应为 1–65535")
        }
        if (hostPart.isEmpty() || hostPart.length > 253) throw IllegalArgumentException("服务器地址格式不正确")
        if (!hostPart.matches(Regex("^[A-Za-z0-9_]([A-Za-z0-9._-]*[A-Za-z0-9_])?$"))) {
            throw IllegalArgumentException("服务器地址只能包含字母、数字、点、连字符，例如 192.168.1.10 或 nas.local")
        }
        val host = hostPart.lowercase()
        return if (portPart != null) "$host:$portPart" else host
    }

    @Throws(IllegalArgumentException::class)
    fun normalizeSharePath(raw: String): String {
        val cleaned = raw.replace('\\', '/').trim().trim('/')
        if (cleaned.isEmpty()) return ""
        val segs = cleaned.split('/').filter { it.isNotEmpty() }
        for (seg in segs) {
            if (seg == "." || seg == "..") throw IllegalArgumentException("共享路径不能包含 . 或 ..")
            if (seg.any { it.code < 0x20 }) throw IllegalArgumentException("共享路径包含非法字符")
        }
        return segs.joinToString("/")
    }

    /** Parses a host field that may contain smb://host/share plus a separate share field. */
    @Throws(IllegalArgumentException::class)
    fun splitInput(rawHost: String, rawShare: String): Pair<String, String> {
        var s = rawHost.trim()
        if (s.startsWith("smb://", ignoreCase = true)) s = s.substring(6)
        s = s.trimEnd('/')
        if (s.isEmpty()) throw IllegalArgumentException("请输入服务器地址")
        if (s.contains('@')) throw IllegalArgumentException("服务器地址中不要包含用户名或密码")
        if (s.contains('?') || s.contains('#')) throw IllegalArgumentException("服务器地址格式不正确")
        var inlineShare = ""
        val slash = s.indexOf('/')
        if (slash >= 0) {
            inlineShare = s.substring(slash + 1)
            s = s.substring(0, slash)
        }
        val host = normalizeHost(s)
        val shareRaw = listOf(inlineShare, rawShare).map { it.trim() }.filter { it.isNotEmpty() }.joinToString("/")
        return host to normalizeSharePath(shareRaw)
    }

    fun dirPathForShare(share: String): String {
        val s = normalizeSharePath(share)
        return if (s.isEmpty()) "/" else "/$s/"
    }

    private fun splitPath(path: String): List<String> {
        val segs = path.replace('\\', '/').split('/').filter { it.isNotEmpty() }
        for (seg in segs) {
            if (seg == "." || seg == "..") throw IOException("路径不合法")
        }
        return segs
    }

    fun setConnection(c: SmbConnection) {
        val host = normalizeHost(c.host)
        val normalized = c.copy(host = host)
        val props = Properties().apply {
            setProperty("jcifs.smb.client.enableSMB2", "true")
            setProperty("jcifs.smb.client.enableSMB3", "true")
            setProperty("jcifs.smb.client.maxVersion", "SMB311")
            if (normalized.allowSmb1) {
                setProperty("jcifs.smb.client.minVersion", "SMB1")
                setProperty("jcifs.smb.client.disableSMB1", "false")
            } else {
                setProperty("jcifs.smb.client.minVersion", "SMB202")
                setProperty("jcifs.smb.client.disableSMB1", "true")
            }
            setProperty("jcifs.smb.client.requireSecureNegotiate", "true")
            setProperty("jcifs.smb.client.signingPreferred", "true")
            setProperty("jcifs.smb.client.encryptionEnabled", "true")
            setProperty("jcifs.smb.client.disablePlainTextPasswords", "true")
            setProperty("jcifs.smb.client.allowGuestFallback", "false")
            setProperty("jcifs.smb.client.port139.enabled", "false")
            setProperty("jcifs.smb.client.responseTimeout", "15000")
            setProperty("jcifs.smb.client.soTimeout", "20000")
            setProperty("jcifs.smb.client.connTimeout", "15000")
            setProperty("jcifs.netbios.cachePolicy", "600")
        }
        val base = BaseContext(PropertyConfiguration(props))
        ctx = if (normalized.user.isBlank() && normalized.password.isEmpty()) {
            base.withGuestCrendentials()
        } else {
            base.withCredentials(
                NtlmPasswordAuthenticator(normalized.domain.trim(), normalized.user.trim(), normalized.password)
            )
        }
        conn = normalized
    }

    fun current(): SmbConnection? = conn
    fun context(): CIFSContext? = ctx

    /** Drops the in-memory connection so callers never mistake a failed attempt for a live session. */
    fun clearConnection() {
        conn = null
        ctx = null
    }

    /** Captures the current session so a failed reconnect can restore the previous working server. */
    fun snapshot(): Pair<SmbConnection?, CIFSContext?> = conn to ctx

    fun restore(snapshot: Pair<SmbConnection?, CIFSContext?>) {
        conn = snapshot.first
        ctx = snapshot.second
    }

    /** Lists shares at "/" or folders/media inside a directory path ending with "/". */
    @Throws(Exception::class)
    fun list(host: String, path: String): List<SmbEntry> {
        val c = ctx ?: throw IOException("尚未连接 SMB 服务器")
        val normalizedHost = normalizeHost(host)
        val segs = splitPath(path)
        var dir = SmbFile("smb://$normalizedHost/", c)
        for (seg in segs) {
            dir = SmbFile(dir, "$seg/")
        }
        val children = dir.listFiles() ?: return emptyList()
        val base = if (path.endsWith("/")) path else "$path/"
        val out = ArrayList<SmbEntry>()
        for (f in children) {
            val rawName = f.name.trimEnd('/')
            if (rawName.isBlank() || rawName == "." || rawName == "..") continue
            // Hide dotfiles and NAS system folders to keep the browser focused on media.
            if (rawName.startsWith(".")) continue
            val isDir = f.isDirectory
            if (isDir && rawName.lowercase() in SYSTEM_DIR_NAMES) continue
            // At the share root, hide administrative shares like IPC$, C$, ADMIN$.
            if (path == "/" && isDir && rawName.endsWith("$")) continue
            if (!isDir && !isMediaFile(rawName)) continue
            val childPath = base + rawName + if (isDir) "/" else ""
            out.add(
                SmbEntry(
                    rawName,
                    childPath,
                    isDir,
                    if (isDir) 0L else runCatching { f.length() }.getOrDefault(0L),
                )
            )
        }
        return out.sortedWith(compareBy<SmbEntry> { !it.isDir }.thenBy { it.name.lowercase() })
    }

    /** Resolves an smb://host/path URI into a jcifs SmbFile, navigating by segment. */
    @Throws(Exception::class)
    fun openFile(uri: Uri): SmbFile {
        val c = ctx ?: throw IOException("尚未连接 SMB 服务器")
        if (!uri.scheme.equals("smb", ignoreCase = true)) throw IOException("不支持的地址")
        if (uri.userInfo != null) throw IOException("SMB 地址不能包含明文凭据")
        val authority = normalizeHost(uri.authority ?: throw IOException("SMB 地址缺少服务器"))
        val segs = uri.pathSegments
        if (segs.isEmpty()) throw IOException("SMB 地址缺少文件路径")
        for (seg in segs) {
            if (seg.isEmpty() || seg == "." || seg == "..") throw IOException("SMB 路径不合法")
        }
        var cur = SmbFile("smb://$authority/", c)
        for ((i, seg) in segs.withIndex()) {
            val child = if (i == segs.lastIndex) seg else "$seg/"
            cur = SmbFile(cur, child)
        }
        return cur
    }

    fun isMediaFile(name: String): Boolean {
        val ext = name.substringAfterLast('.', "").lowercase()
        return ext in MEDIA_EXTS
    }

    fun isAuthError(t: Throwable): Boolean {
        val text = combinedErrorText(t)
        return text.contains("logon failure") || text.contains("logon_failure") ||
            text.contains("access_denied") || text.contains("access denied") ||
            text.contains("permission denied") || text.contains("insufficient access") ||
            text.contains("authentication") || text.contains("credentials") ||
            text.contains("unknown user") || text.contains("wrong password")
    }

    fun isProtocolError(t: Throwable): Boolean {
        val text = combinedErrorText(t)
        return text.contains("dialect") || text.contains("negotiat") ||
            text.contains("protocol") || text.contains("smb1") ||
            text.contains("not supported")
    }

    private fun combinedErrorText(t: Throwable): String {
        val parts = ArrayList<String>()
        var cur: Throwable? = t
        var depth = 0
        while (cur != null && depth < 4) {
            cur.message?.let { parts.add(it) }
            cur = cur.cause
            depth++
        }
        if (parts.isEmpty()) parts.add(t.javaClass.simpleName)
        return parts.joinToString(" ").lowercase()
    }

    fun userFriendlyError(t: Throwable): String {
        val lower = combinedErrorText(t)
        val raw = t.message?.takeIf { it.isNotBlank() } ?: t.javaClass.simpleName
        return when {
            lower.contains("logon failure") || lower.contains("logon_failure") ||
                lower.contains("authentication") || lower.contains("credentials") ||
                lower.contains("unknown user") || lower.contains("wrong password") ->
                "登录失败：请检查用户名、域名或密码"
            lower.contains("access_denied") || lower.contains("access denied") ||
                lower.contains("permission denied") || lower.contains("insufficient access") ->
                "没有访问权限：该账号无权访问此共享目录"
            lower.contains("connection refused") ->
                "服务器拒绝连接：请确认地址正确且已开启 SMB 共享（445 端口）"
            lower.contains("timed out") || lower.contains("timeout") || lower.contains("no route to host") ->
                "连接超时：请检查服务器地址、IP 和局域网连接"
            lower.contains("unknown host") || lower.contains("name or service not known") ||
                lower.contains("unresolved") ->
                "找不到服务器：请检查地址拼写，或改用 IP 地址"
            lower.contains("dialect") || lower.contains("negotiat") || lower.contains("protocol") ||
                lower.contains("smb1") || lower.contains("not supported") ->
                "SMB 协议不兼容：可在高级选项中开启“允许旧版 SMB1”后重试"
            lower.contains("not connected") -> "尚未连接到 SMB 服务器"
            lower.contains("not found") || lower.contains("does not exist") || lower.contains("no such file") ->
                "路径不存在或已被移动"
            lower.contains("connection reset") || lower.contains("broken pipe") || lower.contains("eof") ||
                lower.contains("closed") ->
                "网络连接中断：请重试"
            else -> raw.take(160).ifBlank { "SMB 操作失败" }
        }
    }

    private val MEDIA_EXTS = setOf(
        "mp4", "mkv", "mov", "webm", "avi", "m4v", "ts", "m2ts", "mts", "flv", "3gp", "wmv",
        "mp3", "m4a", "aac", "flac", "wav", "ogg", "opus", "m3u8", "mpd",
    )
}

/** Media3 DataSource backed by SmbRandomAccessFile so ExoPlayer can seek on LAN shares. */
@UnstableApi
class SmbDataSource : DataSource {
    private var uri: Uri? = null
    private var raf: SmbRandomAccessFile? = null
    private var remaining: Long = 0L

    override fun addTransferListener(transferListener: TransferListener) {
        // Single-threaded sequential reads; no listener needed.
    }

    @Throws(IOException::class)
    override fun open(dataSpec: DataSpec): Long {
        close()
        val u = dataSpec.uri
        try {
            val file = SmbManager.openFile(u)
            val len = file.length()
            val start = dataSpec.position.coerceAtLeast(0L)
            if (start > len) throw IOException("SMB 文件偏移超出范围")
            val r = SmbRandomAccessFile(file, "r")
            try {
                r.seek(start)
            } catch (t: Throwable) {
                try { r.close() } catch (_: Throwable) {}
                throw t
            }
            raf = r
            uri = u
            remaining = if (dataSpec.length != C.LENGTH_UNSET.toLong()) dataSpec.length else len - start
            return remaining
        } catch (t: Throwable) {
            if (t is IOException) throw t
            throw IOException("无法打开 SMB 文件：${SmbManager.userFriendlyError(t)}", t)
        }
    }

    @Throws(IOException::class)
    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (remaining == 0L) return C.RESULT_END_OF_INPUT
        val toRead = minOf(length.toLong(), remaining).toInt()
        val r = raf ?: return C.RESULT_END_OF_INPUT
        val n = try {
            r.read(buffer, offset, toRead)
        } catch (t: Throwable) {
            throw IOException("读取 SMB 文件失败：${SmbManager.userFriendlyError(t)}", t)
        }
        if (n == -1) return C.RESULT_END_OF_INPUT
        remaining -= n
        return n
    }

    override fun getUri(): Uri? = uri

    @Throws(IOException::class)
    override fun close() {
        val r = raf
        raf = null
        uri = null
        remaining = 0L
        if (r != null) {
            try {
                r.close()
            } catch (_: Throwable) {
            }
        }
    }

    @UnstableApi
    class Factory : DataSource.Factory {
        override fun createDataSource(): DataSource = SmbDataSource()
    }
}

/**
 * Random-access MediaDataSource for the offline caption preprocessor.
 * ExoPlayer keeps using [SmbDataSource] for playback; this one lets
 * MediaExtractor/MediaCodec decode an SMB file faster than realtime, so SMB
 * shares the same pre-generated timeline path as local files.
 */
class SmbMediaDataSource(uri: Uri) : MediaDataSource() {
    private val opened: Pair<SmbRandomAccessFile, Long> = try {
        val file = SmbManager.openFile(uri)
        val len = file.length()
        val raf = SmbRandomAccessFile(file, "r")
        raf to len
    } catch (t: Throwable) {
        if (t is IOException) throw t
        throw IOException("无法打开 SMB 文件：${SmbManager.userFriendlyError(t)}", t)
    }
    private val raf: SmbRandomAccessFile get() = opened.first
    private val totalSize: Long get() = opened.second
    private val cache = AdaptiveRangeCache()
    private var closed = false

    override fun getSize(): Long = totalSize

    @Throws(IOException::class)
    override fun readAt(position: Long, buffer: ByteArray?, offset: Int, size: Int): Int {
        if (buffer == null) throw IOException("SMB 读取缓冲区为空")
        if (size == 0) return 0
        if (position < 0 || position >= totalSize) return -1
        if (offset < 0 || offset + size > buffer.size) throw IOException("SMB 读取参数越界")
        synchronized(this) {
            if (closed) throw IOException("SMB 数据源已关闭")
            return cache.readAt(position, buffer, offset, size, totalSize) { pos, len ->
                fetchRange(pos, len)
            }
        }
    }

    private fun fetchRange(position: Long, requestedSize: Int): ByteArray {
        val end = minOf(position + requestedSize.coerceAtLeast(1) - 1, totalSize - 1)
        val expected = (end - position + 1).toInt()
        try {
            raf.seek(position)
            val buf = ByteArray(expected)
            var total = 0
            while (total < expected) {
                val n = raf.read(buf, total, expected - total)
                if (n <= 0) break
                total += n
            }
            if (total <= 0) throw IOException("SMB 文件没有返回数据")
            return if (total == buf.size) buf else buf.copyOf(total)
        } catch (t: Throwable) {
            if (t is IOException) throw t
            throw IOException("读取 SMB 文件失败：${SmbManager.userFriendlyError(t)}", t)
        }
    }

    override fun close() {
        synchronized(this) {
            if (closed) return
            closed = true
            if (cache.readCalls > 0) {
                Log.i(
                    "HY-Net",
                    "SMB source done: size=$totalSize reads=${cache.readCalls} " +
                        "fetches=${cache.fetchCount} bytes=${cache.fetchedBytes} " +
                        "fetchMs=${cache.fetchNanos / 1_000_000L}",
                )
            }
            try { raf.close() } catch (_: Throwable) {}
        }
    }
}