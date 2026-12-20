package com.hymvp.player

import android.app.Activity
import android.app.AlertDialog
import android.app.Dialog
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.text.TextUtils
import android.text.method.PasswordTransformationMethod
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.BaseAdapter
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import com.hymvp.player.net.SmbConnection
import com.hymvp.player.net.SmbDiscovered
import com.hymvp.player.net.SmbDiscovery
import com.hymvp.player.net.SmbEntry
import com.hymvp.player.net.SmbManager
import com.hymvp.player.net.SmbServerProfile
import com.hymvp.player.net.SmbServerStore
import java.util.Locale
import kotlin.math.min

/**
 * Full-screen SMB browser: saved/recent servers + LAN discovery on the left,
 * directory browsing on the right (single pane on phones). Connection dialog
 * validates input, shows inline errors, keeps passwords hidden by default and
 * only saves encrypted credentials after a successful login when the user opts in.
 */
class SmbBrowserActivity : Activity() {

    companion object {
        private const val TAG = "HY-Smb"
        const val EXTRA_PREFILL_HOST = "smb_prefill_host"
        const val EXTRA_PREFILL_SHARE = "smb_prefill_share"
        const val EXTRA_OPEN_CONNECT = "smb_open_connect"
        const val RESULT_URI = "smb_result_uri"
        const val RESULT_NAME = "smb_result_name"

        private val AUDIO_EXTS = setOf("mp3", "m4a", "aac", "flac", "wav", "ogg", "opus")
        private val STREAM_EXTS = setOf("m3u8", "mpd")

        fun createIntent(
            context: Context,
            prefillHost: String? = null,
            prefillShare: String? = null,
            openConnect: Boolean = false,
        ): Intent {
            val intent = Intent(context, SmbBrowserActivity::class.java)
            if (!prefillHost.isNullOrBlank()) intent.putExtra(EXTRA_PREFILL_HOST, prefillHost)
            if (!prefillShare.isNullOrBlank()) intent.putExtra(EXTRA_PREFILL_SHARE, prefillShare)
            if (openConnect) intent.putExtra(EXTRA_OPEN_CONNECT, true)
            return intent
        }
    }

    private data class ConnectForm(
        val host: String,
        val share: String,
        val user: String,
        val password: String,
        val domain: String,
        val remember: Boolean,
        val allowSmb1: Boolean,
        val title: String = "连接 SMB 服务器",
        val initialError: String? = null,
    )

    private val main = Handler(Looper.getMainLooper())

    private lateinit var smbRoot: View
    private lateinit var btnSmbBack: ImageButton
    private lateinit var btnSmbRefresh: TextView
    private lateinit var btnSmbAdd: TextView
    private lateinit var smbServerPanel: View
    private lateinit var smbFilePanel: View
    private lateinit var smbServerCount: TextView
    private lateinit var smbDiscoveryProgress: ProgressBar
    private lateinit var smbDiscoveryHint: TextView
    private lateinit var smbServerList: LinearLayout
    private lateinit var btnSmbForget: TextView
    private lateinit var btnSmbServers: TextView
    private lateinit var smbServerTitle: TextView
    private lateinit var smbServerSubtitle: TextView
    private lateinit var btnSmbChangeCreds: TextView
    private lateinit var btnSmbReload: ImageButton
    private lateinit var btnSmbParent: TextView
    private lateinit var smbPathText: TextView
    private lateinit var smbFileCount: TextView
    private lateinit var smbFileProgress: ProgressBar
    private lateinit var smbErrorBox: View
    private lateinit var smbErrorTitle: TextView
    private lateinit var smbErrorMessage: TextView
    private lateinit var btnSmbErrorRetry: TextView
    private lateinit var btnSmbErrorCreds: TextView
    private lateinit var smbFileList: ListView
    private lateinit var smbEmptyBox: View
    private lateinit var smbEmptyIcon: ImageView
    private lateinit var smbEmptyTitle: TextView
    private lateinit var smbEmptyDesc: TextView

    private var twoPane = false
    private var profiles: List<SmbServerProfile> = emptyList()
    private var discovered: List<SmbDiscovered> = emptyList()
    private var discoveryScanning = false
    private var discoveryMessage = ""
    private var discovery: SmbDiscovery? = null

    private var currentHost: String? = null
    private var currentPath: String = "/"
    private var currentEntries: List<SmbEntry> = emptyList()
    private var connectedProfile: SmbServerProfile? = null
    private var activeConn: SmbConnection? = null
    private var connecting = false
    private var autoConnectingHost: String? = null
    private var loadSeq = 0
    private var dialogSeq = 0
    private var connectDialog: Dialog? = null
    private var errorRetryAction: (() -> Unit)? = null
    private var errorCredsAction: (() -> Unit)? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_smb_browser)
        twoPane = resources.configuration.smallestScreenWidthDp >= 600
        bindViews()
        profiles = SmbServerStore.profiles(this)
        setupListeners()
        if (twoPane) {
            smbServerPanel.visibility = View.VISIBLE
            smbFilePanel.visibility = View.VISIBLE
            btnSmbServers.visibility = View.GONE
        } else {
            smbServerPanel.visibility = View.VISIBLE
            smbFilePanel.visibility = View.GONE
            btnSmbServers.visibility = View.VISIBLE
        }
        updateDiscoveryUi()
        showInitialState()
        refreshServerList()
        startDiscovery()
        handleIntentExtras()
    }

    override fun onDestroy() {
        main.removeCallbacksAndMessages(null)
        loadSeq++
        dialogSeq++
        try {
            discovery?.stop()
        } catch (_: Throwable) {
        }
        discovery = null
        try {
            connectDialog?.setOnDismissListener(null)
            connectDialog?.dismiss()
        } catch (_: Throwable) {
        }
        connectDialog = null
        super.onDestroy()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (connecting) {
            toast("正在连接…")
            return
        }
        val host = currentHost
        if (!twoPane && smbFilePanel.visibility == View.VISIBLE) {
            if (host != null && currentPath != "/" && activeConn != null) {
                loadDirectory(host, parentPath(currentPath))
            } else {
                showServerPanel()
            }
            return
        }
        if (host != null && currentPath != "/" && activeConn != null) {
            loadDirectory(host, parentPath(currentPath))
            return
        }
        @Suppress("DEPRECATION")
        super.onBackPressed()
    }

    private fun bindViews() {
        smbRoot = findViewById(R.id.smbRoot)
        btnSmbBack = findViewById(R.id.btnSmbBack)
        btnSmbRefresh = findViewById(R.id.btnSmbRefresh)
        btnSmbAdd = findViewById(R.id.btnSmbAdd)
        smbServerPanel = findViewById(R.id.smbServerPanel)
        smbFilePanel = findViewById(R.id.smbFilePanel)
        smbServerCount = findViewById(R.id.smbServerCount)
        smbDiscoveryProgress = findViewById(R.id.smbDiscoveryProgress)
        smbDiscoveryHint = findViewById(R.id.smbDiscoveryHint)
        smbServerList = findViewById(R.id.smbServerList)
        btnSmbForget = findViewById(R.id.btnSmbForget)
        btnSmbServers = findViewById(R.id.btnSmbServers)
        smbServerTitle = findViewById(R.id.smbServerTitle)
        smbServerSubtitle = findViewById(R.id.smbServerSubtitle)
        btnSmbChangeCreds = findViewById(R.id.btnSmbChangeCreds)
        btnSmbReload = findViewById(R.id.btnSmbReload)
        btnSmbParent = findViewById(R.id.btnSmbParent)
        smbPathText = findViewById(R.id.smbPathText)
        smbFileCount = findViewById(R.id.smbFileCount)
        smbFileProgress = findViewById(R.id.smbFileProgress)
        smbErrorBox = findViewById(R.id.smbErrorBox)
        smbErrorTitle = findViewById(R.id.smbErrorTitle)
        smbErrorMessage = findViewById(R.id.smbErrorMessage)
        btnSmbErrorRetry = findViewById(R.id.btnSmbErrorRetry)
        btnSmbErrorCreds = findViewById(R.id.btnSmbErrorCreds)
        smbFileList = findViewById(R.id.smbFileList)
        smbEmptyBox = findViewById(R.id.smbEmptyBox)
        smbEmptyIcon = findViewById(R.id.smbEmptyIcon)
        smbEmptyTitle = findViewById(R.id.smbEmptyTitle)
        smbEmptyDesc = findViewById(R.id.smbEmptyDesc)
    }

    private fun setupListeners() {
        btnSmbBack.setOnClickListener { finish() }
        btnSmbRefresh.setOnClickListener {
            startDiscovery()
            val host = currentHost
            if (host != null && activeConn != null) {
                loadDirectory(host, currentPath)
            }
        }
        btnSmbAdd.setOnClickListener {
            openConnectDialog(
                ConnectForm(host = "", share = "", user = "", password = "", domain = "", remember = false, allowSmb1 = false)
            )
        }
        btnSmbForget.setOnClickListener { confirmClearAll() }
        btnSmbServers.setOnClickListener { showServerPanel() }
        btnSmbChangeCreds.setOnClickListener {
            val host = currentHost ?: return@setOnClickListener
            openConnectForEdit(host, currentPath.trim('/'), authError = false, errorHint = null)
        }
        btnSmbReload.setOnClickListener {
            val host = currentHost
            if (host != null && activeConn != null) {
                loadDirectory(host, currentPath)
            } else if (connectedProfile != null) {
                startAutoConnect(connectedProfile!!)
            } else {
                startDiscovery()
            }
        }
        btnSmbParent.setOnClickListener {
            val host = currentHost ?: return@setOnClickListener
            if (currentPath != "/" && activeConn != null) loadDirectory(host, parentPath(currentPath))
        }
        btnSmbErrorRetry.setOnClickListener {
            val action = errorRetryAction
            hideError()
            action?.invoke()
        }
        btnSmbErrorCreds.setOnClickListener {
            errorCredsAction?.invoke()
        }
    }

    private fun handleIntentExtras() {
        val prefillHost = intent.getStringExtra(EXTRA_PREFILL_HOST).orEmpty().trim()
        val prefillShare = intent.getStringExtra(EXTRA_PREFILL_SHARE).orEmpty().trim()
        if (intent.getBooleanExtra(EXTRA_OPEN_CONNECT, false) && prefillHost.isNotBlank()) {
            val saved = SmbServerStore.find(this, prefillHost)
            val host = saved?.host ?: prefillHost
            val hasSaved = saved != null && SmbServerStore.hasSavedPassword(this, host)
            val form = ConnectForm(
                host = host,
                share = prefillShare.ifBlank { saved?.share.orEmpty() },
                user = saved?.user.orEmpty(),
                password = "",
                domain = saved?.domain.orEmpty(),
                remember = hasSaved,
                allowSmb1 = saved?.allowSmb1 ?: false,
                title = "连接 SMB 服务器",
            )
            smbRoot.post { if (!isFinishing && !isDestroyed) openConnectDialog(form) }
        }
    }

    // ------------------------------------------------------------ discovery & server list

    private fun startDiscovery() {
        discovery?.stop()
        discoveryScanning = true
        discovered = emptyList()
        discoveryMessage = ""
        updateDiscoveryUi()
        refreshServerList()
        val d = SmbDiscovery(applicationContext)
        discovery = d
        d.start(object : SmbDiscovery.Callback {
            override fun onScanningChanged(scanning: Boolean) {
                if (isFinishing || isDestroyed) return
                discoveryScanning = scanning
                updateDiscoveryUi()
                refreshServerList()
            }

            override fun onFound(servers: List<SmbDiscovered>) {
                if (isFinishing || isDestroyed) return
                discovered = servers
                updateDiscoveryUi()
                refreshServerList()
            }

            override fun onFinished(servers: List<SmbDiscovered>, message: String) {
                if (isFinishing || isDestroyed) return
                discovered = servers
                discoveryScanning = false
                discoveryMessage = if (servers.isNotEmpty()) discoverySummary(servers) else message
                updateDiscoveryUi()
                refreshServerList()
            }
        })
    }

    private fun discoverySummary(servers: List<SmbDiscovered>): String {
        val savedHosts = profiles.map { it.host.lowercase() }.toSet()
        val savedFound = servers.count { it.host.lowercase() in savedHosts }
        val newFound = servers.size - savedFound
        return when {
            savedFound > 0 && newFound > 0 -> "发现 ${servers.size} 台设备 · $savedFound 台已保存"
            savedFound > 0 -> "发现 ${servers.size} 台设备，均已保存"
            else -> "发现 ${servers.size} 台设备"
        }
    }

    private fun updateDiscoveryUi() {
        smbDiscoveryProgress.visibility = if (discoveryScanning) View.VISIBLE else View.GONE
        smbDiscoveryHint.text = when {
            discoveryScanning && discovered.isEmpty() -> "正在搜索局域网设备…"
            discoveryScanning -> "正在搜索更多设备…"
            discoveryMessage.isNotBlank() -> discoveryMessage
            else -> "点“刷新”重新搜索"
        }
    }

    private fun refreshServerList() {
        val savedHosts = profiles.map { it.host.lowercase() }.toSet()
        val unsaved = discovered.filter { it.host.lowercase() !in savedHosts }
        smbServerCount.text = buildString {
            append("已保存 ${profiles.size} 台")
            if (unsaved.isNotEmpty()) append(" · 发现 ${unsaved.size}")
        }
        btnSmbForget.visibility = if (profiles.isNotEmpty()) View.VISIBLE else View.GONE
        smbServerList.removeAllViews()

        smbServerList.addView(sectionHeader("已保存"))
        if (profiles.isEmpty()) {
            smbServerList.addView(placeholderRow("还没有保存的服务器"))
        } else {
            for (profile in profiles) smbServerList.addView(buildSavedServerRow(profile))
        }

        smbServerList.addView(sectionHeader("附近设备"))
        if (unsaved.isEmpty()) {
            smbServerList.addView(
                placeholderRow(
                    if (discoveryScanning) "正在搜索…"
                    else "没有发现设备\n可以直接输入 IP 地址"
                )
            )
        } else {
            for (server in unsaved) smbServerList.addView(buildDiscoveredServerRow(server))
        }
        smbServerList.addView(
            placeholderRow("长按可移除\n密码加密保存在本机").apply {
                setPadding(dp(4), dp(14), dp(4), dp(4))
                textSize = 11f
            }
        )
    }

    private fun sectionHeader(text: String): TextView {
        return TextView(this).apply {
            this.text = text
            textSize = 11f
            setTextColor(color(R.color.text_dim))
            letterSpacing = 0.06f
            setPadding(dp(4), dp(8), dp(4), dp(6))
        }
    }

    private fun placeholderRow(text: String): TextView {
        return TextView(this).apply {
            this.text = text
            textSize = 12f
            setTextColor(color(R.color.text_dim))
            setLineSpacing(0f, 1.25f)
            setPadding(dp(10), dp(10), dp(10), dp(10))
        }
    }

    private fun buildSavedServerRow(profile: SmbServerProfile): View {
        val hasSaved = SmbServerStore.hasSavedPassword(this, profile.host)
        val isConnecting = autoConnectingHost == profile.host
        val outer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, 0, dp(8))
        }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = ContextCompat.getDrawable(this@SmbBrowserActivity, R.drawable.bg_smb_row)
            setPadding(dp(12), dp(11), dp(10), dp(11))
            isClickable = true
            isFocusable = true
        }
        val iconBox = FrameLayout(this).apply {
            setBackgroundResource(R.drawable.bg_smb_icon)
        }
        if (isConnecting) {
            iconBox.addView(
                smallProgress(),
                FrameLayout.LayoutParams(dp(20), dp(20), Gravity.CENTER)
            )
        } else {
            iconBox.addView(
                ImageView(this).apply {
                    setImageResource(R.drawable.ic_dns_24)
                    imageTintList = ColorStateList.valueOf(color(R.color.accent))
                },
                FrameLayout.LayoutParams(dp(20), dp(20), Gravity.CENTER)
            )
        }
        row.addView(iconBox, LinearLayout.LayoutParams(dp(38), dp(38)))

        val textCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        val friendlyName = discovered.firstOrNull {
            it.host.equals(profile.host, ignoreCase = true) && !it.name.isNullOrBlank()
        }?.name
        val title = TextView(this).apply {
            text = if (friendlyName != null) "${profile.host} · $friendlyName" else profile.host
            textSize = 14.5f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(color(if (isConnecting) R.color.accent else R.color.text))
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        val auth = when {
            profile.guest -> "访客"
            profile.user.isBlank() -> "未设置用户名"
            profile.domain.isNotBlank() -> "${profile.domain}\\${profile.user}"
            else -> profile.user
        }
        val passLabel = when {
            profile.guest -> "免密"
            hasSaved -> "已记密码"
            else -> "需输入密码"
        }
        val loc = profile.share.ifBlank { "根目录" }
        val subtitle = TextView(this).apply {
            text = if (isConnecting) "正在连接 ${loc}…" else "$auth · $passLabel · $loc"
            textSize = 12f
            setTextColor(color(if (isConnecting) R.color.accent else R.color.text_dim))
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, dp(2), 0, 0)
        }
        textCol.addView(title)
        textCol.addView(subtitle)
        row.addView(textCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginStart = dp(10)
        })

        row.addView(
            ImageView(this).apply {
                setImageResource(R.drawable.ic_chevron_right_24)
                imageTintList = ColorStateList.valueOf(color(R.color.text_dim))
            },
            LinearLayout.LayoutParams(dp(18), dp(18)).apply { marginStart = dp(4) }
        )
        row.contentDescription = "${profile.host}，$auth，$passLabel"
        row.setOnClickListener {
            if (connecting) {
                toast("正在连接…")
            } else {
                connectSavedProfile(profile)
            }
        }
        row.setOnLongClickListener {
            confirmRemoveProfile(profile)
            true
        }
        outer.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        return outer
    }

    private fun buildDiscoveredServerRow(server: SmbDiscovered): View {
        val outer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, 0, dp(8))
        }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = ContextCompat.getDrawable(this@SmbBrowserActivity, R.drawable.bg_smb_row)
            setPadding(dp(12), dp(11), dp(10), dp(11))
            isClickable = true
            isFocusable = true
        }
        val iconBox = FrameLayout(this).apply { setBackgroundResource(R.drawable.bg_smb_icon) }
        iconBox.addView(
            ImageView(this).apply {
                setImageResource(R.drawable.ic_dns_24)
                imageTintList = ColorStateList.valueOf(color(R.color.accent))
            },
            FrameLayout.LayoutParams(dp(20), dp(20), Gravity.CENTER)
        )
        row.addView(iconBox, LinearLayout.LayoutParams(dp(38), dp(38)))
        val textCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val title = TextView(this).apply {
            text = server.name?.takeIf { it.isNotBlank() } ?: server.host
            textSize = 14.5f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(color(R.color.text))
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        val sourceLabel = if (server.source == "mdns") "mDNS" else "局域网扫描"
        val subtitle = TextView(this).apply {
            text = if (server.name.isNullOrBlank()) "SMB 服务 · $sourceLabel" else "${server.host} · $sourceLabel"
            textSize = 12f
            setTextColor(color(R.color.text_dim))
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, dp(2), 0, 0)
        }
        textCol.addView(title)
        textCol.addView(subtitle)
        row.addView(textCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginStart = dp(10)
        })
        row.addView(
            ImageView(this).apply {
                setImageResource(R.drawable.ic_chevron_right_24)
                imageTintList = ColorStateList.valueOf(color(R.color.text_dim))
            },
            LinearLayout.LayoutParams(dp(18), dp(18)).apply { marginStart = dp(4) }
        )
        row.setOnClickListener {
            openConnectDialog(
                ConnectForm(
                    host = server.host,
                    share = "",
                    user = "",
                    password = "",
                    domain = "",
                    remember = false,
                    allowSmb1 = false,
                    title = "连接 ${server.name?.takeIf { it.isNotBlank() } ?: server.host}",
                )
            )
        }
        outer.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        return outer
    }

    private fun confirmRemoveProfile(profile: SmbServerProfile) {
        AlertDialog.Builder(this)
            .setTitle("移除服务器")
            .setMessage("移除 ${profile.host}？已保存的密码也会删除。")
            .setPositiveButton("移除") { _, _ ->
                SmbServerStore.remove(applicationContext, profile.host)
                profiles = SmbServerStore.profiles(applicationContext)
                refreshServerList()
                toast("已移除 ${profile.host}")
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun confirmClearAll() {
        if (profiles.isEmpty()) return
        AlertDialog.Builder(this)
            .setTitle("清空已保存的服务器")
            .setMessage("清空 ${profiles.size} 个已保存的服务器和密码？当前连接不受影响。")
            .setPositiveButton("清空") { _, _ ->
                SmbServerStore.clearAll(applicationContext)
                profiles = SmbServerStore.profiles(applicationContext)
                refreshServerList()
                toast("已清空保存的服务器")
            }
            .setNegativeButton("取消", null)
            .show()
    }

    // ------------------------------------------------------------ connecting

    private fun connectSavedProfile(profile: SmbServerProfile) {
        if (connecting) {
            toast("正在连接…")
            return
        }
        if (!profile.guest && !SmbServerStore.hasSavedPassword(this, profile.host)) {
            openConnectDialog(
                ConnectForm(
                    host = profile.host,
                    share = profile.share,
                    user = profile.user,
                    password = "",
                    domain = profile.domain,
                    remember = false,
                    allowSmb1 = profile.allowSmb1,
                    title = "连接 ${profile.host}",
                )
            )
            return
        }
        startAutoConnect(profile)
    }

    private fun startAutoConnect(profile: SmbServerProfile) {
        if (connecting) return
        connecting = true
        autoConnectingHost = profile.host
        refreshServerList()
        if (currentHost == profile.host && !twoPane) switchToFilePanel()
        if (currentHost == profile.host) {
            smbServerSubtitle.text = "正在连接…"
            smbFileProgress.visibility = View.VISIBLE
            smbFileList.visibility = View.GONE
            smbEmptyBox.visibility = View.GONE
            hideError()
        }

        val basePath = runCatching { SmbManager.dirPathForShare(profile.share) }.getOrDefault("/")
        Thread({
            var startPath = basePath
            var entries: List<SmbEntry>? = null
            var failure: Throwable? = null
            var decryptFailed = false
            try {
                val password: String = if (profile.guest) {
                    ""
                } else {
                    val saved = SmbServerStore.rememberedPassword(applicationContext, profile.host)
                    if (saved == null) {
                        decryptFailed = true
                        ""
                    } else saved
                }
                if (!decryptFailed) {
                    val previous = SmbManager.snapshot()
                    try {
                        SmbManager.setConnection(
                            SmbConnection(profile.host, profile.user, password, profile.domain, profile.allowSmb1)
                        )
                        try {
                            entries = SmbManager.list(profile.host, startPath)
                        } catch (t: Throwable) {
                            if (startPath != "/" && isPathMissingError(t)) {
                                startPath = "/"
                                entries = SmbManager.list(profile.host, "/")
                            } else {
                                throw t
                            }
                        }
                    } catch (t: Throwable) {
                        SmbManager.restore(previous)
                        throw t
                    }
                }
            } catch (t: Throwable) {
                failure = t
            }
            val finalEntries = entries
            val finalPath = startPath
            val finalFailure = failure
            val wasDecryptFailure = decryptFailed
            main.post {
                if (isFinishing || isDestroyed) return@post
                connecting = false
                autoConnectingHost = null
                refreshServerList()
                when {
                    wasDecryptFailure -> {
                        val hasSaved = SmbServerStore.hasSavedPassword(this, profile.host)
                        openConnectDialog(
                            ConnectForm(
                                host = profile.host,
                                share = profile.share,
                                user = profile.user,
                                password = "",
                                domain = profile.domain,
                                remember = hasSaved,
                                allowSmb1 = profile.allowSmb1,
                                title = "连接 ${profile.host}",
                                initialError = "保存的密码已失效，请重新输入。",
                            )
                        )
                    }
                    finalFailure != null -> {
                        if (SmbManager.isAuthError(finalFailure)) {
                            openConnectForEdit(
                                host = profile.host,
                                share = profile.share.ifBlank { finalPath.trim('/') },
                                authError = true,
                                errorHint = "登录失败，请重新输入密码。",
                                title = "连接 ${profile.host}",
                            )
                        } else {
                            showConnectionError(profile, finalPath, friendlyWithHint(finalFailure, profile.allowSmb1))
                        }
                    }
                    else -> {
                        SmbServerStore.touch(applicationContext, profile.host, finalPath.trim('/'))
                        val updated = SmbServerStore.find(applicationContext, profile.host)
                            ?: profile.copy(share = finalPath.trim('/'))
                        onConnected(updated, finalPath, finalEntries ?: emptyList(), null)
                    }
                }
            }
        }, "smb-auto-connect").start()
    }

    private fun openConnectForEdit(
        host: String,
        share: String,
        authError: Boolean,
        errorHint: String?,
        title: String? = null,
    ) {
        val profile = SmbServerStore.find(this, host)
        val hasSaved = SmbServerStore.hasSavedPassword(this, host)
        val conn = activeConn?.takeIf { it.host.equals(host, ignoreCase = true) }
        val savedPwd = if (!authError && hasSaved) {
            runCatching { SmbServerStore.rememberedPassword(applicationContext, host) }.getOrNull().orEmpty()
        } else ""
        openConnectDialog(
            ConnectForm(
                host = profile?.host ?: host,
                share = share.trim('/'),
                user = profile?.user ?: conn?.user.orEmpty(),
                password = savedPwd,
                domain = profile?.domain ?: conn?.domain.orEmpty(),
                remember = hasSaved,
                allowSmb1 = profile?.allowSmb1 ?: conn?.allowSmb1 ?: false,
                title = title ?: "连接 $host",
                initialError = errorHint,
            )
        )
    }

    private fun onConnected(
        profile: SmbServerProfile,
        startPath: String,
        entries: List<SmbEntry>,
        toastNote: String?,
    ) {
        loadSeq++
        connecting = false
        autoConnectingHost = null
        currentHost = profile.host
        currentPath = if (startPath.endsWith("/")) startPath else "$startPath/"
        currentEntries = entries
        connectedProfile = profile
        activeConn = SmbManager.current()
        switchToFilePanel()
        profiles = SmbServerStore.profiles(this)
        refreshServerList()
        smbFileProgress.visibility = View.INVISIBLE
        smbFileList.isEnabled = true
        hideError()
        btnSmbChangeCreds.visibility = View.VISIBLE
        renderEntries(entries)
        if (!toastNote.isNullOrBlank()) toast(toastNote)
    }

    private fun showConnectionError(profile: SmbServerProfile, startPath: String, message: String) {
        loadSeq++
        currentHost = profile.host
        currentPath = if (startPath.endsWith("/")) startPath else "$startPath/"
        currentEntries = emptyList()
        connectedProfile = profile
        activeConn = null
        switchToFilePanel()
        smbFileProgress.visibility = View.INVISIBLE
        smbFileList.isEnabled = true
        smbServerTitle.text = profile.host
        smbServerSubtitle.text = "连接失败"
        smbPathText.text = "smb://${profile.host}$currentPath"
        smbFileCount.text = ""
        btnSmbChangeCreds.visibility = View.VISIBLE
        btnSmbParent.visibility = View.GONE
        showErrorBox(
            title = "无法连接服务器",
            message = message,
            retryLabel = "重试",
            onRetry = { startAutoConnect(profile) },
            onCreds = {
                openConnectForEdit(
                    host = profile.host,
                    share = profile.share,
                    authError = false,
                    errorHint = null,
                    title = "连接 ${profile.host}",
                )
            },
        )
    }

    private fun friendlyWithHint(t: Throwable, allowSmb1: Boolean): String {
        val msg = SmbManager.userFriendlyError(t)
        return if (SmbManager.isProtocolError(t) && !allowSmb1) {
            "$msg\n旧设备可在“修改凭据 → 高级选项”里允许旧版 SMB1。"
        } else msg
    }

    private fun isPathMissingError(t: Throwable): Boolean {
        val parts = ArrayList<String>()
        var cur: Throwable? = t
        var depth = 0
        while (cur != null && depth < 4) {
            cur.message?.let { parts.add(it) }
            cur = cur.cause
            depth++
        }
        val text = parts.joinToString(" ").lowercase()
        return text.contains("not found") || text.contains("does not exist") ||
            text.contains("no such file") || text.contains("object_name_not_found") ||
            text.contains("bad_network_name") || text.contains("cannot find")
    }

    // ------------------------------------------------------------ file panel

    private fun showServerPanel() {
        if (twoPane) return
        smbFilePanel.visibility = View.GONE
        smbServerPanel.visibility = View.VISIBLE
        profiles = SmbServerStore.profiles(this)
        refreshServerList()
    }

    private fun switchToFilePanel() {
        if (!twoPane) {
            smbServerPanel.visibility = View.GONE
            smbFilePanel.visibility = View.VISIBLE
            btnSmbServers.visibility = View.VISIBLE
        }
    }

    private fun showInitialState() {
        smbFileProgress.visibility = View.INVISIBLE
        hideError()
        smbServerTitle.text = "浏览共享文件"
        smbServerSubtitle.text = "未连接"
        smbPathText.text = "smb://"
        smbFileCount.text = ""
        btnSmbParent.visibility = View.GONE
        btnSmbChangeCreds.visibility = View.GONE
        smbFileList.visibility = View.GONE
        showEmptyBox(
            R.drawable.ic_dns_24,
            "选择服务器",
            "选择已保存或发现的设备，或点“添加”输入地址。",
        )
    }

    private fun updateFileHeader() {
        val host = currentHost ?: return
        val c = activeConn
        smbServerTitle.text = host
        val authText = when {
            c == null -> ""
            c.user.isBlank() && c.password.isEmpty() -> "访客访问"
            else -> "用户 ${c.user}" + if (c.domain.isNotBlank()) "（${c.domain}）" else ""
        }
        val protoText = when {
            c == null -> ""
            c.allowSmb1 -> "允许 SMB1（兼容模式）"
            else -> "SMB2/3 安全协商"
        }
        smbServerSubtitle.text = listOf(authText, protoText).filter { it.isNotBlank() }.joinToString(" · ")
            .ifBlank { "未连接" }
        smbPathText.text = "smb://$host$currentPath"
        val dirs = currentEntries.count { it.isDir }
        val files = currentEntries.size - dirs
        smbFileCount.text = "$dirs 个文件夹 · $files 个文件"
        btnSmbParent.visibility = if (currentPath != "/") View.VISIBLE else View.GONE
    }

    private fun renderEntries(entries: List<SmbEntry>) {
        updateFileHeader()
        if (entries.isEmpty()) {
            smbFileList.adapter = null
            smbFileList.visibility = View.GONE
            if (currentPath == "/") {
                showEmptyBox(
                    R.drawable.ic_folder_open_24,
                    "没有可访问的共享",
                    "服务器没有返回共享目录，或当前账号没有权限。\n可以点“凭据”换个账号。",
                )
            } else {
                showEmptyBox(
                    R.drawable.ic_folder_open_24,
                    "这个目录是空的",
                    "这个目录里没有可播放的内容。",
                )
            }
            return
        }
        smbEmptyBox.visibility = View.GONE
        hideError()
        smbFileList.visibility = View.VISIBLE
        smbFileList.adapter = object : BaseAdapter() {
            override fun getCount(): Int = entries.size
            override fun getItem(position: Int): Any = entries[position]
            override fun getItemId(position: Int): Long = entries[position].path.hashCode().toLong()
            override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
                val entry = entries[position]
                return buildFileRow(entry)
            }
        }
    }

    private fun buildFileRow(entry: SmbEntry): View {
        val outer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, 0, dp(6))
        }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = ContextCompat.getDrawable(this@SmbBrowserActivity, R.drawable.bg_smb_row)
            setPadding(dp(12), dp(10), dp(10), dp(10))
            isClickable = true
            isFocusable = true
        }
        val iconBox = FrameLayout(this).apply { setBackgroundResource(R.drawable.bg_smb_icon) }
        iconBox.addView(
            ImageView(this).apply {
                setImageResource(if (entry.isDir) R.drawable.ic_folder_open_24 else R.drawable.ic_play_24)
                imageTintList = ColorStateList.valueOf(color(R.color.accent))
            },
            FrameLayout.LayoutParams(dp(20), dp(20), Gravity.CENTER)
        )
        row.addView(iconBox, LinearLayout.LayoutParams(dp(40), dp(40)))

        val textCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val title = TextView(this).apply {
            text = entry.name
            textSize = 14.5f
            setTextColor(color(R.color.text))
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        val subtitle = TextView(this).apply {
            text = if (entry.isDir) "文件夹" else "${mediaKind(entry.name)} · ${formatSize(entry.size)}"
            textSize = 12f
            setTextColor(color(R.color.text_dim))
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, dp(2), 0, 0)
        }
        textCol.addView(title)
        textCol.addView(subtitle)
        row.addView(textCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginStart = dp(10)
        })
        row.addView(
            ImageView(this).apply {
                setImageResource(if (entry.isDir) R.drawable.ic_chevron_right_24 else R.drawable.ic_play_24)
                imageTintList = ColorStateList.valueOf(color(if (entry.isDir) R.color.text_dim else R.color.accent))
            },
            LinearLayout.LayoutParams(dp(18), dp(18)).apply { marginStart = dp(4) }
        )
        row.setOnClickListener {
            if (entry.isDir) {
                val host = currentHost ?: return@setOnClickListener
                loadDirectory(host, entry.path)
            } else {
                selectFile(entry)
            }
        }
        outer.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        return outer
    }

    private fun selectFile(entry: SmbEntry) {
        val host = currentHost ?: return
        val uri = Uri.Builder().scheme("smb").authority(host).path(entry.path).build()
        val data = Intent()
            .putExtra(RESULT_URI, uri.toString())
            .putExtra(RESULT_NAME, entry.name)
        setResult(RESULT_OK, data)
        finish()
    }

    private fun loadDirectory(host: String, path: String) {
        val target = if (path.endsWith("/")) path else "$path/"
        val seq = ++loadSeq
        smbFileProgress.visibility = View.VISIBLE
        hideError()
        smbFileList.isEnabled = false
        Thread({
            var entries: List<SmbEntry>? = null
            var failure: Throwable? = null
            try {
                entries = SmbManager.list(host, target)
            } catch (t: Throwable) {
                failure = t
            }
            main.post {
                if (isFinishing || isDestroyed || seq != loadSeq) return@post
                smbFileProgress.visibility = View.INVISIBLE
                smbFileList.isEnabled = true
                val failed = failure
                if (failed != null) {
                    showDirectoryError(host, target, failed)
                } else {
                    currentHost = host
                    currentPath = target
                    currentEntries = entries ?: emptyList()
                    SmbServerStore.touch(applicationContext, host, target.trim('/'))
                    connectedProfile = SmbServerStore.find(applicationContext, host) ?: connectedProfile
                    profiles = SmbServerStore.profiles(applicationContext)
                    refreshServerList()
                    renderEntries(currentEntries)
                }
            }
        }, "smb-list").start()
    }

    private fun showDirectoryError(host: String, targetPath: String, t: Throwable) {
        val auth = SmbManager.isAuthError(t)
        val allowSmb1 = activeConn?.allowSmb1 ?: connectedProfile?.allowSmb1 ?: false
        val message = friendlyWithHint(t, allowSmb1) + "\n路径：smb://$host$targetPath"
        showErrorBox(
            title = "无法读取此目录",
            message = message,
            retryLabel = "重试",
            onRetry = { loadDirectory(host, targetPath) },
            onCreds = {
                openConnectForEdit(
                    host = host,
                    share = targetPath.trim('/'),
                    authError = auth,
                    errorHint = if (auth) "登录失败或凭据已失效，请重新输入密码。" else null,
                    title = "连接 $host",
                )
            },
        )
        smbFileCount.text = ""
    }

    private fun showErrorBox(
        title: String,
        message: String,
        retryLabel: String = "重试",
        onRetry: (() -> Unit)? = null,
        onCreds: (() -> Unit)? = null,
    ) {
        errorRetryAction = onRetry
        errorCredsAction = onCreds
        smbErrorTitle.text = title
        smbErrorMessage.text = message
        btnSmbErrorRetry.text = retryLabel
        btnSmbErrorRetry.visibility = if (onRetry != null) View.VISIBLE else View.GONE
        btnSmbErrorCreds.visibility = if (onCreds != null) View.VISIBLE else View.GONE
        smbErrorBox.visibility = View.VISIBLE
        smbFileList.visibility = View.GONE
        smbEmptyBox.visibility = View.GONE
    }

    private fun hideError() {
        smbErrorBox.visibility = View.GONE
        errorRetryAction = null
        errorCredsAction = null
    }

    private fun showEmptyBox(iconRes: Int, title: String, desc: String) {
        smbEmptyIcon.setImageResource(iconRes)
        smbEmptyTitle.text = title
        smbEmptyDesc.text = desc
        smbFileList.visibility = View.GONE
        smbErrorBox.visibility = View.GONE
        smbEmptyBox.visibility = View.VISIBLE
    }

    // ------------------------------------------------------------ connect dialog

    private fun openConnectDialog(form: ConnectForm) {
        connectDialog?.let {
            it.setOnDismissListener(null)
            it.dismiss()
        }
        dialogSeq++
        val seq = dialogSeq

        val dialog = Dialog(this)
        dialog.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE)
        val scroll = layoutInflater.inflate(R.layout.dialog_smb_connect, null) as ScrollView
        scroll.importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
        dialog.setContentView(scroll)
        // Keep SMB credentials out of screenshots, recents previews and external autofill services.
        dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        dialog.setCancelable(true)
        dialog.setCanceledOnTouchOutside(true)

        val titleView = scroll.findViewById<TextView>(R.id.smbDialogTitle)
        val errorBox = scroll.findViewById<View>(R.id.smbDialogErrorBox)
        val errorText = scroll.findViewById<TextView>(R.id.smbDialogError)
        val hostInput = scroll.findViewById<EditText>(R.id.smbDialogHost)
        val shareInput = scroll.findViewById<EditText>(R.id.smbDialogShare)
        val userInput = scroll.findViewById<EditText>(R.id.smbDialogUser)
        val passInput = scroll.findViewById<EditText>(R.id.smbDialogPass)
        val domainInput = scroll.findViewById<EditText>(R.id.smbDialogDomain)
        val btnTogglePass = scroll.findViewById<TextView>(R.id.btnSmbTogglePass)
        val chkRemember = scroll.findViewById<CheckBox>(R.id.chkSmbRemember)
        val btnAdvanced = scroll.findViewById<TextView>(R.id.btnSmbAdvanced)
        val advancedGroup = scroll.findViewById<View>(R.id.smbAdvancedGroup)
        val chkAllowSmb1 = scroll.findViewById<CheckBox>(R.id.chkSmbAllowSmb1)
        val progressRow = scroll.findViewById<View>(R.id.smbDialogProgressRow)
        val btnCancel = scroll.findViewById<TextView>(R.id.btnSmbDialogCancel)
        val btnConnect = scroll.findViewById<TextView>(R.id.btnSmbDialogConnect)

        titleView.text = form.title
        hostInput.setText(form.host)
        shareInput.setText(form.share)
        userInput.setText(form.user)
        passInput.setText(form.password)
        domainInput.setText(form.domain)
        chkRemember.isChecked = form.remember
        chkAllowSmb1.isChecked = form.allowSmb1
        if (form.initialError.isNullOrBlank()) {
            errorBox.visibility = View.GONE
        } else {
            errorBox.visibility = View.VISIBLE
            errorText.text = form.initialError
        }

        var advancedVisible = form.domain.isNotBlank() || form.allowSmb1
        fun applyAdvanced() {
            advancedGroup.visibility = if (advancedVisible) View.VISIBLE else View.GONE
            btnAdvanced.text = if (advancedVisible) "高级选项 ▴" else "高级选项 ▾"
        }
        applyAdvanced()

        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        val dm = resources.displayMetrics
        val dialogWidth = min((dm.widthPixels * 0.92f).toInt(), dp(540))
        val maxDialogHeight = (dm.heightPixels * 0.88f).toInt()
        var resizeDialog: (() -> Unit)? = null
        resizeDialog = {
            if (dialog.isShowing) {
                scroll.measure(
                    View.MeasureSpec.makeMeasureSpec(dialogWidth, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
                )
                val h = min(scroll.measuredHeight, maxDialogHeight)
                dialog.window?.setLayout(dialogWidth, h)
            }
        }

        var passwordVisible = false
        passInput.transformationMethod = PasswordTransformationMethod.getInstance()
        btnTogglePass.setOnClickListener {
            passwordVisible = !passwordVisible
            passInput.transformationMethod = if (passwordVisible) null else PasswordTransformationMethod.getInstance()
            btnTogglePass.text = if (passwordVisible) "隐藏" else "显示"
            passInput.setSelection(passInput.text.length)
        }
        btnAdvanced.setOnClickListener {
            advancedVisible = !advancedVisible
            applyAdvanced()
            resizeDialog?.invoke()
        }

        fun showDialogError(message: String?) {
            if (message.isNullOrBlank()) {
                errorBox.visibility = View.GONE
            } else {
                errorText.text = message
                errorBox.visibility = View.VISIBLE
            }
            resizeDialog?.invoke()
        }

        val inputs = listOf<View>(
            hostInput, shareInput, userInput, passInput, domainInput,
            btnTogglePass, chkRemember, btnAdvanced, chkAllowSmb1, btnCancel,
        )
        var busy = false
        fun setBusy(value: Boolean) {
            busy = value
            for (v in inputs) v.isEnabled = !value
            btnConnect.isEnabled = !value
            btnConnect.alpha = if (value) 0.55f else 1f
            btnConnect.text = if (value) "连接中…" else "连接"
            progressRow.visibility = if (value) View.VISIBLE else View.GONE
            resizeDialog?.invoke()
        }

        btnCancel.setOnClickListener { dialog.dismiss() }
        btnConnect.setOnClickListener {
            if (busy) return@setOnClickListener
            val parsed = try {
                SmbManager.splitInput(hostInput.text.toString(), shareInput.text.toString())
            } catch (e: IllegalArgumentException) {
                showDialogError(e.message ?: "服务器地址格式不正确")
                hostInput.requestFocus()
                return@setOnClickListener
            }
            val host = parsed.first
            val share = parsed.second
            val user = userInput.text.toString().trim()
            val domain = domainInput.text.toString().trim()
            val pass = passInput.text.toString()
            val allowSmb1 = chkAllowSmb1.isChecked
            val remember = chkRemember.isChecked
            val startPath = SmbManager.dirPathForShare(share)
            showDialogError(null)
            setBusy(true)
            Thread({
                var entries: List<SmbEntry>? = null
                var failure: Throwable? = null
                val previous = SmbManager.snapshot()
                try {
                    SmbManager.setConnection(SmbConnection(host, user, pass, domain, allowSmb1))
                    entries = SmbManager.list(host, startPath)
                } catch (t: Throwable) {
                    SmbManager.restore(previous)
                    failure = t
                }
                val failed = failure
                val resultEntries = entries ?: emptyList()
                main.post {
                    if (isFinishing || isDestroyed || seq != dialogSeq) return@post
                    if (failed != null) {
                        setBusy(false)
                        showDialogError(friendlyWithHint(failed, allowSmb1))
                        if (SmbManager.isAuthError(failed)) {
                            passInput.setText("")
                            passInput.requestFocus()
                        }
                    } else {
                        val stored = SmbServerStore.saveAfterConnect(
                            applicationContext, host, user, domain, startPath.trim('/'), allowSmb1, pass, remember
                        )
                        val profile = SmbServerStore.find(applicationContext, host)
                            ?: SmbServerProfile(
                                host = host,
                                user = user,
                                domain = domain,
                                share = startPath.trim('/'),
                                allowSmb1 = allowSmb1,
                                guest = user.isBlank() && pass.isEmpty(),
                                lastUsedAt = System.currentTimeMillis(),
                            )
                        dialog.setOnDismissListener(null)
                        if (connectDialog === dialog) connectDialog = null
                        dialog.dismiss()
                        val note = when {
                            remember && pass.isNotEmpty() && stored -> "已连接，密码已加密保存"
                            remember && pass.isNotEmpty() && !stored -> "已连接，但密码没能保存（系统密钥库不可用）"
                            else -> null
                        }
                        onConnected(profile, startPath, resultEntries, note)
                    }
                }
            }, "smb-connect").start()
        }
        passInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                btnConnect.performClick()
                true
            } else false
        }
        domainInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                btnConnect.performClick()
                true
            } else false
        }

        dialog.setOnDismissListener {
            if (connectDialog === dialog) {
                connectDialog = null
                dialogSeq++
            }
        }
        connectDialog = dialog
        dialog.show()
        resizeDialog?.invoke()
    }

    // ------------------------------------------------------------ helpers

    private fun smallProgress(): ProgressBar {
        return ProgressBar(this, null, android.R.attr.progressBarStyleSmall).apply {
            isIndeterminate = true
            indeterminateTintList = ColorStateList.valueOf(color(R.color.accent))
        }
    }

    private fun parentPath(path: String): String {
        val trimmed = path.trimEnd('/')
        val idx = trimmed.lastIndexOf('/')
        return if (idx <= 0) "/" else trimmed.substring(0, idx + 1)
    }

    private fun mediaKind(name: String): String {
        val ext = name.substringAfterLast('.', "").lowercase()
        return when (ext) {
            in AUDIO_EXTS -> "音频"
            in STREAM_EXTS -> "流媒体"
            else -> "视频"
        }
    }

    private fun formatSize(bytes: Long): String {
        if (bytes <= 0L) return "未知大小"
        val kb = 1024.0
        val mb = kb * 1024
        val gb = mb * 1024
        return when {
            bytes >= gb -> String.format(Locale.US, "%.2f GB", bytes / gb)
            bytes >= mb -> String.format(Locale.US, "%.1f MB", bytes / mb)
            bytes >= kb -> String.format(Locale.US, "%.0f KB", bytes / kb)
            else -> "$bytes B"
        }
    }

    private fun color(resId: Int): Int = ContextCompat.getColor(this, resId)

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value.toFloat(), resources.displayMetrics).toInt()

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }
}