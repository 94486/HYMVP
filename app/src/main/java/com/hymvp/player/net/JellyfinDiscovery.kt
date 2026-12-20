package com.hymvp.player.net

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Log
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InterfaceAddress
import java.net.NetworkInterface
import java.net.SocketTimeoutException
import java.util.Collections

data class JellyfinDiscovered(
    val id: String,
    val name: String,
    val url: String,
    val address: String,
)

/**
 * Discovers Jellyfin servers on the local network using Jellyfin's UDP
 * discovery protocol on port 7359 ("who is JellyfinServer?").
 */
class JellyfinDiscovery(private val context: Context) {
    interface Callback {
        fun onScanningChanged(scanning: Boolean)
        fun onFound(servers: List<JellyfinDiscovered>)
        fun onFinished(servers: List<JellyfinDiscovered>, message: String)
    }

    private val app = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var stopped = false
    @Volatile private var socket: DatagramSocket? = null
    private var thread: Thread? = null

    fun start(callback: Callback) {
        stop()
        stopped = false
        val cm = app.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        val caps = try { cm?.getNetworkCapabilities(cm.activeNetwork) } catch (_: Throwable) { null }
        if (caps == null || !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
            main.post {
                if (stopped) return@post
                callback.onScanningChanged(false)
                callback.onFound(emptyList())
                callback.onFinished(emptyList(), "当前没有可用网络，无法发现局域网 Jellyfin 服务器")
            }
            return
        }
        main.post { if (!stopped) callback.onScanningChanged(true) }
        thread = Thread({ scanLoop(callback) }, "jellyfin-discovery").apply {
            isDaemon = true
            start()
        }
    }

    fun stop() {
        stopped = true
        try { socket?.close() } catch (_: Throwable) {}
        socket = null
        try { thread?.interrupt() } catch (_: Throwable) {}
        thread = null
    }

    private fun scanLoop(callback: Callback) {
        val servers = LinkedHashMap<String, JellyfinDiscovered>()
        val started = System.currentTimeMillis()
        val deadline = started + SCAN_MS
        var lastSend = 0L
        try {
            val sock = DatagramSocket()
            sock.broadcast = true
            sock.soTimeout = 180
            socket = sock
            val payload = "who is JellyfinServer?".toByteArray(Charsets.US_ASCII)
            val targets = broadcastTargets()
            while (!stopped && System.currentTimeMillis() < deadline) {
                val now = System.currentTimeMillis()
                if (now - lastSend >= SEND_INTERVAL_MS) {
                    lastSend = now
                    for (addr in targets) {
                        try {
                            sock.send(DatagramPacket(payload, payload.size, addr, DISCOVERY_PORT))
                        } catch (_: Throwable) {
                        }
                    }
                }
                try {
                    val buf = ByteArray(2048)
                    val packet = DatagramPacket(buf, buf.size)
                    sock.receive(packet)
                    val text = String(packet.data, 0, packet.length, Charsets.UTF_8)
                    val parsed = parseResponse(text, packet.address?.hostAddress.orEmpty()) ?: continue
                    val key = parsed.id.ifBlank { parsed.address.lowercase() }
                    if (servers.putIfAbsent(key, parsed) == null) {
                        val snapshot = servers.values.toList()
                        main.post {
                            if (!stopped) callback.onFound(snapshot)
                        }
                    }
                } catch (_: SocketTimeoutException) {
                } catch (_: Throwable) {
                    if (stopped) break
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Jellyfin discovery failed: ${t.message}")
        } finally {
            try { socket?.close() } catch (_: Throwable) {}
            socket = null
        }
        val result = servers.values.toList()
        val message = if (result.isNotEmpty()) {
            "已发现 ${result.size} 台 Jellyfin 服务器"
        } else {
            "未发现局域网 Jellyfin 服务器\n可手动输入服务器地址或刷新重试"
        }
        main.post {
            if (stopped) return@post
            callback.onFound(result)
            callback.onScanningChanged(false)
            callback.onFinished(result, message)
        }
    }

    private fun broadcastTargets(): List<InetAddress> {
        val out = ArrayList<InetAddress>()
        val seen = HashSet<String>()
        fun add(a: InetAddress) {
            if (seen.add(a.hostAddress.orEmpty())) out.add(a)
        }
        try {
            add(InetAddress.getByName("255.255.255.255"))
        } catch (_: Throwable) {
        }
        try {
            val ifaces = Collections.list(NetworkInterface.getNetworkInterfaces())
            for (iface in ifaces) {
                if (!iface.isUp || iface.isLoopback) continue
                for (ia: InterfaceAddress in iface.interfaceAddresses) {
                    val addr = ia.address
                    if (addr is Inet4Address) {
                        ia.broadcast?.let { add(it) }
                    }
                }
            }
        } catch (_: Throwable) {
        }
        return out.ifEmpty {
            listOfNotNull(runCatching { InetAddress.getByName("255.255.255.255") }.getOrNull())
        }
    }

    private fun parseResponse(text: String, senderHost: String): JellyfinDiscovered? {
        return try {
            val o = JSONObject(text)
            val rawAddress = o.optString("Address").ifBlank { senderHost }.trim()
            if (rawAddress.isBlank()) return null
            var url = rawAddress
            if (!url.startsWith("http://", true) && !url.startsWith("https://", true)) url = "http://$url"
            val uri = Uri.parse(url)
            val host = uri.host ?: return null
            val hasPort = uri.port > 0
            val normalized = if (hasPort) url.trimEnd('/') else {
                val scheme = uri.scheme ?: "http"
                "$scheme://$host:$DEFAULT_PORT${uri.path.orEmpty().trimEnd('/')}"
            }
            val id = o.optString("Id")
            val name = o.optString("Name").ifBlank { id.ifBlank { host } }
            JellyfinDiscovered(id = id, name = name, url = normalized, address = host)
        } catch (_: Throwable) {
            null
        }
    }

    companion object {
        private const val TAG = "HY-Jellyfin"
        private const val DISCOVERY_PORT = 7359
        private const val DEFAULT_PORT = 8096
        private const val SCAN_MS = 2800L
        private const val SEND_INTERVAL_MS = 650L
    }
}