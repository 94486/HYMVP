package com.hymvp.player.net

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import android.widget.ImageView
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Small asynchronous poster loader for the Jellyfin poster wall.
 *
 * Artwork is fetched with the same Authorization / X-Emby-Token headers used for
 * API calls (never put in the URL), decoded to a bounded size, and cached in an
 * in-memory LRU plus a bounded on-disk LRU under cacheDir/jellyfin_posters.
 * View tags guard against recycled ImageViews receiving stale bitmaps.
 */
class JellyfinPosterLoader(context: Context) {

    private val appContext = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val executor = Executors.newFixedThreadPool(4)
    private val closed = AtomicBoolean(false)
    private val diskLock = Any()
    private val diskDir = File(appContext.cacheDir, "jellyfin_posters")
    private val diskMaxBytes = 96L * 1024L * 1024L

    private val memory: LruCache<String, Bitmap>
    private val memoryBytes: Int

    init {
        diskDir.mkdirs()
        val maxBytes = Runtime.getRuntime().maxMemory()
        memoryBytes = (maxBytes / 14L).toInt().coerceIn(8 * 1024 * 1024, 40 * 1024 * 1024)
        val cacheKb = memoryBytes / 1024
        memory = object : LruCache<String, Bitmap>(cacheKb) {
            override fun sizeOf(key: String, value: Bitmap): Int = (value.byteCount / 1024).coerceAtLeast(1)
        }
    }

    /** Loads [url] into [view]. Must be called on the main thread. */
    fun load(view: ImageView, url: String, token: String, requestWidth: Int) {
        val key = cacheKey(url)
        view.tag = key
        val cached = memory.get(key)
        if (cached != null && !cached.isRecycled) {
            view.setImageBitmap(cached)
            return
        }
        view.setImageDrawable(null)
        if (closed.get()) return
        val targetWidth = requestWidth.coerceIn(160, 720)
        executor.execute {
            if (closed.get()) return@execute
            val bitmap = loadFromDisk(key, targetWidth) ?: fetch(url, token, targetWidth)?.also {
                saveToDisk(key, it)
            }
            if (bitmap == null || closed.get()) return@execute
            memory.put(key, bitmap)
            main.post {
                if (closed.get()) return@post
                if (view.tag == key) view.setImageBitmap(bitmap)
            }
        }
    }

    fun clearMemory() {
        memory.evictAll()
    }

    fun close() {
        if (!closed.compareAndSet(false, true)) return
        main.removeCallbacksAndMessages(null)
        executor.shutdownNow()
        memory.evictAll()
    }

    private fun fetch(url: String, token: String, targetWidth: Int): Bitmap? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 6000
                readTimeout = 12000
                useCaches = false
                instanceFollowRedirects = true
                for ((k, v) in JellyfinClient.authHeaders(appContext, token)) {
                    setRequestProperty(k, v)
                }
                setRequestProperty("Accept", "image/*")
            }
            if (conn.responseCode !in 200..299) return null
            val bytes = conn.inputStream.use { readLimited(it, 12 * 1024 * 1024) }
            decodeScaled(bytes, targetWidth)
        } catch (_: Throwable) {
            null
        } finally {
            try { conn?.disconnect() } catch (_: Throwable) {}
        }
    }

    private fun readLimited(input: java.io.InputStream, maxBytes: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(16 * 1024)
        var total = 0
        while (true) {
            val n = input.read(buf)
            if (n <= 0) break
            total += n
            if (total > maxBytes) throw java.io.IOException("image too large")
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    private fun decodeScaled(bytes: ByteArray, targetWidth: Int): Bitmap? {
        if (bytes.isEmpty()) return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        val srcW = bounds.outWidth
        val srcH = bounds.outHeight
        if (srcW <= 0 || srcH <= 0) return null
        var sample = 1
        while (srcW / (sample * 2) >= targetWidth && srcH / (sample * 2) >= targetWidth) {
            sample *= 2
        }
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.RGB_565
        }
        val bmp = try {
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
        } catch (_: Throwable) {
            null
        } ?: return null
        // Keep the memory cache bounded even if the requested artwork is very large.
        val maxSide = 720
        if (bmp.width > maxSide || bmp.height > maxSide) {
            val scale = maxSide.toFloat() / maxOf(bmp.width, bmp.height).toFloat()
            val sw = (bmp.width * scale).toInt().coerceAtLeast(1)
            val sh = (bmp.height * scale).toInt().coerceAtLeast(1)
            val scaled = try {
                Bitmap.createScaledBitmap(bmp, sw, sh, true)
            } catch (_: Throwable) {
                null
            }
            if (scaled != null && scaled !== bmp) bmp.recycle()
            return scaled ?: bmp
        }
        return bmp
    }

    private fun loadFromDisk(key: String, targetWidth: Int): Bitmap? {
        val file = File(diskDir, key)
        if (!file.isFile) return null
        return try {
            val bytes = file.readBytes()
            val bmp = decodeScaled(bytes, targetWidth)
            if (bmp == null) {
                file.delete()
                null
            } else {
                file.setLastModified(System.currentTimeMillis())
                bmp
            }
        } catch (_: Throwable) {
            try { file.delete() } catch (_: Throwable) {}
            null
        }
    }

    private fun saveToDisk(key: String, bitmap: Bitmap) {
        synchronized(diskLock) {
            if (closed.get()) return
            try {
                diskDir.mkdirs()
                val tmp = File(diskDir, "$key.tmp")
                val dst = File(diskDir, key)
                FileOutputStream(tmp).use { out ->
                    bitmap.compress(Bitmap.CompressFormat.JPEG, 84, out)
                }
                if (dst.exists()) dst.delete()
                if (!tmp.renameTo(dst)) {
                    tmp.copyTo(dst, overwrite = true)
                    tmp.delete()
                }
                trimDiskLocked()
            } catch (_: Throwable) {
                // Poster cache is best-effort; UI keeps the fallback artwork.
            }
        }
    }

    private fun trimDiskLocked() {
        val files = diskDir.listFiles { f -> f.isFile && !f.name.endsWith(".tmp") } ?: return
        var total = 0L
        for (f in files) total += f.length()
        if (total <= diskMaxBytes) return
        val sorted = files.sortedBy { it.lastModified() }
        val target = (diskMaxBytes * 0.8).toLong()
        for (f in sorted) {
            if (total <= target) break
            val len = f.length()
            if (f.delete()) total -= len
        }
    }

    private fun cacheKey(url: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(url.toByteArray(Charsets.UTF_8))
        val sb = StringBuilder(digest.size * 2)
        for (b in digest) sb.append(String.format("%02x", b))
        return sb.toString()
    }
}