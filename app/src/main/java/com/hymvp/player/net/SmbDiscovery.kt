package com.hymvp.player.net

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.os.Handler
import android.os.Looper
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.util.Collections
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

data class SmbDiscovered(
    val host: String,
    val name: String? = null,
    val source: String = "scan", // "mdns" or "scan"
)

/**
 * Lightweight LAN SMB discovery for the browser screen:
 *  - mDNS/DNS-SD via Android NsdManager for `_smb._tcp` (friendly names, non-default ports)
 *  - a short, bounded TCP :445 probe of the local /24 as a fallback for NAS devices
 *    that do not advertise mDNS.
 * All callbacks are delivered on the main thread. Discovery never scans unless the
 * device is on Wi-Fi or Ethernet, and stops after a few seconds or when [stop] is called.
 */
class SmbDiscovery(private val context: Context) {
    interface Callback {
        fun onScanningChanged(scanning: Boolean)
        fun onFound(servers: List<SmbDiscovered>)
        fun onFinished(servers: List<SmbDiscovered>, message: String)
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val servers = LinkedHashMap<String, SmbDiscovered>()
    private val resolveQueue = ConcurrentLinkedQueue<NsdServiceInfo>()
    private val seenServiceNames = HashSet<String>()
    private val openSockets = ConcurrentLinkedQueue<Socket>()

    private var callback: Callback? = null
    private var nsd: NsdManager? = null
    private var discovering = false
    @Volatile private var active = false
    private var finished = false
    private var mdnsDone = false
    private var scanDone = false
    private var resolveBusy = false
    private var hadLanAddress = false
    private var scanPool: java.util.concurrent.ExecutorService? = null
    private var scanOuter: java.util.concurrent.ExecutorService? = null

    private val mdnsTimeout = Runnable {
        if (!active || mdnsDone) return@Runnable
        stopMdns()
        checkFinish()
    }

    private val discoveryListener = object : NsdManager.DiscoveryListener {
        override fun onDiscoveryStarted(regType: String) {}
        override fun onServiceFound(serviceInfo: NsdServiceInfo) {
            mainHandler.post {
                if (!active || mdnsDone) return@post
                val name = serviceInfo.serviceName ?: return@post
                if (!seenServiceNames.add(name)) return@post
                resolveQueue.add(serviceInfo)
                resolveNext()
            }
        }
        override fun onServiceLost(serviceInfo: NsdServiceInfo) {}
        override fun onDiscoveryStopped(serviceType: String) {}
        override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
            mainHandler.post {
                if (!active || mdnsDone) return@post
                mdnsDone = true
                mainHandler.removeCallbacks(mdnsTimeout)
                checkFinish()
            }
        }
        override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}
    }

    fun start(cb: Callback) {
        stop()
        callback = cb
        active = true
        finished = false
        mdnsDone = false
        scanDone = false
        resolveBusy = false
        hadLanAddress = false
        servers.clear()
        resolveQueue.clear()
        seenServiceNames.clear()
        openSockets.clear()

        if (!isOnLan()) {
            active = false
            finished = true
            cb.onScanningChanged(false)
            cb.onFinished(emptyList(), "当前不在 Wi-Fi 或局域网环境，无法自动发现；可手动添加服务器")
            return
        }

        cb.onScanningChanged(true)
        val localIp = findLocalIpv4()
        if (localIp != null) {
            hadLanAddress = true
            startPortScan(localIp)
        } else {
            scanDone = true
        }
        startMdns()
        mainHandler.postDelayed(mdnsTimeout, MDNS_TIMEOUT_MS)
        if (scanDone && mdnsDone) checkFinish()
    }

    fun stop() {
        mainHandler.removeCallbacksAndMessages(null)
        active = false
        finished = true
        callback = null
        resolveQueue.clear()
        seenServiceNames.clear()
        if (discovering || !mdnsDone) {
            mdnsDone = true
            discovering = false
            try {
                nsd?.stopServiceDiscovery(discoveryListener)
            } catch (_: Throwable) {
            }
        }
        try {
            scanPool?.shutdownNow()
        } catch (_: Throwable) {
        }
        try {
            scanOuter?.shutdownNow()
        } catch (_: Throwable) {
        }
        scanPool = null
        scanOuter = null
        closeSockets()
    }

    private fun startMdns() {
        val manager = context.getSystemService(Context.NSD_SERVICE) as? NsdManager
        if (manager == null) {
            mdnsDone = true
            return
        }
        nsd = manager
        try {
            manager.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, discoveryListener)
            discovering = true
        } catch (_: Throwable) {
            mdnsDone = true
        }
    }

    private fun stopMdns() {
        if (mdnsDone) return
        mdnsDone = true
        discovering = false
        resolveQueue.clear()
        try {
            nsd?.stopServiceDiscovery(discoveryListener)
        } catch (_: Throwable) {
        }
    }

    private fun resolveNext() {
        if (resolveBusy || !active || mdnsDone) return
        val info = resolveQueue.poll() ?: return
        val manager = nsd ?: return
        resolveBusy = true
        try {
            @Suppress("DEPRECATION")
            manager.resolveService(info, object : NsdManager.ResolveListener {
                override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                    mainHandler.post {
                        resolveBusy = false
                        if (active && !mdnsDone) resolveNext()
                    }
                }

                override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                    mainHandler.post {
                        resolveBusy = false
                        if (active && !mdnsDone) handleResolved(serviceInfo)
                        if (active && !mdnsDone) resolveNext()
                    }
                }
            })
        } catch (_: Throwable) {
            resolveBusy = false
        }
    }

    private fun handleResolved(info: NsdServiceInfo) {
        val addrs: List<InetAddress> = if (Build.VERSION.SDK_INT >= 34) {
            info.hostAddresses ?: emptyList()
        } else {
            listOfNotNull(info.host)
        }
        val ipv4 = addrs.firstOrNull { it is Inet4Address } ?: return
        val ip = ipv4.hostAddress ?: return
        val port = info.port
        val rawHost = if (port in 1..65535 && port != 445) "$ip:$port" else ip
        val host = runCatching { SmbManager.normalizeHost(rawHost) }.getOrNull() ?: return
        val serviceName = info.serviceName?.trimEnd('.')?.removeSuffix("._smb._tcp.").orEmpty()
        // Avoid InetAddress.getHostName() here: reverse DNS can block and throws on the main thread.
        val friendly = serviceName.ifBlank { null }
        addDiscovered(SmbDiscovered(host = host, name = friendly, source = "mdns"))
    }

    private fun startPortScan(localIp: String) {
        val parts = localIp.split('.')
        if (parts.size != 4) {
            scanDone = true
            return
        }
        val prefix = "${parts[0]}.${parts[1]}.${parts[2]}"
        val pool = Executors.newFixedThreadPool(48)
        val outer = Executors.newSingleThreadExecutor()
        scanPool = pool
        scanOuter = outer
        val remaining = AtomicInteger(254)
        outer.execute {
            for (i in 1..254) {
                val ip = "$prefix.$i"
                if (ip == localIp) {
                    if (remaining.decrementAndGet() == 0) finishScan()
                    continue
                }
                try {
                    pool.execute {
                        try {
                            if (active && probeSmbPort(ip)) {
                                mainHandler.post {
                                    if (active) addDiscovered(SmbDiscovered(host = ip, name = null, source = "scan"))
                                }
                            }
                        } finally {
                            if (remaining.decrementAndGet() == 0) finishScan()
                        }
                    }
                } catch (_: Throwable) {
                    if (remaining.decrementAndGet() == 0) finishScan()
                }
            }
        }
    }

    private fun finishScan() {
        val outer = scanOuter
        val pool = scanPool
        outer?.shutdown()
        pool?.shutdownNow()
        mainHandler.post {
            if (!active) return@post
            scanDone = true
            checkFinish()
        }
    }

    private fun probeSmbPort(ip: String): Boolean {
        val socket = Socket()
        openSockets.add(socket)
        return try {
            socket.tcpNoDelay = true
            socket.connect(InetSocketAddress(ip, 445), 320)
            true
        } catch (_: Throwable) {
            false
        } finally {
            openSockets.remove(socket)
            try {
                socket.close()
            } catch (_: Throwable) {
            }
        }
    }

    private fun closeSockets() {
        while (true) {
            val s = openSockets.poll() ?: break
            try {
                s.close()
            } catch (_: Throwable) {
            }
        }
    }

    private fun addDiscovered(server: SmbDiscovered) {
        val key = server.host.lowercase()
        val existing = servers[key]
        if (existing == null) {
            servers[key] = server
        } else {
            val betterName = server.name?.takeIf { it.isNotBlank() } ?: existing.name
            val betterSource = if (server.source == "mdns") "mdns" else existing.source
            servers[key] = existing.copy(name = betterName, source = betterSource)
        }
        emitFound()
    }

    private fun sorted(): List<SmbDiscovered> =
        servers.values.sortedWith(
            compareBy<SmbDiscovered> { it.name.isNullOrBlank() }
                .thenBy { (it.name ?: it.host).lowercase() }
        )

    private fun emitFound() {
        val list = sorted()
        callback?.onFound(list)
    }

    private fun checkFinish() {
        if (finished || !active || !scanDone || !mdnsDone) return
        finished = true
        active = false
        val list = sorted()
        val message = when {
            list.isNotEmpty() -> "已发现 ${list.size} 台 SMB 设备"
            !hadLanAddress -> "未检测到局域网 IPv4 地址；可手动添加服务器"
            else -> "未发现可自动发现的设备，可手动添加 IP 或在下方选择已保存的服务器"
        }
        callback?.onScanningChanged(false)
        callback?.onFinished(list, message)
    }

    private fun isOnLan(): Boolean {
        return try {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return true
            val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
        } catch (_: Throwable) {
            true
        }
    }

    private fun findLocalIpv4(): String? {
        return try {
            val ifaces = Collections.list(NetworkInterface.getNetworkInterfaces())
            val candidates = ArrayList<Pair<String, String>>()
            for (nif in ifaces) {
                if (!nif.isUp || nif.isLoopback) continue
                for (addr in Collections.list(nif.inetAddresses)) {
                    if (addr is Inet4Address && !addr.isLoopbackAddress && !addr.isLinkLocalAddress) {
                        val ip = addr.hostAddress ?: continue
                        candidates.add((nif.name ?: "") to ip)
                    }
                }
            }
            val preferred = candidates.firstOrNull {
                val n = it.first.lowercase()
                n.startsWith("wlan") || n.startsWith("eth") || n.startsWith("en")
            }
            (preferred ?: candidates.firstOrNull())?.second
        } catch (_: Throwable) {
            null
        }
    }

    companion object {
        private const val SERVICE_TYPE = "_smb._tcp."
        private const val MDNS_TIMEOUT_MS = 4500L
    }
}