package com.hymvp.player

import android.app.Activity
import android.app.AlertDialog
import android.app.Dialog
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.TextUtils
import android.text.method.PasswordTransformationMethod
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.Window
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.AbsListView
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.GridView
import android.widget.HorizontalScrollView
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import com.hymvp.player.net.JellyfinClient
import com.hymvp.player.net.JellyfinDiscovered
import com.hymvp.player.net.JellyfinDiscovery
import com.hymvp.player.net.JellyfinHttpException
import com.hymvp.player.net.JellyfinItem
import com.hymvp.player.net.JellyfinPosterLoader
import com.hymvp.player.net.JellyfinServerProfile
import com.hymvp.player.net.JellyfinServerStore
import java.util.Locale
import kotlin.math.min

/**
 * Full-screen Jellyfin browser: saved/discovered servers on the left, media
 * library / show / folder listing on the right (single pane on phones).
 * Clicking a playable item resolves PlaybackInfo and returns the stream URL
 * to MainActivity; authentication headers are added later by
 * [com.hymvp.player.net.AppDataSourceFactory] and never put in the URL.
 */
class JellyfinBrowserActivity : Activity() {

    private data class NavNode(
        val id: String?,
        val title: String,
        val type: String,
        val seriesId: String = "",
    )

    private sealed class Row {
        data class Header(val text: String) : Row()
        data class Item(val item: JellyfinItem) : Row()
    }

    private data class LoginForm(
        val server: String = "",
        val user: String = "",
        val password: String = "",
        val title: String = "登录 Jellyfin 服务器",
        val initialError: String? = null,
    )

    companion object {
        private const val TAG = "HY-Jellyfin"
        const val RESULT_URL = "jellyfin_result_url"
        const val RESULT_TITLE = "jellyfin_result_title"
        const val RESULT_DIRECT = "jellyfin_result_direct"
        const val RESULT_HLS = "jellyfin_result_hls"
        const val RESULT_START_MS = "jellyfin_result_start_ms"
        const val RESULT_SERVER_URL = "jellyfin_result_server_url"
        const val EXTRA_PREFILL_SERVER = "jellyfin_prefill_server"
        const val EXTRA_OPEN_LOGIN = "jellyfin_open_login"

        fun createIntent(
            context: Context,
            prefillServer: String? = null,
            openLogin: Boolean = false,
        ): Intent {
            val intent = Intent(context, JellyfinBrowserActivity::class.java)
            if (!prefillServer.isNullOrBlank()) intent.putExtra(EXTRA_PREFILL_SERVER, prefillServer)
            if (openLogin) intent.putExtra(EXTRA_OPEN_LOGIN, true)
            return intent
        }
    }

    private val main = Handler(Looper.getMainLooper())

    private lateinit var jfRoot: View
    private lateinit var btnJfBack: ImageButton
    private lateinit var btnJfRefresh: TextView
    private lateinit var btnJfAdd: TextView
    private lateinit var jfServerPanel: View
    private lateinit var jfFilePanel: View
    private lateinit var jfServerCount: TextView
    private lateinit var jfDiscoveryProgress: ProgressBar
    private lateinit var jfDiscoveryHint: TextView
    private lateinit var jfServerList: LinearLayout
    private lateinit var btnJfForget: TextView
    private lateinit var btnJfServers: TextView
    private lateinit var jfServerTitle: TextView
    private lateinit var jfServerSubtitle: TextView
    private lateinit var btnJfChangeCreds: TextView
    private lateinit var btnJfReload: ImageButton
    private lateinit var btnJfParent: TextView
    private lateinit var jfPathText: TextView
    private lateinit var jfFileCount: TextView
    private lateinit var jfFileProgress: ProgressBar
    private lateinit var jfErrorBox: View
    private lateinit var jfErrorTitle: TextView
    private lateinit var jfErrorMessage: TextView
    private lateinit var btnJfErrorRetry: TextView
    private lateinit var btnJfErrorCreds: TextView
    private lateinit var jfFileList: ListView
    private lateinit var jfEmptyBox: View
    private lateinit var jfEmptyIcon: ImageView
    private lateinit var jfEmptyTitle: TextView
    private lateinit var jfEmptyDesc: TextView

    private var twoPane = false
    private var profiles: List<JellyfinServerProfile> = emptyList()
    private var discovered: List<JellyfinDiscovered> = emptyList()
    private var discoveryScanning = false
    private var discoveryMessage = ""
    private var discovery: JellyfinDiscovery? = null

    private var currentProfile: JellyfinServerProfile? = null
    private var currentToken: String? = null
    private val navStack = ArrayList<NavNode>()
    private var rows: List<Row> = emptyList()
    private var loading = false
    private var connectingServerUrl: String? = null
    private var preparingItemId: String? = null
    private var loadSeq = 0
    private var dialogSeq = 0
    private var connectDialog: Dialog? = null
    private var errorRetryAction: (() -> Unit)? = null
    private var errorLoginAction: (() -> Unit)? = null
    private var adapter: JfAdapter? = null

    private lateinit var btnJfViewMode: TextView
    private lateinit var jfPosterGrid: GridView
    private lateinit var jfHomeScroll: ScrollView
    private lateinit var jfHomeContent: LinearLayout
    private var wallAdapter: JfWallAdapter? = null
    private val posterLoader by lazy { JellyfinPosterLoader(applicationContext) }
    private var wallMode = true
    private var currentIsRoot = false
    private var rootResume: List<JellyfinItem> = emptyList()
    private var rootViews: List<JellyfinItem> = emptyList()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        com.hymvp.player.net.AppContextHolder.init(this)
        setContentView(R.layout.activity_jellyfin_browser)
        twoPane = resources.configuration.smallestScreenWidthDp >= 600
        bindViews()
        profiles = JellyfinServerStore.profiles(this)
        setupListeners()
        if (twoPane) {
            jfServerPanel.visibility = View.VISIBLE
            jfFilePanel.visibility = View.VISIBLE
            btnJfServers.visibility = View.GONE
            showEmptyBox(R.drawable.ic_jellyfin_24, "选择 Jellyfin 服务器", "选择已保存或发现的服务器，或点“添加”登录")
            updateHeader("未连接", "选择服务器浏览媒体库")
        } else {
            jfServerPanel.visibility = View.VISIBLE
            jfFilePanel.visibility = View.GONE
            btnJfServers.visibility = View.GONE
        }
        updateDiscoveryUi()
        refreshServerList()
        startDiscovery()
        handleIntentExtras()
    }

    override fun onDestroy() {
        main.removeCallbacksAndMessages(null)
        loadSeq++
        dialogSeq++
        try { posterLoader.close() } catch (_: Throwable) {}
        try { discovery?.stop() } catch (_: Throwable) {}
        discovery = null
        try {
            connectDialog?.setOnDismissListener(null)
            connectDialog?.dismiss()
        } catch (_: Throwable) {}
        connectDialog = null
        super.onDestroy()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (::jfPosterGrid.isInitialized) {
            jfPosterGrid.numColumns = wallColumns()
            wallAdapter?.notifyDataSetChanged()
            if (currentIsRoot && wallMode && jfHomeScroll.visibility == View.VISIBLE) {
                buildHomeWall(preserveScroll = true)
            }
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        val host = currentProfile
        if (!twoPane && jfFilePanel.visibility == View.VISIBLE) {
            if (host != null && navStack.size > 1) {
                navStack.removeAt(navStack.size - 1)
                reloadCurrentNav()
            } else {
                showServerPanel()
            }
            return
        }
        if (host != null && navStack.size > 1) {
            navStack.removeAt(navStack.size - 1)
            reloadCurrentNav()
            return
        }
        @Suppress("DEPRECATION")
        super.onBackPressed()
    }

    private fun bindViews() {
        jfRoot = findViewById(R.id.jfRoot)
        btnJfBack = findViewById(R.id.btnJfBack)
        btnJfRefresh = findViewById(R.id.btnJfRefresh)
        btnJfAdd = findViewById(R.id.btnJfAdd)
        jfServerPanel = findViewById(R.id.jfServerPanel)
        jfFilePanel = findViewById(R.id.jfFilePanel)
        jfServerCount = findViewById(R.id.jfServerCount)
        jfDiscoveryProgress = findViewById(R.id.jfDiscoveryProgress)
        jfDiscoveryHint = findViewById(R.id.jfDiscoveryHint)
        jfServerList = findViewById(R.id.jfServerList)
        btnJfForget = findViewById(R.id.btnJfForget)
        btnJfServers = findViewById(R.id.btnJfServers)
        jfServerTitle = findViewById(R.id.jfServerTitle)
        jfServerSubtitle = findViewById(R.id.jfServerSubtitle)
        btnJfChangeCreds = findViewById(R.id.btnJfChangeCreds)
        btnJfReload = findViewById(R.id.btnJfReload)
        btnJfParent = findViewById(R.id.btnJfParent)
        jfPathText = findViewById(R.id.jfPathText)
        jfFileCount = findViewById(R.id.jfFileCount)
        btnJfViewMode = findViewById(R.id.btnJfViewMode)
        jfFileProgress = findViewById(R.id.jfFileProgress)
        jfErrorBox = findViewById(R.id.jfErrorBox)
        jfErrorTitle = findViewById(R.id.jfErrorTitle)
        jfErrorMessage = findViewById(R.id.jfErrorMessage)
        btnJfErrorRetry = findViewById(R.id.btnJfErrorRetry)
        btnJfErrorCreds = findViewById(R.id.btnJfErrorCreds)
        jfFileList = findViewById(R.id.jfFileList)
        jfPosterGrid = findViewById(R.id.jfPosterGrid)
        jfHomeScroll = findViewById(R.id.jfHomeScroll)
        jfHomeContent = findViewById(R.id.jfHomeContent)
        jfEmptyBox = findViewById(R.id.jfEmptyBox)
        jfEmptyIcon = findViewById(R.id.jfEmptyIcon)
        jfEmptyTitle = findViewById(R.id.jfEmptyTitle)
        jfEmptyDesc = findViewById(R.id.jfEmptyDesc)
        adapter = JfAdapter()
        jfFileList.adapter = adapter
        jfFileList.divider = ColorDrawable(Color.TRANSPARENT)
        jfFileList.dividerHeight = dp(8)
        jfFileList.setOnItemClickListener { _, _, position, _ ->
            val row = rows.getOrNull(position) ?: return@setOnItemClickListener
            if (row !is Row.Item) return@setOnItemClickListener
            onJellyfinItemClick(row.item)
        }
        wallAdapter = JfWallAdapter()
        jfPosterGrid.adapter = wallAdapter
        jfPosterGrid.horizontalSpacing = dp(10)
        jfPosterGrid.verticalSpacing = dp(12)
        jfPosterGrid.numColumns = wallColumns()
        jfPosterGrid.setOnItemClickListener { _, _, position, _ ->
            val item = wallAdapter?.items?.getOrNull(position) ?: return@setOnItemClickListener
            onJellyfinItemClick(item)
        }
    }

    private fun onJellyfinItemClick(item: JellyfinItem) {
        when {
            item.isFolder -> openFolder(item)
            item.isPlayable -> preparePlayback(item)
            else -> toast("暂不支持浏览此类型：${item.type}")
        }
    }

    private fun setupListeners() {
        btnJfBack.setOnClickListener { finish() }
        btnJfRefresh.setOnClickListener {
            startDiscovery()
            val profile = currentProfile
            if (profile != null && currentToken != null) {
                if (navStack.size > 1) reloadCurrentNav() else loadRoot(profile, currentToken!!)
            }
        }
        btnJfAdd.setOnClickListener {
            openLoginDialog(LoginForm())
        }
        btnJfForget.setOnClickListener { confirmClearAll() }
        btnJfServers.setOnClickListener { showServerPanel() }
        btnJfChangeCreds.setOnClickListener {
            val profile = currentProfile ?: return@setOnClickListener
            openLoginDialog(
                LoginForm(
                    server = profile.serverUrl,
                    user = profile.userName,
                    title = "重新登录 ${profile.serverName.ifBlank { profile.serverUrl }}",
                )
            )
        }
        btnJfReload.setOnClickListener {
            val profile = currentProfile
            val token = currentToken
            if (profile != null && token != null) {
                if (navStack.size > 1) reloadCurrentNav() else loadRoot(profile, token)
            } else if (profiles.isNotEmpty()) {
                connectSavedProfile(profiles.first())
            } else {
                startDiscovery()
            }
        }
        btnJfParent.setOnClickListener {
            if (navStack.size > 1) {
                navStack.removeAt(navStack.size - 1)
                reloadCurrentNav()
            }
        }
        btnJfErrorRetry.setOnClickListener {
            val action = errorRetryAction
            hideError()
            action?.invoke()
        }
        btnJfErrorCreds.setOnClickListener { errorLoginAction?.invoke() }
        btnJfViewMode.setOnClickListener {
            wallMode = !wallMode
            renderRows(null)
            updateNavUi()
        }
    }

    private fun handleIntentExtras() {
        val prefill = intent.getStringExtra(EXTRA_PREFILL_SERVER).orEmpty().trim()
        if (intent.getBooleanExtra(EXTRA_OPEN_LOGIN, false) && prefill.isNotBlank()) {
            val saved = JellyfinServerStore.find(this, prefill)
            jfRoot.post {
                if (isFinishing || isDestroyed) return@post
                openLoginDialog(
                    LoginForm(
                        server = saved?.serverUrl ?: prefill,
                        user = saved?.userName.orEmpty(),
                        title = if (saved != null) "重新登录 ${saved.serverName.ifBlank { saved.serverUrl }}" else "登录 Jellyfin 服务器",
                        initialError = if (saved != null) "登录已失效，请重新输入密码。" else null,
                    )
                )
            }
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
        val d = JellyfinDiscovery(applicationContext)
        discovery = d
        d.start(object : JellyfinDiscovery.Callback {
            override fun onScanningChanged(scanning: Boolean) {
                if (isFinishing || isDestroyed) return
                discoveryScanning = scanning
                updateDiscoveryUi()
                refreshServerList()
            }

            override fun onFound(servers: List<JellyfinDiscovered>) {
                if (isFinishing || isDestroyed) return
                discovered = servers
                updateDiscoveryUi()
                refreshServerList()
            }

            override fun onFinished(servers: List<JellyfinDiscovered>, message: String) {
                if (isFinishing || isDestroyed) return
                discovered = servers
                discoveryScanning = false
                discoveryMessage = if (servers.isNotEmpty()) discoverySummary(servers) else message
                updateDiscoveryUi()
                refreshServerList()
            }
        })
    }

    private fun discoverySummary(servers: List<JellyfinDiscovered>): String {
        val savedUrls = profiles.map { it.serverUrl.lowercase() }.toSet()
        val savedFound = servers.count { it.url.lowercase() in savedUrls }
        val newFound = servers.size - savedFound
        return when {
            savedFound > 0 && newFound > 0 -> "发现 ${servers.size} 台服务器 · $savedFound 台已保存"
            savedFound > 0 -> "发现 ${servers.size} 台服务器，均已保存"
            else -> "发现 ${servers.size} 台服务器"
        }
    }

    private fun updateDiscoveryUi() {
        jfDiscoveryProgress.visibility = if (discoveryScanning) View.VISIBLE else View.GONE
        jfDiscoveryHint.text = when {
            discoveryScanning && discovered.isEmpty() -> "正在搜索局域网服务器…"
            discoveryScanning -> "正在搜索更多服务器…"
            discoveryMessage.isNotBlank() -> discoveryMessage
            else -> "点“刷新”重新搜索"
        }
    }

    private fun refreshServerList() {
        val savedUrls = profiles.map { it.serverUrl.lowercase() }.toSet()
        val unsaved = discovered.filter { it.url.lowercase() !in savedUrls }
        jfServerCount.text = buildString {
            append("已保存 ${profiles.size} 台")
            if (unsaved.isNotEmpty()) append(" · 发现 ${unsaved.size}")
        }
        btnJfForget.visibility = if (profiles.isNotEmpty()) View.VISIBLE else View.GONE
        jfServerList.removeAllViews()

        jfServerList.addView(sectionHeader("已保存"))
        if (profiles.isEmpty()) {
            jfServerList.addView(placeholderRow("还没有保存的服务器"))
        } else {
            for (profile in profiles) jfServerList.addView(buildSavedServerRow(profile))
        }

        jfServerList.addView(sectionHeader("附近设备"))
        if (unsaved.isEmpty()) {
            jfServerList.addView(
                placeholderRow(
                    if (discoveryScanning) "正在搜索…"
                    else "没有发现服务器\n可以直接输入地址"
                )
            )
        } else {
            for (server in unsaved) jfServerList.addView(buildDiscoveredServerRow(server))
        }
        jfServerList.addView(
            placeholderRow("长按可移除\n登录令牌加密保存在本机").apply {
                setPadding(dp(4), dp(14), dp(4), dp(4))
                textSize = 11f
            }
        )
    }

    private fun sectionHeader(text: String): TextView = TextView(this).apply {
        this.text = text
        textSize = 11f
        setTextColor(color(R.color.text_dim))
        letterSpacing = 0.06f
        setPadding(dp(4), dp(8), dp(4), dp(6))
    }

    private fun placeholderRow(text: String): TextView = TextView(this).apply {
        this.text = text
        textSize = 12f
        setTextColor(color(R.color.text_dim))
        setLineSpacing(0f, 1.25f)
        setPadding(dp(10), dp(10), dp(10), dp(10))
    }

    private fun buildSavedServerRow(profile: JellyfinServerProfile): View {
        val isConnecting = connectingServerUrl.equals(profile.serverUrl, ignoreCase = true)
        val outer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, 0, dp(8))
        }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = ContextCompat.getDrawable(this@JellyfinBrowserActivity, R.drawable.bg_smb_row)
            setPadding(dp(12), dp(11), dp(10), dp(11))
            isClickable = true
            isFocusable = true
        }
        val iconBox = FrameLayout(this).apply { setBackgroundResource(R.drawable.bg_smb_icon) }
        if (isConnecting) {
            iconBox.addView(smallProgress(), FrameLayout.LayoutParams(dp(20), dp(20), Gravity.CENTER))
        } else {
            iconBox.addView(
                ImageView(this).apply {
                    setImageResource(R.drawable.ic_jellyfin_24)
                    imageTintList = ColorStateList.valueOf(color(R.color.accent))
                },
                FrameLayout.LayoutParams(dp(20), dp(20), Gravity.CENTER)
            )
        }
        row.addView(iconBox, LinearLayout.LayoutParams(dp(38), dp(38)))
        val textCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val title = TextView(this).apply {
            text = profile.serverName.ifBlank { profile.serverUrl }
            textSize = 14.5f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(color(if (isConnecting) R.color.accent else R.color.text))
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        val subtitle = TextView(this).apply {
            text = if (isConnecting) "正在连接…" else "${profile.userName.ifBlank { "用户" }} · ${profile.serverUrl}"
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
        row.contentDescription = "${profile.serverName.ifBlank { profile.serverUrl }}，${profile.userName}"
        row.setOnClickListener {
            if (loading) {
                toast("正在加载…")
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

    private fun buildDiscoveredServerRow(server: JellyfinDiscovered): View {
        val outer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, 0, dp(8))
        }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = ContextCompat.getDrawable(this@JellyfinBrowserActivity, R.drawable.bg_smb_row)
            setPadding(dp(12), dp(11), dp(10), dp(11))
            isClickable = true
            isFocusable = true
        }
        val iconBox = FrameLayout(this).apply { setBackgroundResource(R.drawable.bg_smb_icon) }
        iconBox.addView(
            ImageView(this).apply {
                setImageResource(R.drawable.ic_jellyfin_24)
                imageTintList = ColorStateList.valueOf(color(R.color.accent))
            },
            FrameLayout.LayoutParams(dp(20), dp(20), Gravity.CENTER)
        )
        row.addView(iconBox, LinearLayout.LayoutParams(dp(38), dp(38)))
        val textCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val title = TextView(this).apply {
            text = server.name
            textSize = 14.5f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(color(R.color.text))
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        val subtitle = TextView(this).apply {
            text = "${server.url} · 局域网"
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
            openLoginDialog(LoginForm(server = server.url, title = "登录 ${server.name}"))
        }
        outer.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        return outer
    }

    private fun confirmRemoveProfile(profile: JellyfinServerProfile) {
        AlertDialog.Builder(this)
            .setTitle("移除服务器")
            .setMessage("移除 ${profile.serverName.ifBlank { profile.serverUrl }}？保存的登录令牌也会删除。")
            .setPositiveButton("移除") { _, _ ->
                JellyfinServerStore.remove(applicationContext, profile.serverUrl)
                profiles = JellyfinServerStore.profiles(applicationContext)
                if (currentProfile?.serverUrl.equals(profile.serverUrl, ignoreCase = true)) {
                    currentProfile = null
                    currentToken = null
                    navStack.clear()
                    rows = emptyList()
                    rootResume = emptyList()
                    rootViews = emptyList()
                    currentIsRoot = false
                    adapter?.notifyDataSetChanged()
                    wallAdapter?.submit(emptyList())
                    wallAdapter?.notifyDataSetChanged()
                    if (!twoPane) showServerPanel()
                    showEmptyBox(R.drawable.ic_jellyfin_24, "选择 Jellyfin 服务器", "选择已保存或发现的服务器，或点“添加”登录")
                    updateHeader("未连接", "选择服务器浏览媒体库")
                    updateNavUi()
                }
                refreshServerList()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun confirmClearAll() {
        if (profiles.isEmpty()) return
        AlertDialog.Builder(this)
            .setTitle("清空已保存的服务器")
            .setMessage("清空全部 Jellyfin 服务器和登录令牌？不会影响服务器上的媒体。")
            .setPositiveButton("清空") { _, _ ->
                JellyfinServerStore.clearAll(applicationContext)
                profiles = emptyList()
                currentProfile = null
                currentToken = null
                navStack.clear()
                rows = emptyList()
                rootResume = emptyList()
                rootViews = emptyList()
                currentIsRoot = false
                adapter?.notifyDataSetChanged()
                wallAdapter?.submit(emptyList())
                wallAdapter?.notifyDataSetChanged()
                refreshServerList()
                showEmptyBox(R.drawable.ic_jellyfin_24, "选择 Jellyfin 服务器", "选择已保存或发现的服务器，或点“添加”登录")
                updateHeader("未连接", "选择服务器浏览媒体库")
                updateNavUi()
                if (!twoPane) showServerPanel()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    // ------------------------------------------------------------ connection & browsing

    private fun showServerPanel() {
        if (twoPane) {
            jfServerPanel.visibility = View.VISIBLE
            jfFilePanel.visibility = View.VISIBLE
        } else {
            jfServerPanel.visibility = View.VISIBLE
            jfFilePanel.visibility = View.GONE
            btnJfServers.visibility = View.GONE
        }
    }

    private fun showContentPanel() {
        if (twoPane) {
            jfServerPanel.visibility = View.VISIBLE
            jfFilePanel.visibility = View.VISIBLE
            btnJfServers.visibility = View.GONE
        } else {
            jfServerPanel.visibility = View.GONE
            jfFilePanel.visibility = View.VISIBLE
            btnJfServers.visibility = View.VISIBLE
        }
    }

    private fun connectSavedProfile(profile: JellyfinServerProfile) {
        val token = JellyfinServerStore.token(applicationContext, profile.serverUrl)
        if (token.isNullOrBlank()) {
            openLoginDialog(
                LoginForm(
                    server = profile.serverUrl,
                    user = profile.userName,
                    title = "重新登录 ${profile.serverName.ifBlank { profile.serverUrl }}",
                    initialError = "登录已失效，请重新登录。",
                )
            )
            return
        }
        loadRoot(profile, token)
    }

    private fun loadRoot(profile: JellyfinServerProfile, token: String) {
        if (loading) return
        loading = true
        connectingServerUrl = profile.serverUrl
        preparingItemId = null
        val seq = ++loadSeq
        hideError()
        jfFileProgress.visibility = View.VISIBLE
        hideContentViews()
        updateHeader(
            profile.serverName.ifBlank { profile.serverUrl },
            "正在连接 · ${profile.userName.ifBlank { "用户" }} · ${profile.serverUrl}"
        )
        refreshServerList()
        Thread({
            val result = runCatching {
                val views = JellyfinClient.fetchViews(profile.serverUrl, token, profile.userId)
                val resume = runCatching {
                    JellyfinClient.fetchResume(profile.serverUrl, token, profile.userId)
                }.getOrDefault(emptyList())
                views to resume
            }
            main.post {
                if (isFinishing || isDestroyed || seq != loadSeq) return@post
                loading = false
                connectingServerUrl = null
                jfFileProgress.visibility = View.INVISIBLE
                refreshServerList()
                val failure = result.exceptionOrNull()
                if (failure != null) {
                    if (currentProfile?.serverUrl == profile.serverUrl) {
                        updateHeader(
                            profile.serverName.ifBlank { profile.serverUrl },
                            "${profile.userName.ifBlank { "用户" }} · ${profile.serverUrl}"
                        )
                    } else {
                        updateHeader("连接失败", profile.serverUrl)
                    }
                    handleBrowseError("无法连接 Jellyfin", failure, profile) {
                        loadRoot(profile, token)
                    }
                    return@post
                }
                currentProfile = profile
                currentToken = token
                runCatching { JellyfinServerStore.touch(applicationContext, profile.serverUrl) }
                navStack.clear()
                navStack.add(NavNode(null, "首页", "Root"))
                val (views, resume) = result.getOrThrow()
                val out = ArrayList<Row>()
                if (resume.isNotEmpty()) {
                    out.add(Row.Header("继续观看"))
                    resume.forEach { out.add(Row.Item(it)) }
                }
                out.add(Row.Header("媒体库"))
                views.forEach { out.add(Row.Item(it)) }
                currentIsRoot = true
                rootResume = resume
                rootViews = views
                rows = out
                if (!twoPane) showContentPanel()
                updateHeader(
                    profile.serverName.ifBlank { profile.serverUrl },
                    "${profile.userName.ifBlank { "用户" }} · ${profile.serverUrl}"
                )
                renderRows(
                    if (out.any { it is Row.Item }) null else Triple(
                        R.drawable.ic_jellyfin_24,
                        "媒体库为空",
                        "这个账号下还没有可见的媒体库。"
                    )
                )
                updateNavUi()
            }
        }, "jellyfin-root").start()
    }

    private fun openFolder(item: JellyfinItem) {
        if (loading) return
        val profile = currentProfile ?: return
        val token = currentToken ?: return
        val node = when {
            item.type.equals("Series", true) -> NavNode(item.id, item.name, item.type, seriesId = item.id)
            item.type.equals("Season", true) -> NavNode(item.id, item.name, item.type, seriesId = item.seriesId)
            else -> NavNode(item.id, item.name, item.type, seriesId = item.seriesId)
        }
        navStack.add(node)
        if (!twoPane) showContentPanel()
        loadNode(profile, token, node)
    }

    private fun reloadCurrentNav() {
        val profile = currentProfile ?: return
        val token = currentToken ?: return
        val node = navStack.lastOrNull() ?: return
        if (node.type == "Root" || node.id == null) {
            loadRoot(profile, token)
        } else {
            loadNode(profile, token, node)
        }
    }

    private fun loadNode(profile: JellyfinServerProfile, token: String, node: NavNode) {
        if (loading) return
        val parentNode = navStack.getOrNull(navStack.size - 2)
        val seriesId = node.seriesId.ifBlank {
            if (parentNode?.type.equals("Series", true)) parentNode?.id.orEmpty() else ""
        }
        loading = true
        preparingItemId = null
        val seq = ++loadSeq
        hideError()
        jfFileProgress.visibility = View.VISIBLE
        hideContentViews()
        updateNavUi()
        Thread({
            val result = runCatching {
                JellyfinClient.fetchChildren(
                    profile.serverUrl, token, profile.userId,
                    node.id.orEmpty(), node.type, seriesId,
                )
            }
            main.post {
                if (isFinishing || isDestroyed || seq != loadSeq) return@post
                loading = false
                jfFileProgress.visibility = View.INVISIBLE
                val failure = result.exceptionOrNull()
                if (failure != null) {
                    handleBrowseError("无法读取此目录", failure, profile) {
                        loadNode(profile, token, node)
                    }
                    updateNavUi()
                    return@post
                }
                val items = result.getOrThrow()
                currentIsRoot = false
                rootResume = emptyList()
                rootViews = emptyList()
                rows = items.map { Row.Item(it) }
                renderRows(
                    if (items.isEmpty()) Triple(
                        R.drawable.ic_folder_open_24,
                        "这里还没有内容",
                        "这个目录是空的。"
                    ) else null
                )
                updateNavUi()
            }
        }, "jellyfin-list").start()
    }

    private fun updateHeader(title: String, subtitle: String) {
        jfServerTitle.text = title
        jfServerSubtitle.text = subtitle
        btnJfChangeCreds.visibility = if (currentProfile != null) View.VISIBLE else View.GONE
    }

    private fun updateNavUi() {
        val node = navStack.lastOrNull()
        val path = if (navStack.isEmpty()) "jellyfin://" else navStack.joinToString(" / ") { it.title }
        jfPathText.text = path
        // Root is always stack[0]; show parent whenever not on root.
        btnJfParent.visibility = if (navStack.size > 1) View.VISIBLE else View.GONE
        val items = rows.filterIsInstance<Row.Item>().map { it.item }
        val folders = items.count { it.isFolder }
        val media = items.count { it.isPlayable }
        jfFileCount.text = when {
            loading -> "正在加载…"
            items.isEmpty() -> ""
            else -> buildString {
                if (folders > 0) append("$folders 个目录")
                if (folders > 0 && media > 0) append(" · ")
                if (media > 0) append("$media 个媒体")
                if (folders == 0 && media == 0) append("${items.size} 项")
            }
        }
        if (node == null) {
            jfFileCount.text = ""
        }
        updateViewModeButton()
    }

    private fun renderRows(emptyState: Triple<Int, String, String>?) {
        val items = wallItems()
        wallAdapter?.submit(items)
        adapter?.notifyDataSetChanged()
        wallAdapter?.notifyDataSetChanged()
        if (emptyState != null) {
            showEmptyBox(emptyState.first, emptyState.second, emptyState.third)
            return
        }
        jfEmptyBox.visibility = View.GONE
        jfErrorBox.visibility = View.GONE
        val canWall = if (currentIsRoot) {
            rootResume.isNotEmpty() || rootViews.isNotEmpty()
        } else {
            items.isNotEmpty() && wallCapable(items)
        }
        if (wallMode && canWall) {
            jfFileList.visibility = View.GONE
            if (currentIsRoot) {
                jfPosterGrid.visibility = View.GONE
                buildHomeWall(preserveScroll = false)
                jfHomeScroll.visibility = View.VISIBLE
            } else {
                jfHomeScroll.visibility = View.GONE
                updateWallGridColumns()
                jfPosterGrid.visibility = View.VISIBLE
            }
        } else {
            jfHomeScroll.visibility = View.GONE
            jfPosterGrid.visibility = View.GONE
            jfFileList.visibility = View.VISIBLE
        }
        updateViewModeButton()
    }

    private fun notifyContentChanged() {
        val items = wallItems()
        wallAdapter?.submit(items)
        adapter?.notifyDataSetChanged()
        wallAdapter?.notifyDataSetChanged()
        if (currentIsRoot && wallMode && jfHomeScroll.visibility == View.VISIBLE) {
            buildHomeWall(preserveScroll = true)
        }
    }

    private fun updateViewModeButton() {
        if (!::btnJfViewMode.isInitialized) return
        val items = wallItems()
        val canWall = if (currentIsRoot) {
            rootResume.isNotEmpty() || rootViews.isNotEmpty()
        } else {
            items.isNotEmpty() && wallCapable(items)
        }
        val show = canWall && !loading && jfErrorBox.visibility != View.VISIBLE && jfEmptyBox.visibility != View.VISIBLE
        btnJfViewMode.visibility = if (show) View.VISIBLE else View.GONE
        btnJfViewMode.text = if (wallMode) "列表" else "影视墙"
    }

    private fun hideContentViews() {
        jfFileList.visibility = View.GONE
        jfPosterGrid.visibility = View.GONE
        jfHomeScroll.visibility = View.GONE
        jfEmptyBox.visibility = View.GONE
        if (::btnJfViewMode.isInitialized) btnJfViewMode.visibility = View.GONE
    }

    private fun handleBrowseError(title: String, failure: Throwable, profile: JellyfinServerProfile, retry: () -> Unit) {
        val msg = JellyfinClient.friendlyError(failure)
        val isAuth = failure is JellyfinHttpException && failure.status == 401
        Log.w(TAG, "$title: $msg", failure)
        showErrorBox(
            title = title,
            message = msg,
            onRetry = retry,
            onLogin = if (isAuth) {
                {
                    openLoginDialog(
                        LoginForm(
                            server = profile.serverUrl,
                            user = profile.userName,
                            title = "重新登录 ${profile.serverName.ifBlank { profile.serverUrl }}",
                            initialError = "登录已失效，请重新输入密码。",
                        )
                    )
                }
            } else null,
        )
    }

    private fun preparePlayback(item: JellyfinItem) {
        val profile = currentProfile ?: return
        val token = currentToken ?: return
        if (preparingItemId != null) return
        preparingItemId = item.id
        hideError()
        jfFileProgress.visibility = View.VISIBLE
        jfFileCount.text = "正在准备播放…"
        notifyContentChanged()
        Thread({
            val result = runCatching {
                JellyfinClient.resolvePlayback(
                    serverUrl = profile.serverUrl,
                    token = token,
                    userId = profile.userId,
                    itemId = item.id,
                    item = item,
                )
            }
            main.post {
                if (isFinishing || isDestroyed) return@post
                preparingItemId = null
                jfFileProgress.visibility = View.INVISIBLE
                if (loadSeq > 0 && currentProfile?.serverUrl == profile.serverUrl) {
                    updateNavUi()
                } else {
                    jfFileCount.text = ""
                }
                notifyContentChanged()
                val failure = result.exceptionOrNull()
                if (failure != null) {
                    val isAuth = failure is JellyfinHttpException && failure.status == 401
                    showErrorBox(
                        title = "无法准备播放",
                        message = JellyfinClient.friendlyError(failure),
                        onRetry = { preparePlayback(item) },
                        onLogin = if (isAuth) {
                            {
                                openLoginDialog(
                                    LoginForm(
                                        server = profile.serverUrl,
                                        user = profile.userName,
                                        title = "重新登录 ${profile.serverName.ifBlank { profile.serverUrl }}",
                                        initialError = "登录已失效，请重新输入密码。",
                                    )
                                )
                            }
                        } else null,
                    )
                    return@post
                }
                val playback = result.getOrThrow()
                val direct = playback.isDirectPlay && !playback.isHls
                val data = Intent().apply {
                    putExtra(RESULT_URL, playback.url)
                    putExtra(RESULT_TITLE, playback.title)
                    putExtra(RESULT_DIRECT, direct)
                    putExtra(RESULT_HLS, playback.isHls)
                    putExtra(RESULT_START_MS, playback.startPositionMs)
                    putExtra(RESULT_SERVER_URL, profile.serverUrl)
                }
                setResult(RESULT_OK, data)
                finish()
            }
        }, "jellyfin-playback").start()
    }

    private fun showErrorBox(
        title: String,
        message: String,
        onRetry: (() -> Unit)? = null,
        onLogin: (() -> Unit)? = null,
    ) {
        errorRetryAction = onRetry
        errorLoginAction = onLogin
        jfErrorTitle.text = title
        jfErrorMessage.text = message
        btnJfErrorRetry.visibility = if (onRetry != null) View.VISIBLE else View.GONE
        btnJfErrorCreds.visibility = if (onLogin != null) View.VISIBLE else View.GONE
        btnJfErrorCreds.text = "重新登录"
        if (onLogin != null) btnJfChangeCreds.visibility = View.GONE
        jfErrorBox.visibility = View.VISIBLE
        jfFileList.visibility = View.GONE
        jfPosterGrid.visibility = View.GONE
        jfHomeScroll.visibility = View.GONE
        jfEmptyBox.visibility = View.GONE
        if (::btnJfViewMode.isInitialized) btnJfViewMode.visibility = View.GONE
        jfFileCount.text = ""
    }

    private fun hideError() {
        jfErrorBox.visibility = View.GONE
        errorRetryAction = null
        errorLoginAction = null
        btnJfChangeCreds.visibility = if (currentProfile != null) View.VISIBLE else View.GONE
    }

    private fun showEmptyBox(iconRes: Int, title: String, desc: String) {
        jfEmptyIcon.setImageResource(iconRes)
        jfEmptyTitle.text = title
        jfEmptyDesc.text = desc
        jfFileList.visibility = View.GONE
        jfPosterGrid.visibility = View.GONE
        jfHomeScroll.visibility = View.GONE
        jfErrorBox.visibility = View.GONE
        jfEmptyBox.visibility = View.VISIBLE
        if (::btnJfViewMode.isInitialized) btnJfViewMode.visibility = View.GONE
    }

    // ------------------------------------------------------------ poster wall

    private fun isAudioLike(item: JellyfinItem): Boolean =
        item.type.equals("Audio", true) || item.type.equals("AudioBook", true)

    private fun wallCapable(items: List<JellyfinItem>): Boolean = items.any { !isAudioLike(it) }

    private fun wallItems(): List<JellyfinItem> =
        rows.asSequence().filterIsInstance<Row.Item>().map { it.item }.toList()

    private fun wallColumns(): Int {
        val cfg = resources.configuration
        val widthDp = cfg.screenWidthDp.coerceAtLeast(320)
        return if (cfg.smallestScreenWidthDp >= 600) {
            (widthDp / 160).coerceIn(4, 8)
        } else {
            (widthDp / 115).coerceIn(2, 7)
        }
    }

    private fun homeLibraryColumns(): Int {
        val cfg = resources.configuration
        val widthDp = cfg.screenWidthDp.coerceAtLeast(320)
        return if (cfg.smallestScreenWidthDp >= 600) {
            (widthDp / 220).coerceIn(3, 6)
        } else if (widthDp >= 600) {
            4
        } else {
            2
        }
    }

    private fun updateWallGridColumns() {
        if (!::jfPosterGrid.isInitialized) return
        val cols = wallColumns()
        if (jfPosterGrid.numColumns != cols) jfPosterGrid.numColumns = cols
    }

    private fun buildHomeWall(preserveScroll: Boolean = false) {
        val profile = currentProfile ?: return
        val token = currentToken ?: return
        val scrollY = if (preserveScroll && jfHomeScroll.visibility == View.VISIBLE) jfHomeScroll.scrollY else 0
        jfHomeContent.removeAllViews()
        if (rootResume.isNotEmpty()) {
            jfHomeContent.addView(homeSectionHeader("继续观看", "${rootResume.size} 项"))
            val strip = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(dp(2), dp(2), dp(2), dp(2))
            }
            for (item in rootResume) {
                val card = buildPosterCard(item, profile, token, badge = "续看")
                card.setOnClickListener { onJellyfinItemClick(item) }
                strip.addView(
                    card,
                    LinearLayout.LayoutParams(dp(116), ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        marginEnd = dp(10)
                    }
                )
            }
            val stripScroll = HorizontalScrollView(this).apply {
                isHorizontalScrollBarEnabled = false
                clipToPadding = false
                addView(
                    strip,
                    ViewGroup.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                )
            }
            jfHomeContent.addView(
                stripScroll,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            )
        }
        if (rootViews.isNotEmpty()) {
            jfHomeContent.addView(homeSectionHeader("媒体库", "${rootViews.size} 个"))
            val cols = homeLibraryColumns()
            var row: LinearLayout? = null
            var rowCount = 0
            for ((idx, item) in rootViews.withIndex()) {
                if (idx % cols == 0) {
                    row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
                    jfHomeContent.addView(
                        row,
                        LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                    )
                    rowCount = 0
                }
                val card = buildPosterCard(
                    item, profile, token,
                    badge = if (item.type.equals("CollectionFolder", true) ||
                        item.type.equals("Folder", true) ||
                        item.type.equals("BoxSet", true)
                    ) "片库" else null,
                )
                card.setOnClickListener { onJellyfinItemClick(item) }
                row!!.addView(
                    card,
                    LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                        marginEnd = if ((idx % cols) == cols - 1) 0 else dp(10)
                        bottomMargin = dp(14)
                    }
                )
                rowCount++
                val endOfRow = (idx + 1) % cols == 0 || idx == rootViews.lastIndex
                if (endOfRow) {
                    val fill = cols - rowCount
                    for (i in 0 until fill) {
                        row!!.addView(
                            View(this),
                            LinearLayout.LayoutParams(0, 1, 1f).apply {
                                marginEnd = if (i == fill - 1) 0 else dp(10)
                            }
                        )
                    }
                }
            }
        }
        if (scrollY > 0) {
            jfHomeScroll.post { jfHomeScroll.scrollTo(0, scrollY) }
        }
    }

    private fun homeSectionHeader(title: String, count: String): View {
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), dp(12), dp(4), dp(8))
            addView(TextView(this@JellyfinBrowserActivity).apply {
                text = title
                textSize = 15f
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(color(R.color.text))
            })
            addView(TextView(this@JellyfinBrowserActivity).apply {
                text = count
                textSize = 11.5f
                setTextColor(color(R.color.text_dim))
                setPadding(dp(8), 0, 0, 0)
            })
        }
    }

    private fun buildPosterCard(
        item: JellyfinItem,
        profile: JellyfinServerProfile,
        token: String,
        badge: String? = null,
    ): View {
        val isPreparing = preparingItemId == item.id
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            isClickable = true
            isFocusable = true
            contentDescription = item.name
            applyPressRipple(this)
        }
        val poster = PosterFrame(this)
        val fallback = FrameLayout(this).apply { background = posterFallback(item) }
        val fallbackIcon = ImageView(this).apply {
            setImageResource(
                when {
                    item.isFolder -> R.drawable.ic_folder_open_24
                    item.isPlayable -> R.drawable.ic_play_24
                    else -> R.drawable.ic_jellyfin_24
                }
            )
            imageTintList = ColorStateList.valueOf(Color.argb(210, 255, 255, 255))
            alpha = 0.78f
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        fallback.addView(fallbackIcon, FrameLayout.LayoutParams(dp(34), dp(34), Gravity.CENTER))
        poster.addView(fallback, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        val posterImage = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            contentDescription = "${item.name} 海报"
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, dp(12).toFloat())
                }
            }
            clipToOutline = true
        }
        poster.addView(posterImage, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        val ref = item.posterRef()
        if (ref != null) {
            val url = JellyfinClient.imageUrl(profile.serverUrl, ref, maxWidth = 384, quality = 85)
            posterLoader.load(posterImage, url, token, 384)
        }

        if (!badge.isNullOrBlank()) {
            val badgeView = TextView(this).apply {
                text = badge
                textSize = 9.5f
                setTextColor(Color.WHITE)
                setPadding(dp(6), dp(2), dp(6), dp(2))
                background = GradientDrawable().apply {
                    cornerRadius = dp(6).toFloat()
                    setColor(0xB30B0F16.toInt())
                }
            }
            poster.addView(
                badgeView,
                FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.START).apply {
                    marginStart = dp(6)
                    topMargin = dp(6)
                }
            )
        }
        if (isPreparing) {
            val spinner = ProgressBar(this).apply {
                isIndeterminate = true
                indeterminateTintList = ColorStateList.valueOf(Color.WHITE)
            }
            poster.addView(spinner, FrameLayout.LayoutParams(dp(28), dp(28), Gravity.CENTER))
        }
        val pct = item.playedPercentage
        if (pct > 0.5 && pct < 98.0 && item.durationMs > 0) {
            val track = FrameLayout(this).apply { setBackgroundColor(0x66000000) }
            val bar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
                max = 1000
                progress = (pct * 10.0).toInt().coerceIn(0, 1000)
                progressTintList = ColorStateList.valueOf(color(R.color.accent))
                progressBackgroundTintList = ColorStateList.valueOf(Color.TRANSPARENT)
            }
            track.addView(bar, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(4)))
            poster.addView(
                track,
                FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(4), Gravity.BOTTOM)
            )
        }
        root.addView(poster, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        root.addView(TextView(this).apply {
            text = item.name
            textSize = 12.5f
            setTextColor(color(if (isPreparing) R.color.accent else R.color.text))
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            setLineSpacing(0f, 1.05f)
            setPadding(dp(1), dp(6), dp(1), 0)
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        root.addView(TextView(this).apply {
            text = wallSubtitle(item, isPreparing)
            textSize = 10.5f
            setTextColor(color(if (isPreparing) R.color.accent else R.color.text_dim))
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(1), dp(2), dp(1), 0)
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        return root
    }

    private fun wallSubtitle(item: JellyfinItem, preparing: Boolean): String {
        if (preparing) return "正在准备播放…"
        val hasProgress = item.playedPercentage > 0.5 && item.playedPercentage < 98.0 && item.positionMs > 0
        if (item.type.equals("Episode", true)) {
            val ep = if (item.parentIndexNumber > 0 || item.indexNumber > 0) {
                "S%02dE%02d".format(item.parentIndexNumber, item.indexNumber)
            } else {
                "剧集"
            }
            return when {
                hasProgress -> "$ep · 看到 ${formatTime(item.positionMs)}"
                item.durationMs > 0 -> "$ep · ${formatTime(item.durationMs)}"
                else -> ep
            }
        }
        if (hasProgress) return "看到 ${formatTime(item.positionMs)}"
        return when {
            item.type.equals("Movie", true) -> if (item.productionYear > 0) "电影 · ${item.productionYear}" else "电影"
            item.type.equals("Video", true) -> "电影"
            item.type.equals("Series", true) -> "剧集"
            item.type.equals("Season", true) -> item.seriesName.ifBlank { "季" }
            item.type.equals("CollectionFolder", true) -> "媒体库"
            item.type.equals("Folder", true) -> "文件夹"
            item.type.equals("BoxSet", true) -> "合集"
            else -> item.type.ifBlank { "媒体" }
        }
    }

    private fun posterFallback(item: JellyfinItem): Drawable {
        val palettes = arrayOf(
            intArrayOf(0xFF1D3B5C.toInt(), 0xFF0E1B2E.toInt()),
            intArrayOf(0xFF2B3A5B.toInt(), 0xFF141A2C.toInt()),
            intArrayOf(0xFF3B2B4D.toInt(), 0xFF181224.toInt()),
            intArrayOf(0xFF1E4744.toInt(), 0xFF0C2221.toInt()),
            intArrayOf(0xFF4A3327.toInt(), 0xFF21160F.toInt()),
            intArrayOf(0xFF253B34.toInt(), 0xFF101B18.toInt()),
        )
        val pair = palettes[((item.id.hashCode() * 31) and 0x7fffffff) % palettes.size]
        return GradientDrawable(GradientDrawable.Orientation.TL_BR, pair).apply {
            cornerRadius = dp(12).toFloat()
            setStroke(dp(1), 0x22FFFFFF)
        }
    }

    private fun applyPressRipple(view: View) {
        val out = TypedValue()
        if (theme.resolveAttribute(android.R.attr.selectableItemBackground, out, true) && out.resourceId != 0) {
            keyedContextDrawable(out.resourceId)?.let { view.foreground = it }
        }
    }

    private fun keyedContextDrawable(resId: Int): Drawable? = try {
        ContextCompat.getDrawable(this, resId)
    } catch (_: Throwable) {
        null
    }

    private inner class PosterFrame(context: Context) : FrameLayout(context) {
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val w = MeasureSpec.getSize(widthMeasureSpec)
            if (w > 0 && MeasureSpec.getMode(widthMeasureSpec) != MeasureSpec.UNSPECIFIED) {
                val h = (w * 1.5f).toInt().coerceAtLeast(1)
                super.onMeasure(
                    MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY),
                    MeasureSpec.makeMeasureSpec(h, MeasureSpec.EXACTLY),
                )
            } else {
                super.onMeasure(widthMeasureSpec, heightMeasureSpec)
            }
        }
    }

    private inner class JfWallAdapter : BaseAdapter() {
        var items: List<JellyfinItem> = emptyList()
            private set

        fun submit(newItems: List<JellyfinItem>) {
            items = newItems
        }

        override fun getCount(): Int = items.size
        override fun getItem(position: Int): Any = items[position]
        override fun getItemId(position: Int): Long = items[position].id.hashCode().toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
            val item = items[position]
            val profile = currentProfile
            val token = currentToken
            if (profile == null || token == null) return View(this@JellyfinBrowserActivity)
            val card = buildPosterCard(item, profile, token)
            card.layoutParams = AbsListView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
            card.setOnClickListener { onJellyfinItemClick(item) }
            return card
        }
    }

    // ------------------------------------------------------------ list adapter

    private inner class JfAdapter : BaseAdapter() {
        override fun getCount(): Int = rows.size
        override fun getItem(position: Int): Any = rows[position]
        override fun getItemId(position: Int): Long = position.toLong()
        override fun getViewTypeCount(): Int = 2
        override fun getItemViewType(position: Int): Int = if (rows[position] is Row.Header) 0 else 1
        override fun areAllItemsEnabled(): Boolean = false
        override fun isEnabled(position: Int): Boolean = rows[position] is Row.Item

        override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
            return when (val row = rows[position]) {
                is Row.Header -> TextView(this@JellyfinBrowserActivity).apply {
                    text = row.text
                    textSize = 11f
                    setTextColor(color(R.color.text_dim))
                    letterSpacing = 0.06f
                    setPadding(dp(4), dp(12), dp(4), dp(6))
                }
                is Row.Item -> buildItemRow(convertView, row.item)
            }
        }

        private fun buildItemRow(convertView: View?, item: JellyfinItem): View {
            val root = (convertView as? LinearLayout) ?: LinearLayout(this@JellyfinBrowserActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = ContextCompat.getDrawable(this@JellyfinBrowserActivity, R.drawable.bg_smb_row)
                setPadding(dp(12), dp(11), dp(10), dp(11))
                layoutParams = android.widget.AbsListView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                )
            }
            root.removeAllViews()
            val isPreparing = preparingItemId == item.id
            val iconBox = FrameLayout(this@JellyfinBrowserActivity).apply {
                setBackgroundResource(R.drawable.bg_smb_icon)
            }
            if (isPreparing) {
                iconBox.addView(smallProgress(), FrameLayout.LayoutParams(dp(20), dp(20), Gravity.CENTER))
            } else {
                iconBox.addView(
                    ImageView(this@JellyfinBrowserActivity).apply {
                        setImageResource(
                            when {
                                item.isFolder -> R.drawable.ic_folder_open_24
                                item.isPlayable -> R.drawable.ic_play_24
                                else -> R.drawable.ic_jellyfin_24
                            }
                        )
                        imageTintList = ColorStateList.valueOf(
                            color(if (item.isPlayable) R.color.accent else R.color.text_dim)
                        )
                    },
                    FrameLayout.LayoutParams(dp(20), dp(20), Gravity.CENTER)
                )
            }
            root.addView(iconBox, LinearLayout.LayoutParams(dp(38), dp(38)))
            val textCol = LinearLayout(this@JellyfinBrowserActivity).apply { orientation = LinearLayout.VERTICAL }
            val title = TextView(this@JellyfinBrowserActivity).apply {
                text = if (item.type.equals("Episode", true) && item.seriesName.isNotBlank()) {
                    val ep = if (item.indexNumber > 0) " S%02dE%02d".format(item.parentIndexNumber, item.indexNumber) else ""
                    "${item.name}$ep"
                } else item.name
                textSize = 14.5f
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(color(if (isPreparing) R.color.accent else R.color.text))
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            val subtitle = TextView(this@JellyfinBrowserActivity).apply {
                text = if (isPreparing) "正在获取播放地址…" else item.subtitle(::formatTime)
                textSize = 12f
                setTextColor(color(if (isPreparing) R.color.accent else R.color.text_dim))
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setPadding(0, dp(2), 0, 0)
            }
            textCol.addView(title)
            textCol.addView(subtitle)
            root.addView(textCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(10)
            })
            root.addView(
                ImageView(this@JellyfinBrowserActivity).apply {
                    setImageResource(R.drawable.ic_chevron_right_24)
                    imageTintList = ColorStateList.valueOf(color(R.color.text_dim))
                },
                LinearLayout.LayoutParams(dp(18), dp(18)).apply { marginStart = dp(4) }
            )
            return root
        }
    }

    // ------------------------------------------------------------ login dialog

    private fun openLoginDialog(form: LoginForm) {
        connectDialog?.let {
            it.setOnDismissListener(null)
            it.dismiss()
        }
        dialogSeq++
        val seq = dialogSeq

        val dialog = Dialog(this)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        val scroll = layoutInflater.inflate(R.layout.dialog_jellyfin_connect, null) as ScrollView
        scroll.importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
        dialog.setContentView(scroll)
        dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        dialog.setCancelable(true)
        dialog.setCanceledOnTouchOutside(true)

        val titleView = scroll.findViewById<TextView>(R.id.jfDialogTitle)
        val errorBox = scroll.findViewById<View>(R.id.jfDialogErrorBox)
        val errorText = scroll.findViewById<TextView>(R.id.jfDialogError)
        val serverInput = scroll.findViewById<EditText>(R.id.jfDialogServer)
        val userInput = scroll.findViewById<EditText>(R.id.jfDialogUser)
        val passInput = scroll.findViewById<EditText>(R.id.jfDialogPass)
        val btnTogglePass = scroll.findViewById<TextView>(R.id.btnJfTogglePass)
        val btnQuick = scroll.findViewById<TextView>(R.id.btnJfQuickConnect)
        val quickGroup = scroll.findViewById<View>(R.id.jfQuickGroup)
        val quickCode = scroll.findViewById<TextView>(R.id.jfQuickCode)
        val quickHint = scroll.findViewById<TextView>(R.id.jfQuickHint)
        val progressRow = scroll.findViewById<View>(R.id.jfDialogProgressRow)
        val progressText = scroll.findViewById<TextView>(R.id.jfDialogProgressText)
        val btnCancel = scroll.findViewById<TextView>(R.id.btnJfDialogCancel)
        val btnConnect = scroll.findViewById<TextView>(R.id.btnJfDialogConnect)

        titleView.text = form.title
        serverInput.setText(form.server)
        userInput.setText(form.user)
        passInput.setText(form.password)
        if (form.initialError.isNullOrBlank()) {
            errorBox.visibility = View.GONE
        } else {
            errorBox.visibility = View.VISIBLE
            errorText.text = form.initialError
        }

        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        val dm = resources.displayMetrics
        val dialogWidth = min((dm.widthPixels * 0.92f).toInt(), dp(560))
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

        fun showDialogError(message: String?) {
            if (message.isNullOrBlank()) {
                errorBox.visibility = View.GONE
            } else {
                errorText.text = message
                errorBox.visibility = View.VISIBLE
            }
            resizeDialog?.invoke()
        }

        var busy = false
        var quickMode = false
        var quickToken = 0
        fun setBusy(value: Boolean, label: String = "正在登录…") {
            busy = value
            serverInput.isEnabled = !value
            userInput.isEnabled = !value
            passInput.isEnabled = !value
            btnTogglePass.isEnabled = !value
            btnQuick.isEnabled = !value
            btnQuick.alpha = if (value) 0.5f else 1f
            btnConnect.isEnabled = !value
            btnConnect.alpha = if (value) 0.55f else 1f
            btnConnect.text = if (value && !quickMode) "登录中…" else "登录"
            progressRow.visibility = if (value || quickMode) View.VISIBLE else View.GONE
            progressText.text = label
            resizeDialog?.invoke()
        }

        btnCancel.setOnClickListener { dialog.dismiss() }

        fun finishLogin(serverUrlRaw: String, auth: com.hymvp.player.net.JellyfinAuthResult, source: String) {
            val normalized = runCatching { JellyfinClient.normalizeServerUrl(serverUrlRaw) }.getOrDefault(serverUrlRaw)
            val stored = JellyfinServerStore.saveAfterLogin(
                context = applicationContext,
                serverUrl = normalized,
                serverId = auth.serverId,
                serverName = auth.serverName,
                userId = auth.userId,
                userName = auth.userName,
                accessToken = auth.accessToken,
            )
            val profile = JellyfinServerStore.find(applicationContext, normalized)
                ?: JellyfinServerProfile(
                    serverUrl = normalized,
                    serverId = auth.serverId,
                    serverName = auth.serverName,
                    userId = auth.userId,
                    userName = auth.userName,
                    lastUsedAt = System.currentTimeMillis(),
                )
            dialog.setOnDismissListener(null)
            if (connectDialog === dialog) connectDialog = null
            dialog.dismiss()
            profiles = JellyfinServerStore.profiles(applicationContext)
            refreshServerList()
            val note = when {
                !stored -> "登录成功，但访问令牌未能加密保存，仅本次运行有效"
                source == "quick" -> "快速连接登录成功"
                else -> null
            }
            if (note != null) toast(note)
            loadRoot(profile, auth.accessToken)
        }

        btnConnect.setOnClickListener {
            if (busy) return@setOnClickListener
            val normalized = try {
                JellyfinClient.normalizeServerUrl(serverInput.text.toString())
            } catch (e: IllegalArgumentException) {
                showDialogError(e.message ?: "服务器地址格式不正确")
                serverInput.requestFocus()
                return@setOnClickListener
            }
            val user = userInput.text.toString().trim()
            val pass = passInput.text.toString()
            if (user.isBlank()) {
                showDialogError("请输入 Jellyfin 用户名")
                userInput.requestFocus()
                return@setOnClickListener
            }
            serverInput.setText(normalized)
            showDialogError(null)
            setBusy(true, "正在登录…")
            Thread({
                val result = runCatching {
                    val auth = JellyfinClient.loginWithPassword(normalized, user, pass)
                    Triple(normalized, auth, pass)
                }
                main.post {
                    if (isFinishing || isDestroyed || seq != dialogSeq || !dialog.isShowing) return@post
                    val failure = result.exceptionOrNull()
                    if (failure != null) {
                        setBusy(false)
                        val authFailure = failure is JellyfinHttpException && failure.status == 401
                        showDialogError(
                            if (authFailure) "用户名或密码错误，请重新输入密码"
                            else JellyfinClient.friendlyError(failure)
                        )
                        if (authFailure) {
                            passInput.setText("")
                            passInput.requestFocus()
                        }
                        return@post
                    }
                    val (url, auth, _) = result.getOrThrow()
                    finishLogin(url, auth, "password")
                }
            }, "jellyfin-login").start()
        }

        fun scheduleQuickPoll(token: Int, server: String, secret: String, startedAt: Long) {
            val runnable = object : Runnable {
                override fun run() {
                    val self = this
                    if (isFinishing || isDestroyed || seq != dialogSeq || token != quickToken || !dialog.isShowing || !quickMode) return
                    if (SystemClock.elapsedRealtime() - startedAt > 120_000L) {
                        quickMode = false
                        quickGroup.visibility = View.GONE
                        setBusy(false)
                        showDialogError("快速连接等待超时，请重试或改用账号密码登录")
                        return
                    }
                    Thread({
                        val result = runCatching {
                            if (!JellyfinClient.checkQuickConnect(server, secret)) null
                            else JellyfinClient.loginWithQuickConnect(server, secret)
                        }
                        main.post {
                            if (isFinishing || isDestroyed || seq != dialogSeq || token != quickToken || !dialog.isShowing) return@post
                            val failure = result.exceptionOrNull()
                            if (failure != null) {
                                quickMode = false
                                quickGroup.visibility = View.GONE
                                setBusy(false)
                                showDialogError(JellyfinClient.friendlyError(failure))
                                return@post
                            }
                            val auth = result.getOrNull()
                            if (auth != null) {
                                quickMode = false
                                finishLogin(server, auth, "quick")
                            } else {
                                quickHint.text = "等待授权…\n打开 Jellyfin 网页或 App → 设置 → 快速连接，输入上面的代码"
                                main.postDelayed(self, 2000L)
                            }
                        }
                    }, "jellyfin-quick-poll").start()
                }
            }
            main.postDelayed(runnable, 2000L)
        }

        btnQuick.setOnClickListener {
            if (busy || quickMode) return@setOnClickListener
            val normalized = try {
                JellyfinClient.normalizeServerUrl(serverInput.text.toString())
            } catch (e: IllegalArgumentException) {
                showDialogError(e.message ?: "服务器地址格式不正确")
                serverInput.requestFocus()
                return@setOnClickListener
            }
            serverInput.setText(normalized)
            showDialogError(null)
            quickMode = true
            quickToken++
            val token = quickToken
            val startedAt = SystemClock.elapsedRealtime()
            quickGroup.visibility = View.VISIBLE
            quickCode.text = "------"
            quickHint.text = "正在申请快速连接…"
            setBusy(true, "正在申请快速连接…")
            btnConnect.text = "等待授权…"
            resizeDialog?.invoke()
            Thread({
                val result = runCatching { JellyfinClient.initiateQuickConnect(normalized) }
                main.post {
                    if (isFinishing || isDestroyed || seq != dialogSeq || token != quickToken || !dialog.isShowing) return@post
                    val failure = result.exceptionOrNull()
                    if (failure != null) {
                        quickMode = false
                        quickGroup.visibility = View.GONE
                        setBusy(false)
                        showDialogError(JellyfinClient.friendlyError(failure))
                        return@post
                    }
                    val qc = result.getOrThrow()
                    quickCode.text = qc.code
                    quickHint.text = "等待授权…\n打开 Jellyfin 网页或 App → 设置 → 快速连接，输入上面的代码"
                    progressText.text = "等待授权…"
                    resizeDialog?.invoke()
                    scheduleQuickPoll(token, normalized, qc.secret, startedAt)
                }
            }, "jellyfin-quick-init").start()
        }

        passInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                btnConnect.performClick()
                true
            } else false
        }

        dialog.setOnDismissListener {
            if (connectDialog === dialog) {
                connectDialog = null
                dialogSeq++
                quickToken++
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

    private fun formatTime(ms: Long): String {
        val total = (ms.coerceAtLeast(0) / 1000).toInt()
        val h = total / 3600
        val m = (total % 3600) / 60
        val s = total % 60
        return if (h > 0) String.format(Locale.US, "%d:%02d:%02d", h, m, s)
        else String.format(Locale.US, "%02d:%02d", m, s)
    }

    private fun color(resId: Int): Int = ContextCompat.getColor(this, resId)

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value.toFloat(), resources.displayMetrics).toInt()

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }
}