package com.hymvp.player.net

import android.media.MediaDataSource
import android.net.Uri
import android.util.Log
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import kotlin.math.min

/**
 * Seekable MediaDataSource for HTTP(S) files that require authentication
 * headers (Jellyfin Direct Play streams). MediaExtractor only takes a Uri
 * without headers, so the caption preprocessor routes those streams through
 * this random-access Range reader instead.
 */
class HttpMediaDataSource(
    uri: Uri,
    private val headers: Map<String, String>,
) : MediaDataSource() {
    private val url: String = uri.toString()
    private val totalSize: Long = resolveSize()
    private val cache = AdaptiveRangeCache()
    private var closed = false

    override fun getSize(): Long = totalSize

    @Throws(IOException::class)
    override fun readAt(position: Long, buffer: ByteArray?, offset: Int, size: Int): Int {
        if (buffer == null) throw IOException("HTTP 读取缓冲区为空")
        if (size == 0) return 0
        if (position < 0 || position >= totalSize) return -1
        if (offset < 0 || offset + size > buffer.size) throw IOException("HTTP 读取参数越界")
        synchronized(this) {
            if (closed) throw IOException("HTTP 数据源已关闭")
            return cache.readAt(position, buffer, offset, size, totalSize) { pos, len ->
                fetchRange(pos, len)
            }
        }
    }

    override fun close() {
        synchronized(this) {
            if (closed) return
            closed = true
            if (cache.readCalls > 0) {
                // Log access statistics only; never log the authenticated URL.
                Log.i(
                    "HY-Net",
                    "HTTP source done: size=$totalSize reads=${cache.readCalls} " +
                        "fetches=${cache.fetchCount} bytes=${cache.fetchedBytes} " +
                        "fetchMs=${cache.fetchNanos / 1_000_000L}",
                )
            }
        }
    }

    private fun openConnection(rangeStart: Long, rangeEnd: Long): HttpURLConnection {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.requestMethod = "GET"
        conn.connectTimeout = 10_000
        conn.readTimeout = 20_000
        conn.instanceFollowRedirects = false
        conn.useCaches = false
        for ((k, v) in headers) conn.setRequestProperty(k, v)
        conn.setRequestProperty("Range", "bytes=$rangeStart-$rangeEnd")
        // Video streams are already compressed; identity avoids wrong Content-Length math.
        conn.setRequestProperty("Accept-Encoding", "identity")
        return conn
    }

    private fun resolveSize(): Long {
        val conn = try {
            openConnection(0, 0)
        } catch (t: Throwable) {
            throw IOException("无法连接媒体流：${t.message}", t)
        }
        try {
            val code = conn.responseCode
            if (code == 401 || code == 403) throw IOException("Jellyfin 登录已失效（HTTP $code）")
            val contentRange = conn.getHeaderField("Content-Range")
            val total = parseTotalFromContentRange(contentRange)
            if (total > 0) return total
            val len = conn.getHeaderFieldLong("Content-Length", -1L)
            if (code in 200..299 && len > 0) return len
            throw IOException("服务器不支持分段读取，无法预生成字幕（HTTP $code）")
        } catch (t: Throwable) {
            if (t is IOException) throw t
            throw IOException("无法读取媒体信息：${t.message}", t)
        } finally {
            try { conn.disconnect() } catch (_: Throwable) {}
        }
    }

    private fun parseTotalFromContentRange(value: String?): Long {
        if (value.isNullOrBlank()) return -1L
        val slash = value.lastIndexOf('/')
        if (slash < 0) return -1L
        return value.substring(slash + 1).trim().toLongOrNull() ?: -1L
    }

    private fun fetchRange(position: Long, requestedSize: Int): ByteArray {
        return try {
            fetchRangeOnce(position, requestedSize)
        } catch (e: IOException) {
            val msg = e.message.orEmpty()
            val transient = !closed && e !is java.net.SocketTimeoutException &&
                !msg.contains("登录已失效") && !msg.contains("HTTP 4") && !msg.contains("HTTP 3") &&
                !msg.contains("分段读取") && !msg.contains("读取媒体流失败") &&
                !msg.contains("timed out", ignoreCase = true) && !msg.contains("timeout", ignoreCase = true)
            if (!transient) throw e
            // One short retry absorbs a dropped keep-alive connection or Wi-Fi hiccup
            // without turning the whole pre-generated timeline into a live fallback.
            try {
                Thread.sleep(150L)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                throw e
            }
            fetchRangeOnce(position, requestedSize)
        }
    }

    private fun fetchRangeOnce(position: Long, requestedSize: Int): ByteArray {
        val end = min(position + requestedSize.coerceAtLeast(1) - 1, totalSize - 1)
        val expected = (end - position + 1).toInt()
        val conn = try {
            openConnection(position, end)
        } catch (t: Throwable) {
            throw IOException("读取媒体流失败：${t.message}", t)
        }
        var input: InputStream? = null
        var ok = false
        try {
            val code = conn.responseCode
            if (code == 401 || code == 403) throw IOException("Jellyfin 登录已失效（HTTP $code）")
            if (code != 200 && code != 206) throw IOException("媒体流请求失败（HTTP $code）")
            input = conn.inputStream
            if (code == 200 && position > 0) {
                var toSkip = position
                while (toSkip > 0) {
                    val skipped = input.skip(toSkip)
                    if (skipped <= 0) {
                        if (input.read() < 0) break
                        toSkip--
                    } else {
                        toSkip -= skipped
                    }
                }
            }
            val buf = ByteArray(expected)
            var total = 0
            while (total < expected) {
                val n = input.read(buf, total, expected - total)
                if (n < 0) break
                total += n
            }
            if (total <= 0) throw IOException("媒体流没有返回数据")
            ok = true
            return if (total == buf.size) buf else buf.copyOf(total)
        } finally {
            try { input?.close() } catch (_: Throwable) {}
            // On a fully consumed 206 response, closing the stream returns the
            // connection to HttpURLConnection's keep-alive pool; only hard-close
            // on failure.
            if (!ok) {
                try { conn.disconnect() } catch (_: Throwable) {}
            }
        }
    }
}