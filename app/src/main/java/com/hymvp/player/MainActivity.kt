package com.hymvp.player

import android.app.Activity
import android.app.ActivityManager
import android.app.AlertDialog
import android.content.BroadcastReceiver
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ActivityInfo
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.media.AudioManager
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.OpenableColumns
import android.util.Log
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.text.InputType
import android.text.method.LinkMovementMethod
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.core.text.HtmlCompat
import androidx.annotation.OptIn
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import com.hymvp.player.asr.AsrChoice
import com.hymvp.player.asr.AsrEngineType
import com.hymvp.player.asr.AsrModelSpec
import com.hymvp.player.asr.AsrSessionCache
import com.hymvp.player.asr.AsrState
import com.hymvp.player.asr.HtpArbiter
import com.hymvp.player.asr.PerfMetrics
import com.hymvp.player.asr.QnnGuard
import com.hymvp.player.asr.QnnRuntime
import com.hymvp.player.asr.QnnSupport
import com.hymvp.player.asr.StreamingAsrEngine
import com.hymvp.player.asr.StreamingAsrListener
import com.hymvp.player.asr.ThreadBudget
import com.hymvp.player.caption.CaptionSrt
import com.hymvp.player.caption.CaptionTimelineCache
import com.hymvp.player.caption.CaptionCoordinator
import com.hymvp.player.caption.CaptionEntry
import com.hymvp.player.caption.CaptionUiListener
import com.hymvp.player.caption.CaptionUiState
import com.hymvp.player.caption.OfflineCaptionPreprocessor
import com.hymvp.player.caption.TARGET_LANGS
import com.hymvp.player.caption.TimedCaption
import com.hymvp.player.data.ModelStore
import com.hymvp.player.net.AppContextHolder
import com.hymvp.player.net.AppDataSourceFactory
import com.hymvp.player.net.JellyfinClient
import com.hymvp.player.net.JellyfinServerStore
import com.hymvp.player.net.SmbConnection
import com.hymvp.player.net.SmbManager
import com.hymvp.player.net.SmbServerStore
import com.hymvp.player.player.PcmTap
import com.hymvp.player.player.PcmTapAudioProcessor
import com.hymvp.player.translate.EngineFactory
import com.hymvp.player.translate.MtState
import com.hymvp.player.translate.TranslateRequest
import com.hymvp.player.translate.TranslationEngine
import org.json.JSONArray
import org.json.JSONObject
import java.io.FileNotFoundException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.math.roundToInt

@OptIn(UnstableApi::class)
private enum class CaptionMode(val key: String, val label: String) {
    SOURCE("source", "字幕"),
    BILINGUAL("bilingual", "字幕+翻译"),
    TRANSLATION("translation", "翻译");

    companion object {
        fun fromKey(key: String?): CaptionMode? = values().firstOrNull { it.key == key }
    }
}

/**
 * 应用入口与总编排：首页、播放页、设置页、关于页四个界面状态共用本 Activity。
 *
 * 字幕有两条链路：本地文件 / 直链 / Jellyfin Direct Play 走离线预生成（[OfflineCaptionPreprocessor]
 * + [CaptionTimelineCache]，缓存是权威数据）；转码 / 直播等走实时链路（[CaptionCoordinator]）。
 * 异步回调一律通过 `preGeneration` 或状态标记丢弃过期结果，UI 状态只在主线程修改。
 */
class MainActivity : Activity(), CaptionUiListener, Player.Listener {
    private lateinit var homeRoot: View
    private lateinit var playerRoot: View
    private lateinit var playerView: PlayerView
    private lateinit var btnOpen: View
    private lateinit var btnOpenUrl: View
    private lateinit var btnOpenSmb: View
    private lateinit var btnOpenJellyfin: View
    private lateinit var modelStatus: TextView
    private lateinit var engineStatus: TextView
    private lateinit var importProgress: ProgressBar
    private lateinit var rowImportAsr: View
    private lateinit var btnImportAsr: TextView
    private lateinit var btnImportParakeet: TextView
    private lateinit var btnImportParakeetQnn: TextView
    private lateinit var rowImportMt: View
    private lateinit var btnImportMt: TextView
    private lateinit var btnRecheck: TextView
    private lateinit var recentContainer: LinearLayout
    private lateinit var recentEmpty: TextView
    private lateinit var btnClearRecents: TextView
    private lateinit var settingsRoot: View
    private lateinit var btnSettings: View
    private lateinit var btnSettingsBack: View
    private lateinit var btnPlayerSettings: View
    private lateinit var settingsRow: View
    private lateinit var settingsSummary: TextView
    private lateinit var modelBanner: View
    private lateinit var modelBannerText: TextView
    private lateinit var switchCaptions: Switch
    private lateinit var modeGroup: RadioGroup
    private lateinit var modeButtons: Array<RadioButton>
    private lateinit var targetGroup: RadioGroup
    private lateinit var targetButtons: Array<RadioButton>
    private lateinit var asrEngineGroup: RadioGroup
    private lateinit var asrButtons: Array<RadioButton>
    private lateinit var asrEngineStatus: TextView
    private lateinit var appVersion: TextView
    private lateinit var btnAbout: View
    private lateinit var settingsAboutRow: View
    private lateinit var aboutRoot: View
    private lateinit var btnAboutBack: View
    private lateinit var aboutVersion: TextView
    private lateinit var aboutVoxNexusCard: View
    private lateinit var aboutAttrModels: TextView
    private lateinit var aboutAttrEngines: TextView
    private lateinit var aboutAttrComponents: TextView
    private lateinit var btnVoxRegister: View
    private lateinit var btnVoxGemma: View

    private lateinit var captionHud: LinearLayout
    private lateinit var captionTranslation: TextView
    private lateinit var captionSource: TextView
        private lateinit var buffering: ProgressBar
    private lateinit var centerControls: View
    private lateinit var btnPlayBig: ImageView
    private lateinit var gestureHint: TextView
    private lateinit var gateNotice: TextView
    private lateinit var topBar: View
    private lateinit var bottomBar: View
    private lateinit var btnBack: View
    private lateinit var playerTitle: TextView
    private lateinit var chipAsr: TextView
    private lateinit var chipMt: TextView
    private lateinit var btnLog: ImageButton
    private lateinit var btnOrientation: ImageView
    private lateinit var timeCurrent: TextView
    private lateinit var timeTotal: TextView
    private lateinit var seekBar: SeekBar
    private lateinit var btnBack10: View
    private lateinit var btnPlay: ImageView
    private lateinit var btnFwd10: View
    private lateinit var btnAsr: TextView
    private lateinit var btnTarget: TextView
    private lateinit var btnResize: TextView

    private lateinit var models: ModelStore
    private lateinit var prefs: android.content.SharedPreferences
    private lateinit var tap: PcmTap
    private lateinit var tapProcessor: PcmTapAudioProcessor
    private lateinit var player: ExoPlayer
    private lateinit var coordinator: CaptionCoordinator
    // 翻译引擎由主线程赋值，后台 worker 通过 serverProvider 读取；切换时必须先停旧实例。
    @Volatile private var server: TranslationEngine? = null
    private var asrEngine: StreamingAsrEngine? = null

    // 离线字幕预生成：本地文件/直链/Direct Play 的首选链路。
    private var preprocessor: OfflineCaptionPreprocessor? = null
    // 离线时间线的权威数据（句层、卡片层、译文、已处理区间）；preLog 仅用于展示记录。
    private var timelineCache: CaptionTimelineCache? = null
    @Volatile private var preMode = false
    @Volatile private var preGeneration = 0
    private val preLock = Any()
    private val timedCaptions = ArrayList<TimedCaption>()
    private val preLog = ArrayList<CaptionEntry>()
    private var activeTimedId = -1
    private var activeTimed: TimedCaption? = null
    private var preReadyCount = 0
    private var preDone = false
    private var preGateActive = false
    private var preGateAutoPlay = false
    private var preGateKind = PreGateKind.NONE
    private var preGateToken = 0
    private var preGateAnchorMs = 0L
    private var preGateAwaitingTranslation = false
    private var preGateGotTranslation = false
    private var preGateFirstCaptionAt = 0L
    private var lastUnderrunResumeAt = 0L
    private var pendingRestartMs = -1L
    private var preSessionStartMs = 0L
    private val preIdSeq = AtomicInteger(0)
    private var liveAsrThreads = 0
    private var isLocalOfflineMedia = false
    private var asrChoice = AsrChoice.AUTO
    private var qnnSupported = false
    private var resumeAfterSettings = false
    private var errorDialogShowing = false
    private var lastProgressSaveAt = 0L

    private enum class PreGateKind { NONE, START, SEEK, TOGGLE, SETTINGS, UNDERRUN }

    private fun beginPreGate(
        kind: PreGateKind,
        autoPlay: Boolean,
        anchorMs: Long = if (::player.isInitialized) player.currentPosition.coerceAtLeast(0) else 0L,
    ) {
        preGateActive = true
        preGateAutoPlay = autoPlay
        preGateKind = kind
        preGateAnchorMs = anchorMs.coerceAtLeast(0L)
        preGateAwaitingTranslation = false
        preGateGotTranslation = false
        preGateFirstCaptionAt = 0L
        preGateToken++
        main.removeCallbacks(preGateSoftRunnable)
        main.removeCallbacks(preGateRunnable)
        updateGateNotice(kind, anchorMs)
    }

    private fun updateGateNotice(kind: PreGateKind, anchorMs: Long) {
        if (!::gateNotice.isInitialized) return
        val coldQnn = models.resolveAsr(asrChoice)?.type == AsrEngineType.PARAKEET_QNN &&
            !models.parakeetQnnContextReady
        val notice = when (kind) {
            PreGateKind.START -> when {
                coldQnn -> "首次加载 NPU 模型，正在生成缓存（约 30 秒）"
                anchorMs > 0 -> "正在准备字幕，马上从上次位置继续"
                else -> "正在准备字幕，马上开始播放"
            }
            PreGateKind.SEEK -> if (coldQnn) "首次加载 NPU 模型，正在生成缓存（约 30 秒）" else "正在准备字幕，马上从新位置继续"
            PreGateKind.TOGGLE, PreGateKind.SETTINGS -> if (coldQnn) "首次加载 NPU 模型，正在生成缓存（约 30 秒）" else "正在重新生成字幕"
            PreGateKind.UNDERRUN -> "字幕跟不上，正在缓冲"
            PreGateKind.NONE -> null
        }
        if (notice == null || !playerVisible) {
            gateNotice.visibility = View.GONE
        } else {
            gateNotice.text = notice
            gateNotice.visibility = View.VISIBLE
            gateNotice.animate().cancel()
            gateNotice.alpha = 0f
            gateNotice.animate().alpha(1f).setDuration(140).start()
        }
    }

    private fun hideGateNotice() {
        if (!::gateNotice.isInitialized) return
        gateNotice.animate().cancel()
        gateNotice.visibility = View.GONE
    }

    private val preGateRunnable = Runnable { releasePreGate("timeout") }
    private val preGateSoftRunnable = Runnable {
        if (preGateActive && !preGateAwaitingTranslation &&
            (preGateCacheCoveredAhead() || preGateHasNearbyCaption())
        ) {
            releasePreGate("soft-lead")
        }
    }

    private fun preGateCacheCoveredAhead(): Boolean {
        val cache = timelineCache ?: return false
        val anchor = preGateAnchorMs
        return cache.covers(anchor, adaptiveResumeAheadMs())
    }

    /** True when a cached caption actually overlaps the gate anchor / lead window. */
    private fun preGateHasNearbyCaption(): Boolean {
        val anchor = preGateAnchorMs
        val lead = adaptiveResumeAheadMs()
        val upper = anchor + lead + 1200L
        val lower = anchor - 600L
        synchronized(preLock) {
            for (c in timedCaptions) {
                if (c.startMs > upper) break
                if (c.endMs >= lower) return true
            }
        }
        return false
    }

    private fun isNearGateAnchor(c: TimedCaption): Boolean {
        val anchor = preGateAnchorMs
        return c.startMs <= anchor + adaptiveResumeAheadMs() + 1200L && c.endMs >= anchor - 600L
    }

    /**
     * True when translation is displayed and the first caption overlapping the
     * gate anchor still lacks the active target translation. The opening gate
     * then waits for that translation so playback never starts with a source-only
     * first card in bilingual / translation-only modes.
     */
    private fun gateAnchorNeedsTranslation(): Boolean {
        if (!translationOn || !models.hasMt) return false
        val target = TARGET_LANGS[targetIndex].code
        val anchor = preGateAnchorMs
        val lead = adaptiveResumeAheadMs()
        synchronized(preLock) {
            for (c in timedCaptions) {
                if (c.startMs > anchor + lead + 1200L) break
                if (c.endMs < anchor - 600L) continue
                return c.translation.isBlank() || c.targetCode != target
            }
        }
        return false
    }

    private fun adaptiveResumeAheadMs(): Long {
        val type = models.resolveAsr(asrChoice)?.type ?: AsrEngineType.SENSEVOICE
        return PerfMetrics.estimatedResumeAheadMs(type, translationOn && models.hasMt)
    }
    private val preRestartRunnable = Runnable {
        if (playerVisible && preMode && captionsOn && translationNeededForPre()) {
            val target = pendingRestartMs.takeIf { it >= 0L } ?: player.currentPosition.coerceAtLeast(0)
            pendingRestartMs = -1L
            startPreprocessing(target, trimFuture = true)
        } else {
            pendingRestartMs = -1L
            if (preGateActive) releasePreGate("restart-skipped")
        }
    }

    private val main = Handler(Looper.getMainLooper())

    /**
     * Sibling app (HY <-> Vox) asks us to release the shared Hexagon HTP:
     *  - HY receives RELEASE_QNN: stop the local translation server (if peer is HY).
     *  - Vox receives STOP_ENGINE: stop QNN ASR and drop the native session.
     */
    private val htpReleaseReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != HtpArbiter.inboundAction) return
            Log.i(TAG, "HTP guard: peer requested release (${intent.action})")
            releaseHtpForPeer()
        }
    }

    private val hideRunnable = Runnable { hideControls() }
    private val ticker = object : Runnable {
        override fun run() {
            updatePlaybackUi()
            if (playerVisible) main.postDelayed(this, 100)
        }
    }
    private val hintRunnable = Runnable { gestureHint.visibility = View.GONE }

    @Volatile private var playerVisible = false
    private var controlsVisible = true
    private var userSeeking = false
    @Volatile private var captionsOn = true
    @Volatile private var captionMode = CaptionMode.BILINGUAL
    private val translationOn: Boolean get() = captionMode != CaptionMode.SOURCE
    private var settingsVisible = false
    private var aboutVisible = false
    private var syncingSettings = false
    private var lastCaptionSource = ""
    private var lastCaptionTranslation = ""
    private var lastCaptionLabel = ""
    private var lastCaptionKey = ""
    private var landscapeMode = true
    @Volatile private var targetIndex = 0
    private var currentUriString: String? = null
    private var currentTitle = ""
    private var hasAudioTrack = true
    private var importing = false
    private var srtToExport: String = ""
    /** True when the offline timeline covers [0, EOF] and (if needed) is fully translated. */
    private var fullSrtReady = false
    private var lastRequestedPos = 0L
    private var lastErrorToast = ""
    private var lastErrorToastAt = 0L
    private var landscapeColumns = 0

    @Volatile private var uiPositionMs = 0L
    @Volatile private var asrGeneration = 0
    private var gestureDetector: GestureDetector? = null
    private var gestureMode = 0
    private var gestureStartX = 0f
    private var gestureStartY = 0f
    private var gestureSeekResume = false
    private var seekDragResume = false
    private var gestureStartPos = 0L
    private var gestureTargetPos = 0L
    private var gestureStartValue = 0f
    private var gestureMaxVolume = 15
    private val touchSlop by lazy { ViewConfiguration.get(this).scaledTouchSlop.toFloat() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ThreadBudget.init(this)
        QnnRuntime.init(applicationContext, applicationInfo.nativeLibraryDir)
        qnnSupported = QnnSupport.isSupported(this)
        AppContextHolder.init(this)
        setContentView(R.layout.activity_main)
        setVolumeControlStream(AudioManager.STREAM_MUSIC)
        prefs = getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val qnnCrashedDuringInit = QnnGuard.consumeCrashFlag(this)
        captionsOn = prefs.getBoolean(KEY_CAPTIONS, true)
        captionMode = CaptionMode.fromKey(prefs.getString(KEY_CAPTION_MODE, null))
            ?: if (prefs.getBoolean(KEY_TRANSLATE, true)) CaptionMode.BILINGUAL else CaptionMode.SOURCE
        targetIndex = prefs.getInt(KEY_TARGET, 0).coerceIn(0, TARGET_LANGS.size - 1)
        asrChoice = AsrChoice.fromKey(prefs.getString(KEY_ASR_ENGINE, AsrChoice.AUTO.key))
        var qnnSwitchedToCpu = false
        models = ModelStore(this)
        try { models.cleanupStaleImports() } catch (_: Throwable) {}
        if (qnnCrashedDuringInit && asrChoice == AsrChoice.PARAKEET_QNN) {
            // Keep language coverage: prefer Parakeet CPU when bundled/imported, else SenseVoice.
            asrChoice = when {
                models.hasParakeet -> AsrChoice.PARAKEET
                models.hasSenseVoice -> AsrChoice.SENSEVOICE
                else -> AsrChoice.AUTO
            }
            prefs.edit().putString(KEY_ASR_ENGINE, asrChoice.key).apply()
            qnnSwitchedToCpu = true
            Log.w(TAG, "QNN init exited abnormally last session; switched to ${asrChoice.key}")
        }

        bindViews()
        registerHtpReleaseReceiver()
        setupHome()
        setupSettings()
        setupAbout()
        setupPlayer()
        setupGestures()

        coordinator = CaptionCoordinator(
            serverProvider = { server },
            // Background translation workers call this, so never touch ExoPlayer off the main thread.
            positionProvider = { if (playerVisible) uiPositionMs else 0L },
            listener = this,
            targetIndex = targetIndex,
        )
        coordinator.setTranslationEnabled(translationOn && models.hasMt)

        updateTargetButton()
        updateAsrButton()
        updateSettingsSummary()
        refreshSettingsUi()
        refreshModelUi()
        handleViewIntent(intent)
        main.postDelayed({ warmUpModels() }, 450L)
        if (qnnSwitchedToCpu) {
            main.postDelayed({
                val label = when (asrChoice) {
                    AsrChoice.SENSEVOICE -> "SenseVoice CPU"
                    AsrChoice.PARAKEET -> "Parakeet CPU"
                    else -> "CPU"
                }
                toastOnce("Parakeet NPU 上次初始化异常，已改用 $label 识别；可在设置中重试 NPU")
            }, 800L)
        }
    }

    // ==================== 模型预热与翻译预启动 ====================

    private var lastWarmedAsrKey = ""
    private var lastWarmedMtKey = ""

    /** Avoid auto-loading a 1.3 GB Hexagon/QNN engine while RAM is clearly exhausted. */
    private fun htpWarmupShouldWait(): Boolean {
        val spec = models.resolveAsr(asrChoice)
        val qnnSelected = spec?.type == AsrEngineType.PARAKEET_QNN
        val hexMtSelected = BuildConfig.MT_ENGINE == "hymt" && translationOn && models.hasMt &&
            ThreadBudget.mtUsesHexagon()
        if (!qnnSelected && !hexMtSelected) return false
        return try {
            val am = getSystemService(ActivityManager::class.java)
            val info = ActivityManager.MemoryInfo()
            am.getMemoryInfo(info)
            val low = info.availMem > 0L && info.availMem < HTP_WARMUP_MIN_AVAIL_BYTES
            if (low) {
                Log.w(TAG, "HTP warm-up deferred: availMem=${info.availMem / 1048576}MB " +
                    "threshold=${HTP_WARMUP_MIN_AVAIL_BYTES / 1048576}MB (another NPU app?)")
            }
            low
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * Loads the ASR session and translation engine while the user is still on the
     * home screen, so opening the first video and the opening caption do not pay
     * the cold model-load cost. Only runs when media playback is not active.
     */
    private fun warmUpModels() {
        if (isFinishing || isDestroyed || playerVisible) return
        if (htpWarmupShouldWait()) {
            lastWarmedAsrKey = ""
            toastOnce("可用内存偏低，已暂缓 NPU 预热；请先关闭其他 NPU 或占内存应用")
            return
        }
        if (translationOn && models.hasMt) {
            ensureServer()
            warmUpTranslationIfNeeded()
        }
        val spec = models.resolveAsr(asrChoice)
        if (captionsOn && spec != null) {
            val mtActive = translationOn && models.hasMt
            val threads = ThreadBudget.asrThreads(spec.type, mtActive, models.hasMt)
            val key = "${spec.type}:${spec.modelPath}:${spec.tokensPath.orEmpty()}:t=$threads"
            if (key != lastWarmedAsrKey) {
                lastWarmedAsrKey = key
                Thread({
                    try {
                        AsrSessionCache.warmUp(spec, threads)
                        Log.i(TAG, "ASR warm-up done: ${spec.displayName} threads=$threads")
                    } catch (t: Throwable) {
                        Log.w(TAG, "ASR warm-up failed: ${t.message}")
                    }
                }, "asr-warm").apply { isDaemon = true }.start()
            }
        }
    }

    private fun warmUpTranslationIfNeeded() {
        val srv = server ?: return
        if (!srv.isReady || !translationOn || !models.hasMt || playerVisible || isFinishing || isDestroyed) return
        val target = TARGET_LANGS[targetIndex]
        val key = "${System.identityHashCode(srv)}|${target.code}"
        if (key == lastWarmedMtKey) return
        lastWarmedMtKey = key
        // Pick a plausible source language so VoxNexus pre-spawns the right worker
        // (zh->en for English targets, en->zh for Chinese targets).
        val src = if (target.code == "zh" || target.code == "zh-TW") "en" else "zh"
        Thread({
            try {
                srv.warmUp(TranslateRequest("Hello.", target.code, target.promptName, src))
                Log.i(TAG, "MT warm-up done: ${srv.backendLabel} target=${target.code}")
            } catch (t: Throwable) {
                Log.w(TAG, "MT warm-up failed: ${t.message}")
            }
        }, "mt-warm").apply { isDaemon = true }.start()
    }

    private fun registerHtpReleaseReceiver() {
        try {
            val filter = IntentFilter(HtpArbiter.inboundAction)
            if (android.os.Build.VERSION.SDK_INT >= 33) {
                registerReceiver(htpReleaseReceiver, filter, Context.RECEIVER_EXPORTED)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                registerReceiver(htpReleaseReceiver, filter)
            }
            Log.i(TAG, "HTP guard ready: ${HtpArbiter.inboundAction}")
        } catch (t: Throwable) {
            Log.w(TAG, "HTP guard register failed: ${t.message}")
        }
    }

    /** Called when the sibling app needs the shared Hexagon HTP. */
    private fun releaseHtpForPeer() {
        if (BuildConfig.MT_ENGINE == "voxnexus") {
            if (playerVisible) {
                // Stop QNN inference and release all leases; the timeline cache is kept.
                stopCaptionPipeline(clearTimeline = false)
            } else {
                preGeneration++
                preprocessor?.stop()
                preprocessor = null
                stopAsrEngine()
            }
            Thread({
                try { AsrSessionCache.clearBlocking(1500L) } catch (_: Throwable) {}
                Log.i(TAG, "HTP guard: ASR session released for peer")
            }, "htp-release-asr").apply { isDaemon = true }.start()
            lastWarmedAsrKey = ""
        } else {
            releaseTranslationServer("htp-peer")
        }
    }

    /** Stops the Hy-MT3 llama-server off the main thread so its Hexagon HTP is freed. */
    private fun releaseTranslationServer(reason: String) {
        val srv = server
        server = null
        serverState = MtState.STOPPED
        lastWarmedMtKey = ""
        if (::engineStatus.isInitialized) {
            engineStatus.text = "翻译引擎按需加载，点此预热"
            engineStatus.setTextColor(accentColor())
        }
        if (::chipMt.isInitialized && playerVisible) {
            chipMt.text = if (translationOn && models.hasMt) "翻译 待机" else "翻译 关"
            chipMt.setTextColor(dimColor())
        }
        if (srv != null) {
            Log.i(TAG, "release translation server: $reason")
            Thread({
                try { srv.stop() } catch (_: Throwable) {}
            }, "mt-release").apply { isDaemon = true }.start()
        }
    }

    private fun bindViews() {
        homeRoot = findViewById(R.id.homeRoot)
        playerRoot = findViewById(R.id.playerRoot)
        playerView = findViewById(R.id.playerView)
        btnOpen = findViewById(R.id.btnOpen)
        btnOpenUrl = findViewById(R.id.btnOpenUrl)
        btnOpenSmb = findViewById(R.id.btnOpenSmb)
        btnOpenJellyfin = findViewById(R.id.btnOpenJellyfin)
        modelStatus = findViewById(R.id.modelStatus)
        engineStatus = findViewById(R.id.engineStatus)
        importProgress = findViewById(R.id.importProgress)
        rowImportAsr = findViewById(R.id.rowImportAsr)
        btnImportAsr = findViewById(R.id.btnImportAsr)
        btnImportParakeet = findViewById(R.id.btnImportParakeet)
        btnImportParakeetQnn = findViewById(R.id.btnImportParakeetQnn)
        rowImportMt = findViewById(R.id.rowImportMt)
        btnImportMt = findViewById(R.id.btnImportMt)
        btnRecheck = findViewById(R.id.btnRecheck)
        recentContainer = findViewById(R.id.recentContainer)
        recentEmpty = findViewById(R.id.recentEmpty)
        btnClearRecents = findViewById(R.id.btnClearRecents)
        settingsRoot = findViewById(R.id.settingsRoot)
        appVersion = findViewById(R.id.appVersion)
        appVersion.text = versionLine()
        btnAbout = findViewById(R.id.btnAbout)
        settingsAboutRow = findViewById(R.id.settingsAboutRow)
        aboutRoot = findViewById(R.id.aboutRoot)
        btnAboutBack = findViewById(R.id.btnAboutBack)
        aboutVersion = findViewById(R.id.aboutVersion)
        aboutVersion.text = versionLine()
        aboutVoxNexusCard = findViewById(R.id.aboutVoxNexusCard)
        // VoxNexus 商业许可要求仅适用于 VoxTrans（voxnexus / voxdim），HY 版不展示。
        aboutVoxNexusCard.visibility = if (BuildConfig.MT_ENGINE == "voxnexus") View.VISIBLE else View.GONE
        // 开源鸣谢按「模型 / 推理引擎与运行库 / 开源组件」分组渲染，文案按 flavor 私有。
        aboutAttrModels = findViewById(R.id.aboutAttrModels)
        aboutAttrEngines = findViewById(R.id.aboutAttrEngines)
        aboutAttrComponents = findViewById(R.id.aboutAttrComponents)
        bindAttribution(aboutAttrModels, R.string.about_attr_models)
        bindAttribution(aboutAttrEngines, R.string.about_attr_engines)
        bindAttribution(aboutAttrComponents, R.string.about_attr_components)
        btnVoxRegister = findViewById(R.id.btnVoxRegister)
        btnVoxGemma = findViewById(R.id.btnVoxGemma)
        btnSettings = findViewById(R.id.btnSettings)
        btnSettingsBack = findViewById(R.id.btnSettingsBack)
        btnPlayerSettings = findViewById(R.id.btnPlayerSettings)
        settingsRow = findViewById(R.id.settingsRow)
        settingsSummary = findViewById(R.id.settingsSummary)
        modelBanner = findViewById(R.id.modelBanner)
        modelBannerText = findViewById(R.id.modelBannerText)
        switchCaptions = findViewById(R.id.switchCaptions)
        modeGroup = findViewById(R.id.modeGroup)
        modeButtons = arrayOf(
            findViewById(R.id.modeSource),
            findViewById(R.id.modeBilingual),
            findViewById(R.id.modeTranslation),
        )
        targetGroup = findViewById(R.id.targetGroup)
        targetButtons = arrayOf(
            findViewById(R.id.target0),
            findViewById(R.id.target1),
            findViewById(R.id.target2),
            findViewById(R.id.target3),
            findViewById(R.id.target4),
        )
        asrEngineGroup = findViewById(R.id.asrEngineGroup)
        asrEngineStatus = findViewById(R.id.asrEngineStatus)
        asrButtons = arrayOf(
            findViewById(R.id.asrAuto),
            findViewById(R.id.asrSense),
            findViewById(R.id.asrParakeet),
            findViewById(R.id.asrParakeetQnn),
        )

        captionHud = findViewById(R.id.captionHud)
        captionTranslation = findViewById(R.id.captionTranslation)
        captionSource = findViewById(R.id.captionSource)
                buffering = findViewById(R.id.buffering)
        centerControls = findViewById(R.id.centerControls)
        btnPlayBig = findViewById(R.id.btnPlayBig)
        gestureHint = findViewById(R.id.gestureHint)
        gateNotice = findViewById(R.id.gateNotice)
        topBar = findViewById(R.id.topBar)
        bottomBar = findViewById(R.id.bottomBar)
        btnBack = findViewById(R.id.btnBack)
        playerTitle = findViewById(R.id.playerTitle)
        chipAsr = findViewById(R.id.chipAsr)
        chipMt = findViewById(R.id.chipMt)
        btnLog = findViewById(R.id.btnLog)
        btnOrientation = findViewById(R.id.btnOrientation)
        timeCurrent = findViewById(R.id.timeCurrent)
        timeTotal = findViewById(R.id.timeTotal)
        seekBar = findViewById(R.id.seekBar)
        btnBack10 = findViewById(R.id.btnBack10)
        btnPlay = findViewById(R.id.btnPlay)
        btnFwd10 = findViewById(R.id.btnFwd10)
        btnAsr = findViewById(R.id.btnAsr)
        btnTarget = findViewById(R.id.btnTarget)
        btnResize = findViewById(R.id.btnResize)
    }

    // ==================== 首页与入口 ====================

    private fun setupHome() {
        btnOpen.setOnClickListener { pickMedia() }
        btnOpenUrl.setOnClickListener { showUrlDialog() }
        btnOpenSmb.setOnClickListener { openSmbBrowser() }
        btnOpenJellyfin.setOnClickListener { openJellyfinBrowser() }
        btnSettings.setOnClickListener { openSettings() }
        btnAbout.setOnClickListener { openAbout() }
        settingsRow.setOnClickListener { openSettings() }
        modelBanner.setOnClickListener {
            if (models.isModelPackReady) openSettings() else pickModelPack()
        }
        btnImportAsr.setOnClickListener { pickModelPack() }
        btnRecheck.setOnClickListener {
            refreshModelUi()
            toast(if (models.isModelPackReady && models.resolveAsr(asrChoice) != null && models.hasMt) {
                "模型已就绪"
            } else if (!models.isModelPackReady) {
                "尚未加载完整模型包"
            } else {
                models.statusText(asrChoice)
            })
        }
        btnClearRecents.setOnClickListener { confirmClearRecents() }
        engineStatus.setOnClickListener {
            if (!models.hasMt) {
                toast("请先加载模型包")
            } else {
                restartServer()
            }
        }
        engineStatus.setOnLongClickListener {
            if (playerVisible) { restartServer(); true } else false
        }
    }

    private fun setupSettings() {
        btnSettingsBack.setOnClickListener { closeSettings() }
        btnPlayerSettings.setOnClickListener { openSettings() }
        settingsAboutRow.setOnClickListener { openAbout() }

        switchCaptions.setOnCheckedChangeListener { _, checked ->
            if (!syncingSettings) setCaptionsEnabled(checked)
        }
        modeGroup.setOnCheckedChangeListener { _, id ->
            if (syncingSettings) return@setOnCheckedChangeListener
            val idx = modeButtons.indexOfFirst { it.id == id }
            if (idx >= 0) setCaptionMode(CaptionMode.values()[idx])
        }
        targetGroup.setOnCheckedChangeListener { _, id ->
            if (syncingSettings) return@setOnCheckedChangeListener
            val idx = targetButtons.indexOfFirst { it.id == id }
            if (idx >= 0) setTargetIndex(idx)
        }
        asrEngineGroup.setOnCheckedChangeListener { _, id ->
            if (syncingSettings) return@setOnCheckedChangeListener
            val choice = when (id) {
                R.id.asrAuto -> AsrChoice.AUTO
                R.id.asrSense -> AsrChoice.SENSEVOICE
                R.id.asrParakeet -> AsrChoice.PARAKEET
                R.id.asrParakeetQnn -> AsrChoice.PARAKEET_QNN
                else -> return@setOnCheckedChangeListener
            }
            setAsrChoice(choice)
        }
    }

    /** 版本行同时展示版本号、versionCode 与 flavor 标签，设置页与关于页共用。 */
    private fun versionLine(): String = buildString {
        append("版本 ${BuildConfig.VERSION_NAME} · ${BuildConfig.VERSION_CODE}")
        if (BuildConfig.VARIANT_LABEL.isNotBlank()) append(" · ${BuildConfig.VARIANT_LABEL}")
    }

    /** 渲染一段鸣谢 HTML（名称、许可与链接），并让链接可直接点击。 */
    private fun bindAttribution(view: TextView, stringRes: Int) {
        view.text = HtmlCompat.fromHtml(getString(stringRes), HtmlCompat.FROM_HTML_MODE_LEGACY)
        view.movementMethod = LinkMovementMethod.getInstance()
        view.setLinkTextColor(ContextCompat.getColor(this, R.color.accent))
    }

    private fun setupAbout() {
        btnAboutBack.setOnClickListener { closeAbout() }
        btnVoxRegister.setOnClickListener { openExternalUrl("https://voxnexus.ai/community-license/register") }
        btnVoxGemma.setOnClickListener { openExternalUrl("https://gemma.ai/resources/terms") }
    }

    private fun openExternalUrl(url: String) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (_: Throwable) {
            Toast.makeText(this, "无法打开链接：$url", Toast.LENGTH_SHORT).show()
        }
    }

    private fun openAbout() {
        if (aboutVisible) return
        aboutVisible = true
        aboutRoot.visibility = View.VISIBLE
    }

    private fun closeAbout() {
        if (!aboutVisible) return
        aboutVisible = false
        aboutRoot.visibility = View.GONE
    }

    private fun openSettings() {
        if (settingsVisible) return
        settingsVisible = true
        if (playerVisible) {
            resumeAfterSettings = player.isPlaying || (preGateActive && preGateAutoPlay)
            if (player.isPlaying) player.pause()
            main.removeCallbacks(hideRunnable)
            exitImmersive()
        }
        refreshModelUi()
        refreshSettingsUi()
        updateSettingsSummary()
        settingsRoot.visibility = View.VISIBLE
    }

    private fun closeSettings() {
        if (!settingsVisible) return
        settingsVisible = false
        settingsRoot.visibility = View.GONE
        if (playerVisible) {
            // Any pending debounced restart is superseded by the rebuild below.
            main.removeCallbacks(preRestartRunnable)
            pendingRestartMs = -1L
            // Resume/rebuild any caption work that was deferred while settings were open.
            if (captionsOn) {
                if (preMode) {
                    val pos = player.currentPosition.coerceAtLeast(0)
                    if (preprocessor == null) {
                        val covered = isTimelineCovered(pos)
                        val needsWork = !preDone || !covered ||
                            (preGateActive && translationOn && models.hasMt)
                        if (!needsWork) {
                            updateTimedCaption(pos)
                        } else {
                            if (resumeAfterSettings && !preGateActive) {
                                // Returning to a player whose captions were interrupted:
                                // hold the resume until a fresh opening caption exists.
                                beginPreGate(PreGateKind.SETTINGS, true, pos)
                                player.playWhenReady = false
                            }
                            startPreprocessing(pos, trimFuture = false)
                        }
                    }
                } else if (asrEngine == null) {
                    startAsrEngineIfNeeded()
                }
            }
            enterImmersive()
            showControls(true)
            if (resumeAfterSettings && !preGateActive) {
                player.play()
            }
        }
        resumeAfterSettings = false
    }

    private fun updateSettingsSummary() {
        settingsSummary.text = when {
            !captionsOn -> "字幕关"
            captionMode == CaptionMode.SOURCE -> "字幕 · 仅原文"
            !models.hasMt -> "字幕 · 未导入翻译模型"
            captionMode == CaptionMode.BILINGUAL -> "字幕+翻译 · 译成 ${targetSummaryName(TARGET_LANGS[targetIndex].code)}"
            else -> "翻译 · 仅译文（${targetSummaryName(TARGET_LANGS[targetIndex].code)}）"
        }
    }

    private fun targetSummaryName(code: String): String = when (code) {
        "zh" -> "中文"
        "en" -> "英语"
        "ja" -> "日语"
        "ko" -> "韩语"
        "zh-TW" -> "繁体中文"
        else -> code
    }

    private fun refreshSettingsUi() {
        syncingSettings = true
        try {
            switchCaptions.isChecked = captionsOn
            val modeId = modeButtons.getOrNull(captionMode.ordinal)?.id
            if (modeId != null && modeGroup.checkedRadioButtonId != modeId) {
                modeGroup.check(modeId)
            }
            modeButtons.forEachIndexed { i, b -> b.isEnabled = models.hasMt || i == 0 }
            modeGroup.alpha = if (models.hasMt) 1f else 0.65f
            validateAsrChoice()
            val id = targetButtons.getOrNull(targetIndex)?.id
            if (id != null && targetGroup.checkedRadioButtonId != id) {
                targetGroup.check(id)
            }
            val asrId = when (asrChoice) {
                AsrChoice.AUTO -> R.id.asrAuto
                AsrChoice.SENSEVOICE -> R.id.asrSense
                AsrChoice.PARAKEET -> R.id.asrParakeet
                AsrChoice.PARAKEET_QNN -> R.id.asrParakeetQnn
            }
            if (asrEngineGroup.checkedRadioButtonId != asrId) {
                asrEngineGroup.check(asrId)
            }
            btnImportAsr.text = getString(
                if (models.isModelPackReady) R.string.model_pack_button_ready else R.string.model_pack_button
            )
            rowImportAsr.visibility = View.VISIBLE
            btnImportAsr.visibility = View.VISIBLE
            btnImportParakeet.visibility = View.GONE
            btnImportParakeetQnn.visibility = View.GONE
            btnImportMt.visibility = View.GONE
            btnRecheck.visibility = View.VISIBLE
            val reLp = btnRecheck.layoutParams as LinearLayout.LayoutParams
            if (reLp.marginStart != 0) {
                reLp.marginStart = 0
                btnRecheck.layoutParams = reLp
            }
            asrButtons[0].text = "自动选择"
            asrButtons[1].text = if (models.hasSenseVoice) "SenseVoice-Small · 已就绪" else "SenseVoice-Small · 未导入"
            asrButtons[2].text = if (models.hasParakeet) "Parakeet v3 · 已就绪" else "Parakeet v3 · 未导入"
            asrButtons[3].visibility = if (qnnSupported) View.VISIBLE else View.GONE
            asrButtons[3].text = if (models.hasParakeetQnn) "Parakeet v3 · NPU 已就绪" else "Parakeet v3 · NPU 未导入"
            asrButtons[1].isEnabled = models.hasSenseVoice
            asrButtons[2].isEnabled = models.hasParakeet
            asrButtons[3].isEnabled = models.hasParakeetQnn && qnnSupported
            // Target language choices are meaningless without the translation model:
            // dim and disable them together with the translation switch.
            targetGroup.alpha = if (models.hasMt) 1f else 0.45f
            targetButtons.forEach { it.isEnabled = models.hasMt }
        } finally {
            syncingSettings = false
        }
        updateAsrEngineStatus()
        updateSettingsSummary()
        updateTargetButton()
    }

    /** If the saved explicit engine is missing (e.g. data restored), fall back to AUTO. */
    private fun validateAsrChoice() {
        if (asrChoice == AsrChoice.AUTO) return
        if (models.resolveAsr(asrChoice) == null) {
            asrChoice = AsrChoice.AUTO
            prefs.edit().putString(KEY_ASR_ENGINE, asrChoice.key).apply()
        }
    }

    private fun updateAsrEngineStatus() {
        val spec = models.resolveAsr(asrChoice)
        val fallbackLabel = if (models.hasParakeet) "Parakeet CPU" else "SenseVoice CPU"
        asrEngineStatus.text = when {
            qnnSupported && asrChoice == AsrChoice.PARAKEET_QNN && spec == null ->
                "还没导入 Parakeet v3 NPU 模型，请先加载对应模型包。"
            spec == null && asrChoice == AsrChoice.PARAKEET ->
                "还没导入 Parakeet v3，请先加载对应模型包。"
            spec == null && asrChoice == AsrChoice.SENSEVOICE ->
                "还没导入 SenseVoice-Small，请先加载对应模型包。"
            spec == null ->
                "还没有加载完整模型包。"
            asrChoice == AsrChoice.AUTO -> when {
                models.hasParakeet && qnnSupported && models.hasParakeetQnn ->
                    "自动优先用 SenseVoice；欧洲语言可选 Parakeet CPU 或骁龙 NPU。"
                models.hasParakeet ->
                    "自动优先用 SenseVoice；欧洲语言可选 Parakeet v3。"
                qnnSupported && models.hasParakeetQnn ->
                    "自动优先用 SenseVoice；欧洲语言可选 Parakeet · NPU。"
                else ->
                    "自动使用 SenseVoice；欧洲语言可按需导入 Parakeet v3 后切换。"
            }
            spec.type == AsrEngineType.PARAKEET_QNN && !models.parakeetQnnContextReady ->
                "首次加载需生成 NPU 缓存，约 10–30 秒；之后约 2 秒（骁龙 HTP；失败自动回退 $fallbackLabel）。"
            spec.type == AsrEngineType.PARAKEET_QNN ->
                "当前使用 Parakeet v3 · NPU（骁龙 HTP，失败自动回退 $fallbackLabel；请勿同时运行其他 NPU 应用）。"
            else ->
                "当前使用 ${spec.displayName}"
        }
    }

    private fun tintCompound(view: TextView, color: Int) {
        view.setTextColor(color)
        view.compoundDrawableTintList = ColorStateList.valueOf(color)
    }

    private fun updateAsrButton() {
        btnAsr.text = if (captionsOn) captionMode.label else "字幕 关"
        tintCompound(btnAsr, if (captionsOn) accentColor() else dimColor())
    }

    private fun updateTargetButton() {
        btnTarget.text = if (!models.hasMt) "翻译 未导入" else "译 ${TARGET_LANGS[targetIndex].label}"
        tintCompound(
            btnTarget,
            when {
                !models.hasMt -> warnColor()
                translationOn -> accentColor()
                else -> dimColor()
            }
        )
    }

    private fun updateModelBanner() {
        val asrSpec = models.resolveAsr(asrChoice)
        if (models.isModelPackReady && asrSpec != null && models.hasMt) {
            modelBanner.visibility = View.GONE
            return
        }
        modelBanner.visibility = View.VISIBLE
        if (!models.isModelPackReady) {
            val missing = models.modelPackMissing
            modelBannerText.text = if (missing.isNotEmpty()) {
                "尚未加载完整模型包（缺 ${missing.joinToString("、")}） · 点击加载"
            } else {
                "尚未加载模型包 · 点击加载"
            }
            return
        }
        val asrMissing = when (asrChoice) {
            AsrChoice.PARAKEET -> "缺少 Parakeet 模型"
            AsrChoice.PARAKEET_QNN -> "缺少 Parakeet NPU 模型"
            AsrChoice.SENSEVOICE -> "缺少 SenseVoice 模型"
            AsrChoice.AUTO -> "缺少语音模型"
        }
        modelBannerText.text = if (models.hasMt) {
            "$asrMissing · 点击切换语音引擎"
        } else {
            "缺少翻译模型 · 点击加载模型包"
        }
    }

    private fun updateCaptionChips() {
        if (!::chipAsr.isInitialized || !playerVisible) return
        val spec = models.resolveAsr(asrChoice)
        if (!captionsOn) {
            chipAsr.text = "字幕 关"
            chipAsr.setTextColor(dimColor())
        } else if (spec == null) {
            chipAsr.text = when (asrChoice) {
                AsrChoice.PARAKEET -> "Parakeet 未导入"
                AsrChoice.PARAKEET_QNN -> "Parakeet NPU 未导入"
                AsrChoice.SENSEVOICE -> "SenseVoice 未导入"
                AsrChoice.AUTO -> "语音 未导入"
            }
            chipAsr.setTextColor(warnColor())
        } else if (preMode) {
            if (preDone) {
                if (preReadyCount > 0) { chipAsr.text = "字幕 就绪"; chipAsr.setTextColor(accentColor()) }
                else { chipAsr.text = "无语音"; chipAsr.setTextColor(dimColor()) }
            } else if (preprocessor == null) {
                chipAsr.text = "语音 待机"
                chipAsr.setTextColor(dimColor())
            }
        } else if (asrEngine == null) {
            chipAsr.text = "语音 待机"
            chipAsr.setTextColor(dimColor())
        }
        when {
            !models.hasMt -> { chipMt.text = "翻译 未导入"; chipMt.setTextColor(warnColor()) }
            !translationOn -> { chipMt.text = "翻译 关"; chipMt.setTextColor(dimColor()) }
            serverState == MtState.READY -> { chipMt.text = "翻译 就绪"; chipMt.setTextColor(accentColor()) }
            serverState == MtState.LOADING -> { chipMt.text = "翻译 加载中"; chipMt.setTextColor(dimColor()) }
            serverState == MtState.ERROR -> { chipMt.text = "翻译 出错"; chipMt.setTextColor(warnColor()) }
            else -> { chipMt.text = "翻译 待机"; chipMt.setTextColor(dimColor()) }
        }
        refreshSrtReadyIndicator()
    }

    private fun pickMedia() {
        try {
            val i = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "*/*"
                putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("video/*", "audio/*"))
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
            }
            startActivityForResult(i, REQ_PICK_MEDIA)
        } catch (t: Throwable) {
            toast("无法打开文件选择器：${t.message}")
        }
    }

    private fun pickModelPack() {
        if (importing) return
        try {
            val i = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "*/*"
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivityForResult(i, REQ_IMPORT_PACK)
        } catch (t: Throwable) {
            toast("无法打开文件选择器：${t.message}")
        }
    }

    // ==================== 网络链接与 SMB 入口 ====================

    private fun showUrlDialog() {
        val input = EditText(this).apply {
            hint = "https://… 支持 mp4 / m3u8 / mpd"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setSingleLine(true)
            setText(prefs.getString(KEY_LAST_URL, ""))
            setSelection(text.length)
        }
        val wrap = FrameLayout(this).apply {
            setPadding(dp(20), dp(6), dp(20), 0)
            addView(input, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle("打开链接")
            .setView(wrap)
            .setPositiveButton("播放", null)
            .setNegativeButton("取消", null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val url = input.text.toString().trim()
                if (url.isEmpty()) {
                    toast("请输入链接")
                    return@setOnClickListener
                }
                val uri = try {
                    Uri.parse(url)
                } catch (_: Throwable) {
                    null
                }
                val scheme = uri?.scheme?.lowercase()
                if (uri == null || (scheme != "http" && scheme != "https") || uri.host.isNullOrBlank()) {
                    toast("请输入 http:// 或 https:// 开头的地址")
                    return@setOnClickListener
                }
                prefs.edit().putString(KEY_LAST_URL, url).apply()
                dialog.dismiss()
                val title = uri.lastPathSegment?.takeIf { it.isNotBlank() } ?: uri.host.orEmpty()
                openMedia(uri, title, 0L)
            }
        }
        dialog.show()
    }

    private fun openSmbBrowser() {
        startActivityForResult(SmbBrowserActivity.createIntent(this), REQ_SMB)
    }

    private fun openJellyfinBrowser() {
        startActivityForResult(JellyfinBrowserActivity.createIntent(this), REQ_JELLYFIN)
    }

    private fun openJellyfinLogin(serverUrl: String) {
        startActivityForResult(
            JellyfinBrowserActivity.createIntent(this, prefillServer = serverUrl, openLogin = true),
            REQ_JELLYFIN,
        )
    }

    private fun openSmbConnect(host: String, shareDir: String) {
        startActivityForResult(
            SmbBrowserActivity.createIntent(this, prefillHost = host, prefillShare = shareDir, openConnect = true),
            REQ_SMB,
        )
    }

    private fun isLocalOfflineUri(uri: Uri): Boolean {
        val scheme = uri.scheme?.lowercase()
        if (scheme == "http" || scheme == "https") {
            // Jellyfin Direct Play stream: seekable HTTP file, pre-generated offline.
            return JellyfinClient.isDirectPlayUri(this, uri)
        }
        return scheme == null || scheme == "file" || scheme == "content" || scheme == "smb"
    }

    private fun refreshModelUi() {
        val asrSpec = models.resolveAsr(asrChoice)
        val asrSize = when (asrSpec?.type) {
            AsrEngineType.SENSEVOICE -> models.asrModel.length()
            AsrEngineType.PARAKEET -> models.parakeetModel.length()
            AsrEngineType.PARAKEET_QNN -> models.parakeetQnnBytes
            null -> if (asrChoice == AsrChoice.PARAKEET_QNN && models.hasParakeetQnn) models.parakeetQnnBytes else 0L
        }
        val asrText = if (asrSpec != null) "${asrSpec.displayName}（${mb(asrSize)}）" else "未导入"
        val mtText = if (models.hasMt) "${BuildConfig.MT_DISPLAY_NAME}（${mb(models.mtModel.length())}）" else "未导入"
        val speakerText = (if (models.hasSpeaker) " · 声纹已就绪" else " · 声纹未导入") +
            if (qnnSupported) (if (models.hasParakeetQnn) " · NPU 已就绪" else " · NPU 未导入") else ""
        modelStatus.text = when {
            asrSpec != null && models.hasMt -> "语音 $asrText · 翻译 $mtText$speakerText"
            asrSpec != null -> "语音 $asrText 已就绪，还缺翻译模型"
            models.hasMt -> "翻译 $mtText 已就绪，还缺语音模型"
            !models.isModelPackReady -> {
                val miss = models.modelPackMissing
                if (miss.isEmpty()) "尚未加载模型包" else "尚未加载模型包（缺 ${miss.joinToString("、")}）"
            }
            else -> "选中的语音模型未导入"
        }
        engineStatus.text = when (server?.let { currentServerState() } ?: MtState.STOPPED) {
            MtState.READY -> "翻译引擎就绪 · ${server?.backendLabel}"
            MtState.LOADING -> "正在加载翻译引擎 · ${server?.backendLabel ?: "CPU"}…"
            MtState.ERROR -> "翻译引擎出错，点此重试：${server?.lastError.orEmpty().take(72)}"
            MtState.STOPPED -> if (models.hasMt) "翻译引擎按需加载，点此预热" else "等待加载模型包"
        }
        engineStatus.setTextColor(if (serverState == MtState.ERROR) warnColor() else accentColor())
        updateRecentUi()
        updateModelBanner()
        refreshSettingsUi()
        updateAsrButton()
        updateTargetButton()
        updateCaptionChips()
    }

    @Volatile private var serverState = MtState.STOPPED
    private fun currentServerState(): MtState = serverState

    private fun ensureServer() {
        if (!models.hasMt || server != null) return
        var created: TranslationEngine? = null
        val s = EngineFactory.create(this, models.mtModel.absolutePath) { state, detail, backend ->
            runOnUiThread {
                // Ignore delayed callbacks from a stopped/replaced engine instance.
                if (server == null || server !== created) return@runOnUiThread
                serverState = state
                if (!isFinishing && !isDestroyed) onServerState(state, detail, backend)
            }
        }
        created = s
        server = s
        s.start()
    }

    private fun restartServer() {
        if (!models.hasMt) {
            toast("请先加载模型包")
            return
        }
        server?.stop()
        server = null
        serverState = MtState.STOPPED
        ensureServer()
    }

    private fun onServerState(state: MtState, detail: String, backend: String) {
        if (playerVisible) {
            val effective = translationOn && models.hasMt
            when (state) {
                MtState.READY -> if (effective) { chipMt.text = "翻译 就绪"; chipMt.setTextColor(accentColor()) } else { chipMt.text = "翻译 关"; chipMt.setTextColor(dimColor()) }
                MtState.LOADING -> if (effective) { chipMt.text = "翻译 加载中"; chipMt.setTextColor(dimColor()) } else { chipMt.text = "翻译 关"; chipMt.setTextColor(dimColor()) }
                MtState.ERROR -> if (effective) { chipMt.text = "翻译 出错"; chipMt.setTextColor(warnColor()) } else { chipMt.text = "翻译 关"; chipMt.setTextColor(dimColor()) }
                MtState.STOPPED -> if (effective) { chipMt.text = "翻译 待机"; chipMt.setTextColor(dimColor()) } else { chipMt.text = "翻译 关"; chipMt.setTextColor(dimColor()) }
            }
        }
        if (!::modelStatus.isInitialized) return
        engineStatus.text = when (state) {
            MtState.READY -> "翻译引擎就绪 · ${server?.backendLabel}"
            MtState.LOADING -> "正在加载翻译引擎 · ${server?.backendLabel ?: "CPU"}…"
            MtState.ERROR -> "翻译引擎出错，点此重试：${detail.take(72)}"
            MtState.STOPPED -> "翻译引擎按需加载，点此预热"
        }
        engineStatus.setTextColor(if (state == MtState.ERROR) warnColor() else accentColor())
        if (!importing) refreshModelUi()
        if (state == MtState.READY) warmUpTranslationIfNeeded()
        if (state == MtState.ERROR && !playerVisible) toastOnce("翻译引擎不可用：${detail.take(120)}")
    }

    private fun setImportBusy(busy: Boolean) {
        btnImportAsr.isEnabled = !busy
        btnImportParakeet.isEnabled = !busy
        btnImportParakeetQnn.isEnabled = !busy && qnnSupported
        btnImportMt.isEnabled = !busy
        btnRecheck.isEnabled = !busy
        btnOpen.isEnabled = !busy
        btnOpenUrl.isEnabled = !busy
        btnOpenSmb.isEnabled = !busy
        btnOpenJellyfin.isEnabled = !busy
        val alpha = if (busy) 0.45f else 1f
        listOf<View>(
            btnImportAsr, btnImportParakeet, btnImportParakeetQnn, btnImportMt, btnRecheck,
            btnOpen, btnOpenUrl, btnOpenSmb, btnOpenJellyfin,
        ).forEach { it.alpha = alpha }
    }

    private fun startModelPackImport(uri: Uri) {
        if (importing) return
        importing = true
        setImportBusy(true)
        importProgress.visibility = View.VISIBLE
        importProgress.isIndeterminate = true
        importProgress.progress = 0
        val hadServer = server != null
        Thread({
            var ok = false
            var message = ""
            var error = ""
            var lastUiAt = 0L
            try {
                runOnUiThread {
                    modelStatus.text = "正在加载模型包…"
                    engineStatus.text = "正在校验并解压，请保持应用在前台"
                }
                message = models.importModelPack(uri) { done, total, label ->
                    val now = android.os.SystemClock.elapsedRealtime()
                    if (done < total && now - lastUiAt < 120L) return@importModelPack
                    lastUiAt = now
                    val pct = if (total > 0L) ((done * 100L) / total).toInt().coerceIn(0, 100) else 0
                    runOnUiThread {
                        if (!importing) return@runOnUiThread
                        importProgress.isIndeterminate = total <= 0L
                        importProgress.progress = pct
                        modelStatus.text = if (total > 0L) {
                            "正在加载模型包 $pct% · $label（${mb(done)} / ${mb(total)}）"
                        } else {
                            "正在加载模型包 · $label"
                        }
                    }
                }
                ok = true
            } catch (t: Throwable) {
                error = t.message ?: "未知错误"
                Log.e(TAG, "model pack import failed", t)
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                importing = false
                setImportBusy(false)
                importProgress.visibility = View.GONE
                importProgress.isIndeterminate = false
                if (ok) {
                    AsrSessionCache.clear()
                    lastWarmedAsrKey = ""
                    invalidateTimelineCache()
                    if (hadServer) restartServer()
                    coordinator.setTranslationEnabled(translationOn && models.hasMt)
                    toast("$message，可删除下载的模型包释放空间")
                    if (playerVisible && preMode && captionsOn && translationOn) {
                        ensureServer()
                        schedulePreRestart(160)
                    } else if (!playerVisible) {
                        main.postDelayed({ warmUpModels() }, 250L)
                    }
                } else {
                    Log.w(TAG, "model pack import rejected: $error")
                    toast("加载失败：$error")
                }
                refreshModelUi()
                refreshSettingsUi()
            }
        }, "import-model-pack").apply { isDaemon = true }.start()
    }

    // ==================== 最近播放 ====================

    private data class RecentItem(val uri: String, val name: String, val posMs: Long, val at: Long)

    private fun loadRecents(): MutableList<RecentItem> {
        val out = ArrayList<RecentItem>()
        try {
            val arr = JSONArray(prefs.getString(KEY_RECENTS, "[]"))
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val u = o.optString("uri")
                if (u.isEmpty()) continue
                out.add(RecentItem(u, o.optString("name", "视频"), o.optLong("pos", 0L), o.optLong("at", 0L)))
            }
        } catch (_: Exception) {
        }
        return out
    }

    private fun persistRecents(list: List<RecentItem>) {
        val arr = JSONArray()
        for (r in list.take(8)) {
            arr.put(JSONObject().apply {
                put("uri", r.uri)
                put("name", r.name)
                put("pos", r.posMs)
                put("at", r.at)
            })
        }
        prefs.edit().putString(KEY_RECENTS, arr.toString()).apply()
    }

    private fun rememberCurrent() {
        val uri = currentUriString ?: return
        if (::player.isInitialized && playerVisible && player.playbackState == Player.STATE_IDLE && player.duration <= 0L) return
        var pos = if (::player.isInitialized && playerVisible) player.currentPosition.coerceAtLeast(0) else lastRequestedPos
        val dur = if (::player.isInitialized && playerVisible) player.duration else 0L
        // Watching to (almost) the end should restart from the beginning next time.
        if (dur > 0 && (pos >= dur - 3000L || pos * 100L >= dur * 98L)) pos = 0L
        Log.d(TAG, "remember pos=$pos dur=$dur visible=$playerVisible")
        val list = loadRecents()
        list.removeAll { it.uri == uri }
        list.add(0, RecentItem(uri, currentTitle.ifBlank { "视频" }, pos, System.currentTimeMillis()))
        persistRecents(list)
        lastProgressSaveAt = SystemClock.elapsedRealtime()
    }

    private fun forgetRecent(uri: String): Boolean {
        val list = loadRecents()
        val removed = list.removeAll { it.uri == uri }
        if (removed) {
            persistRecents(list)
            updateRecentUi()
        }
        return removed
    }

    private fun updateRecentUi() {
        if (!::recentContainer.isInitialized) return
        recentContainer.removeAllViews()
        val list = loadRecents()
        recentEmpty.visibility = if (list.isEmpty()) View.VISIBLE else View.GONE
        btnClearRecents.visibility = if (list.isEmpty()) View.GONE else View.VISIBLE
        for (item in list) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(12), dp(10), dp(12), dp(10))
                background = ContextCompat.getDrawable(this@MainActivity, R.drawable.bg_card_row)
                setOnClickListener { openRecent(item) }
                setOnLongClickListener { confirmDeleteRecent(item); true }
            }
            val badge = ImageView(this).apply {
                setImageResource(R.drawable.ic_play_24)
                imageTintList = ColorStateList.valueOf(ContextCompat.getColor(this@MainActivity, R.color.on_accent))
                setPadding(dp(8), dp(8), dp(8), dp(8))
                background = ContextCompat.getDrawable(this@MainActivity, R.drawable.bg_play_badge)
            }
            val texts = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
            }
            val title = TextView(this).apply {
                text = item.name
                setTextColor(Color.parseColor("#F4F6FA"))
                textSize = 14.5f
                setTypeface(null, Typeface.BOLD)
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
            }
            val recentUri = Uri.parse(item.uri)
            val tag = when (recentUri.scheme?.lowercase()) {
                "smb" -> "SMB 共享"
                "http", "https" -> if (JellyfinServerStore.ownsUri(this, recentUri)) "Jellyfin" else "网络链接"
                else -> "本地文件"
            }
            val meta = TextView(this).apply {
                text = if (item.posMs <= 0L) "$tag · 从头播放" else "$tag · 上次看到 ${formatTime(item.posMs)}"
                setTextColor(Color.parseColor("#8E9AAE"))
                textSize = 12f
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
            }
            texts.addView(title)
            texts.addView(meta)
            row.addView(badge, LinearLayout.LayoutParams(dp(36), dp(36)))
            row.addView(texts, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(12)
            })
            val lp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            lp.topMargin = dp(8)
            recentContainer.addView(row, lp)
        }
    }

    private fun confirmDeleteRecent(item: RecentItem) {
        AlertDialog.Builder(this)
            .setTitle("删除播放记录")
            .setMessage("只删除这条记录，不会删除文件。")
            .setPositiveButton("删除") { _, _ ->
                val list = loadRecents()
                list.removeAll { it.uri == item.uri }
                persistRecents(list)
                updateRecentUi()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun confirmClearRecents() {
        if (loadRecents().isEmpty()) return
        AlertDialog.Builder(this)
            .setTitle("清空播放记录")
            .setMessage("只清空播放记录，不会删除视频或模型文件。")
            .setPositiveButton("清空") { _, _ ->
                persistRecents(emptyList())
                updateRecentUi()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun openRecent(item: RecentItem) {
        try {
            val uri = Uri.parse(item.uri)
            val scheme = uri.scheme?.lowercase()
            if (scheme == "http" || scheme == "https") {
                val owner = JellyfinServerStore.serverUrlForUri(this, uri)
                if (owner != null && JellyfinServerStore.token(applicationContext, owner).isNullOrBlank()) {
                    openJellyfinLogin(owner)
                    return
                }
            }
            if (scheme == "smb") {
                val host = uri.authority.orEmpty()
                val current = SmbManager.current()
                if (current != null && current.host.equals(host, ignoreCase = true) && SmbManager.context() != null) {
                    openMedia(uri, item.name, item.posMs)
                    return
                }
                val profile = if (host.isNotBlank()) SmbServerStore.find(this, host) else null
                val hasSavedPassword = profile != null && SmbServerStore.hasSavedPassword(this, host)
                if (profile != null && (profile.guest || hasSavedPassword)) {
                    toast("正在连接 SMB…")
                    Thread({
                        val err = runCatching {
                            val password = if (profile.guest) {
                                ""
                            } else {
                                SmbServerStore.rememberedPassword(applicationContext, profile.host)
                                    ?: throw IllegalStateException("已保存的 SMB 密码不可用")
                            }
                            val previous = SmbManager.snapshot()
                            try {
                                SmbManager.setConnection(
                                    SmbConnection(
                                        host = profile.host,
                                        user = profile.user,
                                        password = password,
                                        domain = profile.domain,
                                        allowSmb1 = profile.allowSmb1,
                                    )
                                )
                                // Force a real round-trip so stale credentials fail here instead of on playback.
                                SmbManager.openFile(uri).length()
                            } catch (t: Throwable) {
                                SmbManager.restore(previous)
                                throw t
                            }
                        }.exceptionOrNull()
                        runOnUiThread {
                            if (isFinishing || isDestroyed) return@runOnUiThread
                            if (err == null) {
                                val shareDir = uri.path.orEmpty().trim('/').substringBeforeLast('/', "")
                                runCatching { SmbServerStore.touch(applicationContext, profile.host, shareDir) }
                                openMedia(uri, item.name, item.posMs)
                            } else {
                                Log.w(TAG, "SMB auto-connect failed, asking credentials", err)
                                val shareDir = uri.path.orEmpty().trim('/').substringBeforeLast('/', "")
                                openSmbConnect(host, shareDir)
                            }
                        }
                    }, "smb-auto-connect").start()
                    return
                }
                val sharePath = uri.path.orEmpty().trim('/').substringBeforeLast('/', "")
                openSmbConnect(host, sharePath)
                return
            }
            openMedia(uri, item.name, item.posMs)
        } catch (t: Throwable) {
            toast("无法打开该记录：${t.message}")
        }
    }

    // ==================== 播放器初始化与媒体打开 ====================

    private fun setupPlayer() {
        tap = PcmTap()
        tapProcessor = PcmTapAudioProcessor(tap)
        val renderersFactory = object : DefaultRenderersFactory(this) {
            override fun buildAudioSink(
                context: Context,
                enableFloatOutput: Boolean,
                enableAudioTrackPlaybackParams: Boolean,
            ): AudioSink {
                return DefaultAudioSink.Builder(context)
                    .setAudioProcessorChain(DefaultAudioSink.DefaultAudioProcessorChain(tapProcessor))
                    .build()
            }
        }
        val dataSourceFactory = AppDataSourceFactory(this) { uri ->
            JellyfinServerStore.authHeadersForUri(applicationContext, uri)
        }
        val mediaSourceFactory = DefaultMediaSourceFactory(dataSourceFactory)
            .setLiveTargetOffsetMs(1500L)
            .setLiveMinOffsetMs(800L)
            .setLiveMaxOffsetMs(5000L)
        // Shorter startup/rebuffer thresholds help URL/HLS/DASH live streams start and
        // recover faster; max buffer stays moderate so a live stream does not drift.
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(2000, 12_000, 550, 900)
            .setPrioritizeTimeOverSizeThresholds(true)
            .build()
        player = ExoPlayer.Builder(this, renderersFactory)
            .setMediaSourceFactory(mediaSourceFactory)
            .setLoadControl(loadControl)
            .build()
        val attrs = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
            .build()
        player.setAudioAttributes(attrs, true)
        player.setHandleAudioBecomingNoisy(true)
        player.addListener(this)
        playerView.player = player

        btnBack.setOnClickListener { closePlayer() }
        btnLog.setOnClickListener { showLogDialog() }
        btnOrientation.setOnClickListener { toggleOrientation() }
        btnPlay.setOnClickListener { togglePlay() }
        btnPlayBig.setOnClickListener { togglePlay() }
        btnBack10.setOnClickListener { seekBy(-10_000) }
        btnFwd10.setOnClickListener { seekBy(10_000) }
        btnAsr.setOnClickListener { cycleCaptionMode() }
        btnTarget.setOnClickListener { showTargetPicker() }
        btnTarget.setOnLongClickListener { openSettings(); true }
        btnResize.setOnClickListener { cycleResize() }
        chipMt.setOnClickListener {
            if (server?.isReady == true) toast("翻译引擎就绪：${server?.backendLabel}")
            else restartServer()
        }
        chipAsr.setOnClickListener {
            val spec = models.resolveAsr(asrChoice)
            toast(spec?.let { "语音识别：${it.displayName}" } ?: "语音模型未导入，请在设置中导入")
        }

        seekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (!fromUser) return
                userSeeking = true
                val dur = player.duration
                if (dur > 0) timeCurrent.text = formatTime(progress.toLong() * dur / 1000L)
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {
                userSeeking = true
                seekDragResume = player.isPlaying || (preGateActive && preGateAutoPlay)
                if (player.isPlaying) player.pause()
                main.removeCallbacks(hideRunnable)
            }

            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                userSeeking = false
                val dur = player.duration
                val target = if (dur > 0 && seekBar != null) {
                    seekBar.progress.toLong() * dur / 1000L
                } else {
                    player.currentPosition.coerceAtLeast(0)
                }
                if (dur > 0 && seekBar != null) player.seekTo(target)
                onUserSeek(target, seekDragResume)
                showControls(true)
            }
        })
    }

    private fun setupGestures() {
        gestureDetector = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                if (!playerVisible || settingsVisible) return false
                toggleControls()
                return true
            }

            override fun onDoubleTap(e: MotionEvent): Boolean {
                if (!playerVisible || settingsVisible) return false
                if (e.x < playerView.width / 2f) seekBy(-10_000) else seekBy(10_000)
                return true
            }
        })
        playerView.setOnTouchListener { _, e ->
            gestureDetector?.onTouchEvent(e)
            if (!playerVisible || settingsVisible) return@setOnTouchListener true
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    gestureMode = 0
                    gestureStartX = e.x
                    gestureStartY = e.y
                    gestureStartPos = player.currentPosition.coerceAtLeast(0)
                    gestureTargetPos = gestureStartPos
                    userSeeking = false
                }
                MotionEvent.ACTION_MOVE -> {
                    if (gestureMode == 0) {
                        val dx = e.x - gestureStartX
                        val dy = e.y - gestureStartY
                        if (abs(dx) > touchSlop || abs(dy) > touchSlop) {
                            gestureMode = when {
                                abs(dx) > abs(dy) && player.duration > 0 -> 1
                                gestureStartX < playerView.width / 2f -> 2
                                else -> 3
                            }
                            when (gestureMode) {
                                1 -> {
                                    gestureSeekResume = player.isPlaying || (preGateActive && preGateAutoPlay)
                                    if (player.isPlaying) player.pause()
                                    userSeeking = true
                                    main.removeCallbacks(hideRunnable)
                                }
                                2 -> {
                                    val lp = window.attributes
                                    gestureStartValue = if (lp.screenBrightness >= 0f) lp.screenBrightness else 0.5f
                                }
                                3 -> {
                                    val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
                                    gestureMaxVolume = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
                                    gestureStartValue = am.getStreamVolume(AudioManager.STREAM_MUSIC).toFloat() / gestureMaxVolume
                                }
                            }
                        }
                    }
                    val h = playerView.height.coerceAtLeast(1).toFloat()
                    val w = playerView.width.coerceAtLeast(1).toFloat()
                    when (gestureMode) {
                        1 -> {
                            val dur = player.duration
                            if (dur > 0) {
                                val dx = e.x - gestureStartX
                                gestureTargetPos = (gestureStartPos + (dx / w * 120_000f).toLong()).coerceIn(0L, dur)
                                timeCurrent.text = formatTime(gestureTargetPos)
                                seekBar.progress = (gestureTargetPos * 1000L / dur).toInt()
                                showGestureHint("${formatTime(gestureTargetPos)} / ${formatTime(dur)}")
                            }
                        }
                        2 -> {
                            val dy = e.y - gestureStartY
                            val v = (gestureStartValue - dy / h * 1.2f).coerceIn(0.05f, 1f)
                            val lp = window.attributes
                            lp.screenBrightness = v
                            window.attributes = lp
                            showGestureHint("亮度 ${(v * 100).roundToInt()}%")
                        }
                        3 -> {
                            val dy = e.y - gestureStartY
                            val v = (gestureStartValue - dy / h * 1.2f).coerceIn(0f, 1f)
                            val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
                            am.setStreamVolume(AudioManager.STREAM_MUSIC, (v * gestureMaxVolume).roundToInt(), 0)
                            showGestureHint("音量 ${(v * 100).roundToInt()}%")
                        }
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (gestureMode == 1) {
                        userSeeking = false
                        if (e.actionMasked == MotionEvent.ACTION_UP) {
                            player.seekTo(gestureTargetPos)
                            onUserSeek(gestureTargetPos, gestureSeekResume)
                            showControls(true)
                        } else {
                            if (gestureSeekResume && !preGateActive && !player.isPlaying &&
                                player.playbackState != Player.STATE_ENDED
                            ) {
                                player.play()
                            }
                            updatePlaybackUi()
                        }
                    }
                    gestureMode = 0
                    main.postDelayed({ if (gestureMode == 0) gestureHint.visibility = View.GONE }, 450)
                }
            }
            true
        }
    }

    private fun showGestureHint(text: String) {
        gestureHint.text = text
        gestureHint.visibility = View.VISIBLE
    }

    private fun handleViewIntent(intent: Intent?) {
        if (intent == null || intent.action != Intent.ACTION_VIEW) return
        val uri = intent.data ?: return
        val scheme = uri.scheme?.lowercase()
        if (scheme != "content" && scheme != "file") return
        // Permission is already attached to this intent; keep it if possible.
        try {
            val take = intent.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION
            if (take != 0 && scheme == "content") {
                contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        } catch (_: Exception) {
        }
        openMedia(uri, displayName(uri), 0L)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.action == Intent.ACTION_VIEW) handleViewIntent(intent)
    }

    private fun displayName(uri: Uri): String {
        var name = uri.lastPathSegment ?: "视频"
        if (uri.scheme == "content") {
            try {
                contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                    if (c.moveToFirst()) {
                        val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        if (idx >= 0) c.getString(idx)?.let { name = it }
                    }
                }
            } catch (_: Exception) {
            }
        } else {
            name = uri.lastPathSegment?.substringAfterLast('/') ?: name
        }
        return name
    }

    private fun openMedia(uri: Uri, title: String, startPosMs: Long) {
        if (playerVisible) rememberCurrent()
        if (aboutVisible) {
            aboutVisible = false
            aboutRoot.visibility = View.GONE
        }
        if (settingsVisible) {
            settingsVisible = false
            resumeAfterSettings = false
            settingsRoot.visibility = View.GONE
        }
        currentUriString = uri.toString()
        currentTitle = title
        lastRequestedPos = startPosMs.coerceAtLeast(0)
        lastProgressSaveAt = SystemClock.elapsedRealtime()
        playerTitle.text = title
        resetCaptionPipelineForNewMedia()
        captionHud.visibility = View.GONE
        gestureHint.visibility = View.GONE
        lastCaptionSource = ""
        lastCaptionTranslation = ""
        lastCaptionLabel = ""

        homeRoot.visibility = View.GONE
        playerRoot.visibility = View.VISIBLE
        playerVisible = true
        tap.clear()
        hasAudioTrack = true

        val spec = models.resolveAsr(asrChoice)
        val canPreprocess = isLocalOfflineUri(uri)
        val gate = captionsOn && spec != null && canPreprocess
        isLocalOfflineMedia = canPreprocess
        if (translationOn && models.hasMt) ensureServer()
        coordinator.setTranslationEnabled(translationOn && models.hasMt)
        try {
            // Clear playWhenReady before prepare() so the very first frames cannot
            // slip out before the preprocessing gate is armed.
            if (gate) player.playWhenReady = false
            player.setMediaItem(MediaItem.fromUri(uri))
            if (lastRequestedPos > 0) player.seekTo(lastRequestedPos)
            player.prepare()
            if (gate) {
                // Hold playback briefly (at the start or at a saved resume point) so
                // pre-processing can produce the opening caption before audio starts.
                beginPreGate(PreGateKind.START, true, lastRequestedPos)
            } else {
                player.playWhenReady = true
            }
        } catch (t: Throwable) {
            Log.e(TAG, "open media failed", t)
            toast("无法播放：${t.message}")
            playerVisible = false
            stopCaptionPipeline(clearTimeline = true)
            preMode = false
            preDone = false
            isLocalOfflineMedia = false
            currentUriString = null
            currentTitle = ""
            try { player.clearMediaItems() } catch (_: Throwable) {}
            playerRoot.visibility = View.GONE
            exitImmersive()
            requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            showHome()
            return
        }

        enterImmersive()
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        landscapeMode = true
        btnOrientation.contentDescription = "切换为竖屏"
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        coordinator.setPlaybackActive(false)
        chipAsr.text = "语音 待机"
        chipAsr.setTextColor(dimColor())
        chipMt.text = if (models.hasMt && translationOn) {
            if (server?.isReady == true) "翻译 就绪" else "翻译 待机"
        } else if (!models.hasMt) "翻译 未导入" else "翻译 关"
        chipMt.setTextColor(
            when {
                !models.hasMt -> warnColor()
                !translationOn -> dimColor()
                server?.isReady == true -> accentColor()
                else -> dimColor()
            }
        )
        updateAsrButton()
        updateTargetButton()
        updateSettingsSummary()
        showControls(true)
        startTicker()
        if (spec == null) {
            chipAsr.text = when (asrChoice) {
                AsrChoice.PARAKEET -> "Parakeet 未导入"
                AsrChoice.PARAKEET_QNN -> "Parakeet NPU 未导入"
                AsrChoice.SENSEVOICE -> "SenseVoice 未导入"
                AsrChoice.AUTO -> "语音 未导入"
            }
            chipAsr.setTextColor(warnColor())
        } else if (!captionsOn) {
            chipAsr.text = "字幕 关"
            chipAsr.setTextColor(dimColor())
        } else {
            if (canPreprocess) {
                // Preferred: fast offline pre-processing of the local audio track.
                startPreprocessing(lastRequestedPos.coerceAtLeast(0), trimFuture = false)
            } else {
                // Network URL / SMB streams are decoded live; use the tap-based
                // streaming ASR + clause translation pipeline.
                preMode = false
                startAsrEngineIfNeeded()
            }
        }
    }

    private fun closePlayer() {
        if (!playerVisible) return
        rememberCurrent()
        // Mark the player inactive before clearing so Media3's ENDED/IDLE
        // callbacks during clearMediaItems cannot overwrite the saved progress.
        playerVisible = false
        main.removeCallbacks(preRestartRunnable)
        player.pause()
        player.clearMediaItems()
        stopCaptionPipeline(clearTimeline = true)
        coordinator.onSeek()
        coordinator.clearLog()
        coordinator.setPlaybackActive(false)
        preMode = false
        preDone = false
        preLog.clear()
        isLocalOfflineMedia = false
        buffering.visibility = View.GONE
        captionHud.visibility = View.GONE
        gestureHint.visibility = View.GONE
        lastCaptionSource = ""
        lastCaptionTranslation = ""
        lastCaptionLabel = ""
        main.removeCallbacks(hideRunnable)
        main.removeCallbacks(ticker)
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        exitImmersive()
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        currentUriString = null
        currentTitle = ""
        lastRequestedPos = 0L
        showHome()
        updateRecentUi()
    }

    private fun showHome() {
        playerRoot.visibility = View.GONE
        homeRoot.visibility = View.VISIBLE
        landscapeMode = false
    }

    private fun enterImmersive() {
        try {
            val controller = WindowCompat.getInsetsController(window, window.decorView)
            controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            controller.hide(WindowInsetsCompat.Type.systemBars())
        } catch (_: Exception) {
        }
    }

    private fun exitImmersive() {
        try {
            WindowCompat.getInsetsController(window, window.decorView).show(WindowInsetsCompat.Type.systemBars())
        } catch (_: Exception) {
        }
    }

    private fun toggleOrientation() {
        landscapeMode = !landscapeMode
        if (landscapeMode) {
            requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            btnOrientation.contentDescription = "切换为竖屏"
        } else {
            requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
            btnOrientation.contentDescription = "切换为横屏"
        }
        showControls(true)
    }

    private fun togglePlay() {
        if (!playerVisible) return
        if (preGateActive) {
            // Explicit user tap while waiting: skip the remaining wait.
            preGateAutoPlay = true
            releasePreGate("user", forcePlay = true)
            showControls(true)
            return
        }
        if (player.playbackState == Player.STATE_ENDED) {
            player.seekTo(0)
            // Route through the same pre-generation gate as a manual seek: if this
            // session started from a resume point > 0, captions for 0..start may be missing.
            onUserSeek(0L, resumeAfter = true)
        } else if (player.isPlaying) {
            player.pause()
        } else {
            player.play()
        }
        showControls(true)
    }

    private fun seekBy(deltaMs: Long) {
        if (!playerVisible) return
        val dur = player.duration
        if (dur <= 0) return
        val target = (player.currentPosition + deltaMs).coerceIn(0L, dur)
        val resume = player.isPlaying || (preGateActive && preGateAutoPlay)
        player.seekTo(target)
        onUserSeek(target, resume)
        updatePlaybackUi()
        gestureHint.text = if (deltaMs < 0) "-10 秒" else "+10 秒"
        gestureHint.visibility = View.VISIBLE
        main.removeCallbacks(hintRunnable)
        main.postDelayed(hintRunnable, 650)
        showControls(true)
    }

    private fun cycleResize() {
        val next = when (playerView.resizeMode) {
            AspectRatioFrameLayout.RESIZE_MODE_FIT -> AspectRatioFrameLayout.RESIZE_MODE_ZOOM
            AspectRatioFrameLayout.RESIZE_MODE_ZOOM -> AspectRatioFrameLayout.RESIZE_MODE_FILL
            else -> AspectRatioFrameLayout.RESIZE_MODE_FIT
        }
        playerView.resizeMode = next
        btnResize.text = when (next) {
            AspectRatioFrameLayout.RESIZE_MODE_ZOOM -> "裁剪"
            AspectRatioFrameLayout.RESIZE_MODE_FILL -> "拉伸"
            else -> "适应"
        }
        showControls(true)
    }

    private fun setTargetIndex(index: Int) {
        if (index !in TARGET_LANGS.indices) return
        if (index == targetIndex) {
            refreshSettingsUi()
            return
        }
        targetIndex = index
        coordinator.setTargetIndex(index)
        prefs.edit().putInt(KEY_TARGET, index).apply()
        updateTargetButton()
        updateSettingsSummary()
        refreshSettingsUi()
        toast("翻译目标：${TARGET_LANGS[index].promptName}")
        if (preMode && playerVisible && captionsOn && translationOn && models.hasMt) {
            // New target must be translated ahead of the playhead; debounce rapid switches.
            armSettingsGateIfResuming()
            schedulePreRestart(320)
        } else if (!playerVisible) {
            warmUpTranslationIfNeeded()
        }
    }

    /** If settings will auto-resume playback on close, hold that resume for a fresh caption. */
    private fun armSettingsGateIfResuming() {
        if (settingsVisible && resumeAfterSettings && preMode && captionsOn) {
            beginPreGate(PreGateKind.SETTINGS, true, player.currentPosition.coerceAtLeast(0L))
            player.playWhenReady = false
        }
    }

    private fun setAsrChoice(choice: AsrChoice) {
        val spec = models.resolveAsr(choice)
        if (spec == null) {
            toast(
                if (choice == AsrChoice.AUTO) "请先导入 SenseVoice 或 Parakeet 语音模型"
                else "请先导入 ${choice.label} 语音模型"
            )
            refreshSettingsUi()
            return
        }
        if (choice == asrChoice) {
            refreshSettingsUi()
            return
        }
        asrChoice = choice
        prefs.edit().putString(KEY_ASR_ENGINE, choice.key).apply()
        // Source clauses belong to the engine that produced them: drop the old
        // cache so the new engine generates its own timeline.
        invalidateTimelineCache()
        refreshSettingsUi()
        refreshModelUi()
        if (!playerVisible) warmUpModels()
        val qnnHint = if (choice == AsrChoice.PARAKEET_QNN && !models.parakeetQnnContextReady) {
            " · 首次加载需约 30 秒生成 NPU 缓存"
        } else ""
        toast("语音识别引擎：${spec?.displayName ?: "自动"}$qnnHint")
        if (playerVisible) {
            if (isLocalOfflineMedia) {
                if (captionsOn && spec != null) {
                    preMode = true
                    armSettingsGateIfResuming()
                    schedulePreRestart(80)
                }
            } else if (captionsOn && spec != null) {
                stopAsrEngine()
                coordinator.onSeek()
                coordinator.setPlaybackActive(player.isPlaying && player.playbackState != Player.STATE_BUFFERING)
                chipAsr.text = "语音 加载中"
                chipAsr.setTextColor(dimColor())
                main.postDelayed({
                    if (playerVisible && captionsOn && !preMode && asrEngine == null) startAsrEngineIfNeeded()
                }, 180)
            }
        }
        updateModelBanner()
        updateCaptionChips()
    }

    /** 播放器底部模式按钮：仅原文 → 原文+译文 → 仅译文 循环；字幕关闭时首次点击重新开启。 */
    private fun cycleCaptionMode() {
        if (!captionsOn) {
            setCaptionsEnabled(true)
            return
        }
        val next = when (captionMode) {
            CaptionMode.SOURCE -> CaptionMode.BILINGUAL
            CaptionMode.BILINGUAL -> CaptionMode.TRANSLATION
            CaptionMode.TRANSLATION -> CaptionMode.SOURCE
        }
        setCaptionMode(next)
    }

    /** Player-bar target button: tap picks the translation target language, long-press opens settings. */
    private fun showTargetPicker() {
        if (!models.hasMt) {
            toast("请先在设置中导入翻译模型")
            return
        }
        val labels = TARGET_LANGS.map { it.label }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("翻译目标语言")
            .setSingleChoiceItems(labels, targetIndex) { dialog, which ->
                dialog.dismiss()
                setTargetIndex(which)
            }
            .show()
    }

    private fun setCaptionMode(mode: CaptionMode) {
        if (mode != CaptionMode.SOURCE && !models.hasMt) {
            toast("请先在设置中导入翻译模型")
            updateAsrButton()
            updateTargetButton()
            refreshSettingsUi()
            updateCaptionChips()
            return
        }
        if (mode == captionMode) {
            updateAsrButton()
            updateTargetButton()
            refreshSettingsUi()
            return
        }
        val prevNeedsTranslation = translationOn
        captionMode = mode
        prefs.edit()
            .putString(KEY_CAPTION_MODE, mode.key)
            .putBoolean(KEY_TRANSLATE, translationOn)
            .apply()
        val nowNeedsTranslation = translationOn
        if (prevNeedsTranslation != nowNeedsTranslation) {
            coordinator.setTranslationEnabled(nowNeedsTranslation && models.hasMt)
            if (nowNeedsTranslation) ensureServer()
            if (playerVisible && !preMode) restartLiveAsrIfThreadsChanged()
        }
        updateAsrButton()
        updateTargetButton()
        updateSettingsSummary()
        refreshSettingsUi()
        if (playerVisible) {
            if (preMode) {
                // Force the active card to redraw with the new mode's source/translation lines.
                activeTimedId = -1
                activeTimed = null
                if (captionsOn) updateTimedCaption(player.currentPosition.coerceAtLeast(0))
            } else if (lastCaptionSource.isNotEmpty()) {
                renderCaption(lastCaptionSource, lastCaptionTranslation, lastCaptionLabel)
            }
            updateCaptionChips()
        } else if (lastCaptionSource.isNotEmpty()) {
            renderCaption(lastCaptionSource, lastCaptionTranslation, lastCaptionLabel)
        }
        toast("字幕模式：${mode.label}")
        if (prevNeedsTranslation != nowNeedsTranslation && nowNeedsTranslation && preMode && playerVisible && captionsOn) {
            // Re-generate ahead of the playhead with translation switched back on.
            if (settingsVisible) {
                armSettingsGateIfResuming()
            } else if (player.isPlaying) {
                // Toggled from the player bar mid-playback: hold the picture until
                // the translated timeline from here is ready instead of running blind.
                player.pause()
                player.playWhenReady = false
                beginPreGate(PreGateKind.TOGGLE, true, player.currentPosition.coerceAtLeast(0L))
                hideCaptionImmediate()
                showControls(false)
            }
            schedulePreRestart(180)
        }
        if (playerVisible) showControls(true)
    }

    private fun toggleCaptions() {
        setCaptionsEnabled(!captionsOn)
    }

    private fun setCaptionsEnabled(enabled: Boolean) {
        if (enabled == captionsOn) {
            updateAsrButton()
            refreshSettingsUi()
            return
        }
        if (enabled) {
            val spec = models.resolveAsr(asrChoice)
            if (spec == null) {
                toast(
                    when (asrChoice) {
                        AsrChoice.PARAKEET -> "请先在设置中导入 Parakeet v3 语音模型"
                        AsrChoice.PARAKEET_QNN -> "请先在设置中导入 Parakeet v3 NPU 模型"
                        AsrChoice.SENSEVOICE -> "请先在设置中导入 SenseVoice 语音模型"
                        AsrChoice.AUTO -> "请先在设置中导入语音模型"
                    }
                )
                refreshSettingsUi()
                return
            }
            captionsOn = true
            prefs.edit().putBoolean(KEY_CAPTIONS, true).apply()
            updateAsrButton()
            updateSettingsSummary()
            refreshSettingsUi()
            if (playerVisible) {
                if (isLocalOfflineMedia) {
                    // Even if playback originally started with captions off, a local
                    // file should use the offline preprocessor rather than live tap ASR.
                    val pos = player.currentPosition.coerceAtLeast(0)
                    val wantPlay = player.isPlaying ||
                        (preGateActive && preGateAutoPlay) ||
                        (settingsVisible && resumeAfterSettings)
                    if (player.isPlaying) player.pause()
                    preMode = true
                    activeTimedId = -1
                    activeTimed = null
                    hideCaptionImmediate()
                    if (wantPlay) {
                        // Do not let audio run ahead before the first caption exists.
                        beginPreGate(PreGateKind.TOGGLE, true, pos)
                        player.playWhenReady = false
                        if (!settingsVisible) {
                            showControls(false)
                        }
                    }
                    startPreprocessing(pos, trimFuture = true)
                } else {
                    preMode = false
                    coordinator.setPlaybackActive(player.isPlaying && player.playbackState != Player.STATE_BUFFERING)
                    chipAsr.text = "语音 加载中"
                    chipAsr.setTextColor(dimColor())
                    startAsrEngineIfNeeded()
                }
            }
        } else {
            val wasAutoGated = preGateActive && preGateAutoPlay
            captionsOn = false
            prefs.edit().putBoolean(KEY_CAPTIONS, false).apply()
            if (playerVisible) {
                stopCaptionPipeline(clearTimeline = true)
                coordinator.onSeek()
                coordinator.setPlaybackActive(false)
                captionHud.visibility = View.GONE
                chipAsr.text = "字幕 关"
                chipAsr.setTextColor(dimColor())
                // Turning subtitles off must not leave the video stuck in a wait gate.
                if (wasAutoGated && !settingsVisible && !player.isPlaying) {
                    player.playWhenReady = true
                }
            }
            updateAsrButton()
            updateSettingsSummary()
            refreshSettingsUi()
            if (playerVisible) showControls(true)
        }
    }

    private fun startAsrEngineIfNeeded() {
        if (preMode) return
        val spec = models.resolveAsr(asrChoice) ?: run {
            chipAsr.text = "语音 未导入"
            chipAsr.setTextColor(warnColor())
            return
        }
        if (!playerVisible || !captionsOn || asrEngine != null) return
        // The translation engine is released in onStop; restart it for live playback.
        if (translationOn && models.hasMt) ensureServer()
        val gen = ++asrGeneration
        val listener = object : StreamingAsrListener {
            override fun onAsrState(state: AsrState, detail: String) {
                if (gen != asrGeneration) return
                runOnUiThread {
                    if (gen != asrGeneration) return@runOnUiThread
                    if (!playerVisible) return@runOnUiThread
                    when (state) {
                        AsrState.LOADING -> {
                            chipAsr.text = "语音 加载中"
                            chipAsr.setTextColor(dimColor())
                        }
                        AsrState.READY -> {
                            chipAsr.text = if (hasAudioTrack) "语音 就绪" else "无音轨"
                            chipAsr.setTextColor(if (hasAudioTrack) accentColor() else warnColor())
                        }
                        AsrState.ERROR -> {
                            chipAsr.text = "语音 出错"
                            chipAsr.setTextColor(warnColor())
                            toastOnce(detail)
                        }
                        AsrState.STOPPED -> {
                            chipAsr.text = "语音 待机"
                            chipAsr.setTextColor(dimColor())
                        }
                    }
                }
            }

            override fun onSpeechStart(seq: Int) {
                if (gen == asrGeneration) coordinator.onSpeechStart(seq)
            }

            override fun onAsrClause(seq: Int, clauseIndex: Int, text: String, lang: String, utteranceFinal: Boolean) {
                if (gen == asrGeneration) coordinator.onClause(seq, clauseIndex, text, lang, utteranceFinal)
            }

            override fun onAsrCancel() {
                if (gen == asrGeneration) coordinator.onCancel()
            }
        }
        val asrThreads = ThreadBudget.asrThreads(spec.type, translationOn && models.hasMt, models.hasMt)
        Log.i(TAG, "live ASR budget: " + ThreadBudget.describe(translationOn && models.hasMt, models.hasMt, spec.type))
        val engine = StreamingAsrEngine(tap, spec, listener, asrThreads)
        liveAsrThreads = asrThreads
        asrEngine = engine
        tap.enabled = true
        tap.clear()
        chipAsr.text = "语音 加载中"
        chipAsr.setTextColor(dimColor())
        engine.start()
    }

    private fun stopAsrEngine() {
        asrGeneration++
        tap.enabled = false
        val e = asrEngine
        asrEngine = null
        if (e != null) {
            Thread({ try { e.stop() } catch (_: Throwable) {} }, "asr-stop").start()
        }
        if (::chipAsr.isInitialized) {
            chipAsr.text = "语音 待机"
            chipAsr.setTextColor(dimColor())
        }
    }

    /** Restart live ASR only when the thread budget changed (e.g. MT toggled on Dimensity). */
    private fun restartLiveAsrIfThreadsChanged() {
        if (preMode || !playerVisible || !captionsOn) return
        val spec = models.resolveAsr(asrChoice) ?: return
        val want = ThreadBudget.asrThreads(spec.type, translationOn && models.hasMt, models.hasMt)
        if (asrEngine != null && want != liveAsrThreads) {
            Log.i(TAG, "live ASR threads changed $liveAsrThreads -> $want, restarting")
            stopAsrEngine()
            coordinator.onSeek()
            coordinator.setPlaybackActive(player.isPlaying && player.playbackState != Player.STATE_BUFFERING)
            chipAsr.text = "语音 加载中"
            chipAsr.setTextColor(dimColor())
            main.postDelayed({
                if (playerVisible && captionsOn && !preMode && asrEngine == null) startAsrEngineIfNeeded()
            }, 180)
        }
    }

    // ==================== 离线字幕预生成 ====================

    private fun resetCaptionPipelineForNewMedia() {
        cancelPreGate()
        main.removeCallbacks(preRestartRunnable)
        pendingRestartMs = -1L
        preGeneration++
        preprocessor?.stop()
        preprocessor = null
        preMode = false
        isLocalOfflineMedia = false
        timelineCache = null
        synchronized(preLock) { timedCaptions.clear() }
        preLog.clear()
        preIdSeq.set(0)
        activeTimedId = -1
        activeTimed = null
        preReadyCount = 0
        preDone = false
        preSessionStartMs = 0L
        hideCaptionImmediate()
        stopAsrEngine()
        tap.clear()
        coordinator.onSeek()
        coordinator.clearLog()
        coordinator.setPlaybackActive(false)
        refreshSrtReadyIndicator()
    }

    /** Stops decoding/ASR. Conversation history (preLog) is intentionally kept. */
    private fun stopCaptionPipeline(clearTimeline: Boolean = true) {
        cancelPreGate()
        main.removeCallbacks(preRestartRunnable)
        pendingRestartMs = -1L
        preGeneration++
        preprocessor?.stop()
        preprocessor = null
        if (clearTimeline) synchronized(preLock) { timedCaptions.clear() }
        activeTimedId = -1
        activeTimed = null
        preReadyCount = 0
        preDone = false
        hideCaptionImmediate()
        stopAsrEngine()
        refreshSrtReadyIndicator()
    }

    private fun translationNeededForPre(): Boolean {
        return playerVisible && preMode && captionsOn && models.resolveAsr(asrChoice) != null
    }

    private fun invalidateTimelineCache() {
        timelineCache?.clear()
        timelineCache = null
        synchronized(preLock) { timedCaptions.clear() }
        preLog.clear()
        preReadyCount = 0
        preDone = false
        activeTimedId = -1
        activeTimed = null
        hideCaptionImmediate()
        refreshSrtReadyIndicator()
    }

    /** Debounces target/engine/toggle changes so rapid taps don't stack preprocessors. */
    private fun schedulePreRestart(delayMs: Long, targetMs: Long? = null) {
        main.removeCallbacks(preRestartRunnable)
        pendingRestartMs = targetMs ?: -1L
        if (!playerVisible || !preMode || !captionsOn || models.resolveAsr(asrChoice) == null) {
            pendingRestartMs = -1L
            if (preGateActive) releasePreGate("restart-skipped")
            return
        }
        // Abandon the old preprocessing session before the debounce delay: a late
        // caption from it must not release the new seek gate or flash a stale target.
        preGeneration++
        preprocessor?.stop()
        preprocessor = null
        // The source timeline cache is kept: only the worker stops. Rebuild the
        // visible timeline for the current target so cached clauses show immediately.
        rebuildTimelineFromCache()
        activeTimedId = -1
        activeTimed = null
        preDone = timelineCache?.let { c ->
            val anchor = pendingRestartMs.takeIf { it >= 0L }
                ?: if (::player.isInitialized) player.currentPosition.coerceAtLeast(0L) else 0L
            c.coversToEof(anchor)
        } ?: false
        if (preGateActive) main.removeCallbacks(preGateRunnable)
        main.postDelayed(preRestartRunnable, delayMs.coerceAtLeast(0L))
    }

    /** Replaces timedCaptions/preLog from the source cache for the active target. */
    private fun rebuildTimelineFromCache() {
        val cache = timelineCache ?: return
        val target = TARGET_LANGS[targetIndex]
        val snap = cache.snapshot(target)
        synchronized(preLock) {
            timedCaptions.clear()
            timedCaptions.addAll(snap)
        }
        preLog.clear()
        for (c in snap) {
            preLog.add(
                CaptionEntry(
                    id = c.id,
                    startMs = c.startMs,
                    endMs = c.endMs,
                    source = c.source,
                    translation = c.translation,
                    targetCode = c.targetCode,
                    sentenceId = c.sentenceId,
                )
            )
        }
        preReadyCount = snap.size
        refreshSrtReadyIndicator()
    }

    /** Drops future history before regenerating captions from a new playback position. */
    private fun trimLogFrom(fromMs: Long) {
        val cutoff = fromMs.coerceAtLeast(0L) - 250L
        if (cutoff <= 0L) return
        preLog.removeAll { it.startMs >= cutoff }
    }

    /**
     * Starts offline caption work from [fromMs].
     *
     * Source ASR clauses are cached per media/engine; decoded audio ranges are
     * cached too, so a seek/replay/target change inside processed audio never
     * re-runs ASR. Missing translations for cached clauses are topped up by the
     * MT worker in playhead order, while ASR resumes at the processed frontier
     * (or becomes translation-only when EOF was already reached).
     */
    private fun startPreprocessing(fromMs: Long, trimFuture: Boolean = true, keepCaptionVisible: Boolean = false) {
        main.removeCallbacks(preRestartRunnable)
        pendingRestartMs = -1L
        if (!playerVisible || !captionsOn) {
            if (preGateActive) releasePreGate("inactive")
            return
        }
        val spec = models.resolveAsr(asrChoice) ?: run {
            chipAsr.text = when (asrChoice) {
                AsrChoice.PARAKEET -> "Parakeet 未导入"
                AsrChoice.PARAKEET_QNN -> "Parakeet NPU 未导入"
                AsrChoice.SENSEVOICE -> "SenseVoice 未导入"
                AsrChoice.AUTO -> "语音 未导入"
            }
            chipAsr.setTextColor(warnColor())
            if (preGateActive) releasePreGate("no-asr")
            return
        }
        val uriString = currentUriString ?: run {
            if (preGateActive) releasePreGate("no-uri")
            return
        }
        if (!isLocalOfflineUri(Uri.parse(uriString))) {
            if (preGateActive) releasePreGate("not-local")
            return
        }

        val startMs = fromMs.coerceAtLeast(0L)
        preGeneration++
        val gen = preGeneration
        preprocessor?.stop()
        preprocessor = null

        val cacheKey = CaptionTimelineCache.key(
            uriString,
            "${spec.type.name}:${spec.modelPath}:${spec.tokensPath.orEmpty()}",
        )
        if (timelineCache?.mediaKey != cacheKey) {
            timelineCache = CaptionTimelineCache(cacheKey) { preIdSeq.incrementAndGet() }
            synchronized(preLock) { timedCaptions.clear() }
            preLog.clear()
            preReadyCount = 0
            activeTimedId = -1
            activeTimed = null
        }
        val cache = timelineCache!!
        rebuildTimelineFromCache()
        activeTimedId = -1
        activeTimed = null
        preSessionStartMs = startMs
        if (!keepCaptionVisible) hideCaptionImmediate()
        stopAsrEngine()

        val anchorNow = if (::player.isInitialized) player.currentPosition.coerceAtLeast(0L) else startMs
        uiPositionMs = anchorNow
        val coveredTo = cache.coveredUntil(startMs)
        // A seek into an unprocessed region starts decoding a little earlier than
        // the target (within the 5.8 s ASR segment cap) so a sentence that began
        // before the seek point is recognized whole instead of as a clipped tail.
        val lookbackStart = (startMs - SEEK_CONTEXT_LOOKBACK_MS).coerceAtLeast(0L)
        val asrStart: Long? = when {
            coveredTo < 0L -> if (startMs > 0L) lookbackStart else 0L
            coveredTo >= CaptionTimelineCache.EOF_SENTINEL -> null
            coveredTo <= startMs + 120L -> if (startMs > 0L) lookbackStart else 0L
            else -> coveredTo
        }
        preDone = asrStart == null || cache.coversToEof(startMs)
        val hasCoverageAtPos = coveredTo >= 0L

        if (translationOn && models.hasMt) ensureServer()
        preMode = true
        chipAsr.text = when {
            preDone && preReadyCount > 0 -> "字幕 就绪"
            preDone -> "无语音"
            hasCoverageAtPos && preReadyCount > 0 -> "字幕 $preReadyCount 条"
            else -> "字幕 准备中"
        }
        chipAsr.setTextColor(if (preReadyCount > 0) accentColor() else dimColor())

        // Wait for the first translation when translation is part of the active
        // display mode, including START and SEEK (not only explicit toggles).
        if (preGateActive) {
            preGateAwaitingTranslation = gateAnchorNeedsTranslation()
            preGateGotTranslation = false
            if (preGateAwaitingTranslation) {
                val first = synchronized(preLock) { timedCaptions.firstOrNull { isNearGateAnchor(it) } }
                Log.i(TAG, "pre-gate awaiting cached translation sentence=${first?.sentenceId ?: -1}")
            }
        }

        val mtActive = translationOn && models.hasMt
        val asrThreads = ThreadBudget.asrThreads(spec.type, mtActive, models.hasMt)
        val queueCapacity = ThreadBudget.preprocQueueCapacity(mtActive, models.hasMt)
        Log.i(TAG, "preprocess budget: " + ThreadBudget.describe(mtActive, models.hasMt, spec.type) +
            " cache=${cache.sourceCount()} asrStart=$asrStart coveredTo=$coveredTo")
        val mediaUri = Uri.parse(uriString)
        val httpHeaders = if (mediaUri.scheme.equals("http", true) || mediaUri.scheme.equals("https", true)) {
            JellyfinServerStore.authHeadersForUri(applicationContext, mediaUri)
        } else emptyMap()
        val pp = OfflineCaptionPreprocessor(
            context = this,
            uri = mediaUri,
            asrSpec = spec,
            serverProvider = { server },
            targetProvider = { TARGET_LANGS[targetIndex] },
            translationEnabledProvider = { translationOn && models.hasMt },
            hasTranslationModelProvider = { models.hasMt },
            startFromMs = startMs,
            asrStartMs = asrStart,
            seedTranslationFromMs = startMs,
            playheadProvider = {
                if (playerVisible) uiPositionMs else startMs
            },
            asrThreads = asrThreads,
            httpHeaders = httpHeaders,
            speakerModelPath = models.resolveSpeakerModel().orEmpty(),
            utteranceQueueCapacity = queueCapacity,
            cache = cache,
            onProgress = { pct ->
                main.post {
                    if (gen != preGeneration || !preMode || !playerVisible) return@post
                    if (preGateActive && preGateKind == PreGateKind.UNDERRUN) return@post
                    if (preReadyCount > 0) {
                        chipAsr.text = "字幕 $preReadyCount 条"
                        chipAsr.setTextColor(accentColor())
                    } else if (!preDone) {
                        chipAsr.text = "字幕 准备中 $pct%"
                        chipAsr.setTextColor(dimColor())
                    }
                }
            },
            onCaptionReady = { cap ->
                main.post {
                    if (gen == preGeneration && preMode && playerVisible) onPreCaptionReady(cap)
                }
            },
            onCaptionUpdated = { id, translation, targetCode, targetLabel ->
                main.post {
                    if (gen == preGeneration && preMode && playerVisible) {
                        onPreCaptionTranslationUpdated(id, translation, targetCode, targetLabel)
                    }
                }
            },
            onCaptionRemoved = { ids ->
                main.post {
                    if (gen == preGeneration && preMode) onPreCaptionsRemoved(ids)
                }
            },
            onFinished = { ok, msg ->
                main.post {
                    if (gen == preGeneration && preMode) onPreFinished(ok, msg)
                }
            },
        )
        preprocessor = pp
        pp.start()
        if (preGateActive && preGateKind != PreGateKind.UNDERRUN) {
            preGateToken++
            val token = preGateToken
            main.removeCallbacks(preGateRunnable)
            val gateTimeout = if (models.resolveAsr(asrChoice)?.type == AsrEngineType.PARAKEET_QNN &&
                !models.parakeetQnnContextReady
            ) QNN_FIRST_LOAD_GATE_TIMEOUT_MS else PRE_GATE_TIMEOUT_MS
            main.postDelayed({
                if (token == preGateToken) releasePreGate("timeout")
            }, gateTimeout)
            maybeReleasePreGate("cached-ready")
        }
        if (playerVisible && captionsOn && keepCaptionVisible) {
            updateTimedCaption(anchorNow)
        }
        refreshSrtReadyIndicator()
    }

    private fun onPreCaptionsRemoved(ids: List<Int>) {
        if (ids.isEmpty()) return
        val gone = ids.toHashSet()
        synchronized(preLock) {
            timedCaptions.removeAll { it.id in gone }
        }
        preLog.removeAll { it.id in gone }
        preReadyCount = synchronized(preLock) { timedCaptions.size }
        if (activeTimedId in gone) {
            activeTimedId = -1
            activeTimed = null
            hideCaption()
        }
        refreshSrtReadyIndicator()
    }

    /**
     * Contiguous processed-audio frontier covering [fromPos] (0 when none).
     * Disconnected cached regions further ahead are deliberately ignored: they
     * must not release a gate or suppress under-run pausing before the gap at
     * the playhead has actually been pre-generated.
     */
    private fun timelineAheadEndMs(fromPos: Long): Long {
        val cache = timelineCache ?: return 0L
        val frontier = cache.processedEndNear(fromPos, 1_500L)
        return if (frontier > 0L) frontier else 0L
    }

    /**
     * Pauses playback when it catches up with the pre-generated caption timeline
     * while preprocessing is still running (buffer under-run). It is released by
     * [onPreCaptionReady] once enough future timeline is ready, by completion,
     * or by the user tapping play to skip the wait.
     */
    private fun checkPreUnderrun(pos: Long) {
        if (!preMode || !captionsOn || preDone || preprocessor == null) return
        if (preGateActive || settingsVisible || userSeeking) return
        if (!player.isPlaying || player.playbackState == Player.STATE_BUFFERING) return
        if (SystemClock.elapsedRealtime() - lastUnderrunResumeAt < PRE_UNDERRUN_COOLDOWN_MS) return
        val cache = timelineCache ?: return
        val lead = adaptiveResumeAheadMs()
        // Cached processed audio (including silence) covers the playhead: no pause needed.
        if (cache.covers(pos, lead)) return
        val frontier = cache.processedEndNear(pos, 1_500L)
        if (frontier >= CaptionTimelineCache.EOF_SENTINEL) return
        if (frontier <= 0L) return
        if (pos < frontier - PRE_UNDERRUN_PAUSE_MARGIN_MS) return
        beginPreGate(PreGateKind.UNDERRUN, true, pos)
        preGateToken++
        main.removeCallbacks(preGateRunnable)
        if (player.isPlaying) player.pause()
        player.playWhenReady = false
        if (playerVisible) {
            chipAsr.text = "字幕 缓冲中"
            chipAsr.setTextColor(accentColor())
        }
        Log.i(TAG, "pre-underrun gate: pos=${pos}ms frontier=${frontier}ms lead=${lead}ms")
    }

    /** Starts (or resumes) playback once the opening caption exists or after the short timeout. */
    private fun releasePreGate(reason: String, forcePlay: Boolean = false) {
        if (!preGateActive) return
        val releasedKind = preGateKind
        hideGateNotice()
        val wasAwaitingTranslation = preGateAwaitingTranslation
        preGateActive = false
        preGateKind = PreGateKind.NONE
        preGateAwaitingTranslation = false
        preGateGotTranslation = false
        preGateFirstCaptionAt = 0L
        preGateToken++
        main.removeCallbacks(preGateRunnable)
        main.removeCallbacks(preGateSoftRunnable)
        val shouldPlay = forcePlay || preGateAutoPlay
        preGateAutoPlay = false
        if (releasedKind == PreGateKind.UNDERRUN) {
            lastUnderrunResumeAt = SystemClock.elapsedRealtime()
        }
        Log.i(TAG, "pre-gate released: $reason kind=$releasedKind autoPlay=$shouldPlay awaitingTranslation=$wasAwaitingTranslation")
        if (settingsVisible) {
            if (shouldPlay) resumeAfterSettings = true
            return
        }
        if (playerVisible) {
            if (preMode && captionsOn && preReadyCount > 0 && !preDone) {
                chipAsr.text = "字幕 $preReadyCount 条"
                chipAsr.setTextColor(accentColor())
            }
            if (shouldPlay && !player.isPlaying) {
                // After seekTo() the player may still report STATE_ENDED for a frame;
                // playWhenReady is honoured once it moves to BUFFERING / READY.
                player.playWhenReady = true
            }
            refreshPlayButtons()
            showControls(true)
        }
    }

    private fun cancelPreGate() {
        preGateActive = false
        hideGateNotice()
        preGateAutoPlay = false
        preGateKind = PreGateKind.NONE
        preGateAwaitingTranslation = false
        preGateGotTranslation = false
        preGateFirstCaptionAt = 0L
        preGateToken++
        main.removeCallbacks(preGateRunnable)
        main.removeCallbacks(preGateSoftRunnable)
    }

    /**
     * Decides whether a pending gate can open:
     *   - UNDERRUN resumes once the adaptive look-ahead buffer is rebuilt.
     *   - START / SEEK / TOGGLE / SETTINGS normally wait until the timeline is ahead
     *     by the adaptive lead, but fall back after a short soft wait so a long silent
     *     opening never holds playback for the full 12 s timeout.
     *   - TOGGLE / SETTINGS additionally wait for the first translation when the
     *     user explicitly turned translation on; backfill or timeout releases it.
     */
    private fun maybeReleasePreGate(reason: String) {
        if (!preGateActive) return
        if (preGateAwaitingTranslation) return
        val kind = preGateKind
        if (kind == PreGateKind.UNDERRUN) {
            if (preGateCacheCoveredAhead()) {
                releasePreGate("caption-ahead")
            }
            return
        }
        val cachedCovered = preGateCacheCoveredAhead()
        if (preReadyCount <= 0 && !cachedCovered) return
        val anchor = preGateAnchorMs
        val lead = adaptiveResumeAheadMs()
        val ahead = timelineAheadEndMs(anchor)
        val nowPos = if (::player.isInitialized) player.currentPosition.coerceAtLeast(0) else anchor
        if (preDone || ahead >= anchor + lead || cachedCovered || nowPos >= anchor + lead) {
            releasePreGate(reason)
            return
        }
        if (preGateFirstCaptionAt == 0L && preGateHasNearbyCaption()) {
            preGateFirstCaptionAt = SystemClock.elapsedRealtime()
            main.removeCallbacks(preGateSoftRunnable)
            main.postDelayed(preGateSoftRunnable, PRE_GATE_SOFT_WAIT_MS)
        }
    }

    private fun onPreCaptionReady(cap: TimedCaption) {
        val unique = cap
        synchronized(preLock) {
            val idx = timedCaptions.indexOfFirst { it.id == unique.id }
            if (idx >= 0) {
                timedCaptions[idx] = unique
            } else {
                timedCaptions.add(unique)
                timedCaptions.sortBy { it.startMs }
            }
        }
        preLog.removeAll { it.id == unique.id }
        preLog.add(
            CaptionEntry(
                id = unique.id,
                startMs = unique.startMs,
                endMs = unique.endMs,
                source = unique.source,
                translation = unique.translation,
                targetCode = unique.targetCode,
                sentenceId = unique.sentenceId,
            )
        )
        preReadyCount = synchronized(preLock) { timedCaptions.size }
        if (preGateActive) {
            val nearAnchor = isNearGateAnchor(unique)
            if (nearAnchor && translationOn && models.hasMt) {
                val target = TARGET_LANGS[targetIndex].code
                if (unique.translation.isBlank() || unique.targetCode != target) {
                    if (!preGateAwaitingTranslation) {
                        Log.i(TAG, "pre-gate awaiting first translation: kind=${preGateKind} id=${unique.id}")
                    }
                    preGateAwaitingTranslation = true
                } else {
                    preGateAwaitingTranslation = false
                    preGateGotTranslation = true
                }
            }
            if (!preGateAwaitingTranslation) maybeReleasePreGate("first-caption")
        }
        if (playerVisible && captionsOn) {
            if (preGateActive && preGateKind == PreGateKind.UNDERRUN) {
                chipAsr.text = "字幕 缓冲中"
                chipAsr.setTextColor(accentColor())
            } else {
                chipAsr.text = "字幕 $preReadyCount 条"
                chipAsr.setTextColor(accentColor())
            }
            updateTimedCaption(player.currentPosition.coerceAtLeast(0))
        }
        Log.i(TAG, "pre caption ready #${unique.id} ${unique.startMs}-${unique.endMs}ms [${unique.source}] -> [${unique.translation}]")
        refreshSrtReadyIndicator()
    }

    private fun onPreCaptionTranslationUpdated(
        id: Int,
        translation: String,
        targetCode: String,
        targetLabel: String,
    ) {
        // [id] is the sentence id in 0.5.0; every display card of that sentence
        // shares the sentence translation.
        val sentenceId = id
        var activeCard: TimedCaption? = null
        synchronized(preLock) {
            for (i in timedCaptions.indices) {
                val c = timedCaptions[i]
                if (c.sentenceId != sentenceId) continue
                val next = c.copy(
                    translation = translation,
                    targetCode = targetCode,
                    targetLabel = targetLabel,
                )
                timedCaptions[i] = next
                if (next.id == activeTimedId) activeCard = next
            }
        }
        for (log in preLog) {
            if (log.sentenceId == sentenceId) {
                log.translation = translation
                log.targetCode = targetCode
            }
        }
        Log.i(TAG, "pre sentence translated #$sentenceId [${translation.take(80)}]")
        val cap = activeCard
        if (cap != null && playerVisible && captionsOn && preMode && activeTimedId == cap.id) {
            activeTimed = cap
            renderCaption(cap.source, cap.translation, cap.targetLabel)
        }
        if (preGateActive && translation.isNotBlank()) {
            val target = TARGET_LANGS[targetIndex].code
            val affectsGate = targetCode == target && synchronized(preLock) {
                timedCaptions.any { it.sentenceId == sentenceId && isNearGateAnchor(it) }
            }
            if (affectsGate) {
                preGateGotTranslation = true
                preGateAwaitingTranslation = false
                Log.i(TAG, "pre-gate first translation ready sentence=$sentenceId")
                maybeReleasePreGate("first-translation")
            }
        }
        refreshSrtReadyIndicator()
    }

    private fun onPreFinished(ok: Boolean, message: String) {
        preDone = true
        if (ok) {
            val awaitingTranslation = preGateActive && preGateAwaitingTranslation
            if (!awaitingTranslation) {
                releasePreGate("preprocess-done")
            } else {
                Log.i(TAG, "preprocess finished; gate still awaiting first translation")
            }
            if (preReadyCount > 0) {
                chipAsr.text = "字幕 就绪"
                chipAsr.setTextColor(accentColor())
            } else {
                chipAsr.text = "无语音"
                chipAsr.setTextColor(dimColor())
            }
            Log.i(TAG, "preprocess finished: captions=$preReadyCount")
            refreshSrtReadyIndicator()
            return
        }
        // Decoder/ASR could not pre-process this file: fall back to the live tap pipeline
        // (or simply report "无音轨" for silent videos instead of starting a dead ASR worker).
        releasePreGate("preprocess-failed")
        Log.w(TAG, "preprocess failed, fallback check: $message")
        preMode = false
        refreshSrtReadyIndicator()
        preGeneration++
        preprocessor = null
        synchronized(preLock) { timedCaptions.clear() }
        activeTimedId = -1
        activeTimed = null
        preReadyCount = 0
        preDone = false
        hideCaptionImmediate()
        coordinator.onSeek()
        if (message.contains("音轨")) {
            hasAudioTrack = false
            coordinator.setPlaybackActive(false)
            if (playerVisible) {
                chipAsr.text = "无音轨"
                chipAsr.setTextColor(warnColor())
            }
            return
        }
        coordinator.setPlaybackActive(player.isPlaying && player.playbackState != Player.STATE_BUFFERING)
        if (playerVisible && captionsOn && models.resolveAsr(asrChoice) != null) {
            chipAsr.text = "语音 加载中"
            chipAsr.setTextColor(dimColor())
            startAsrEngineIfNeeded()
            toastOnce("离线准备不可用，已改用实时字幕：${message.take(80)}")
        }
    }

    /** Shows the pre-processed caption for the current playback position. */
    private fun updateTimedCaption(pos: Long) {
        if (!preMode) return
        var cap: TimedCaption? = null
        synchronized(preLock) {
            var latest: TimedCaption? = null
            for (c in timedCaptions) {
                if (c.startMs <= pos + CAPTION_LEAD_MS) latest = c else break
            }
            val l = latest
            if (l != null && pos >= l.startMs - CAPTION_LEAD_MS && pos < l.endMs + CAPTION_GRACE_MS) {
                cap = l
            }
        }
        val hit = cap
        if (hit != null) {
            if (hit.id != activeTimedId) {
                activeTimedId = hit.id
                activeTimed = hit
                Log.i(TAG, "timed caption show #${hit.id} pos=${pos}ms [${hit.source}]")
                renderCaption(hit.source, hit.translation, hit.targetLabel)
            }
        } else {
            val cur = activeTimed
            if (cur != null && (pos < cur.startMs - CAPTION_LEAD_MS || pos >= cur.endMs + CAPTION_GRACE_MS)) {
                activeTimedId = -1
                activeTimed = null
                Log.i(TAG, "timed caption hide at pos=${pos}ms")
                hideCaption()
            }
        }
    }

    /**
     * True when the already-generated timeline covers [pos], so a seek can show the
     * matching caption immediately without re-running ASR at the new position.
     */
    private fun isTimelineCovered(pos: Long): Boolean {
        val cache = timelineCache
        if (cache != null && cache.covers(pos, adaptiveResumeAheadMs())) return true
        if (preDone && pos >= preSessionStartMs - 400L) return true
        return false
    }

    /** True when a cached caption at/after [pos] still lacks the active target translation. */
    private fun hasUntranslatedCaptionsFrom(pos: Long): Boolean {
        if (!translationOn || !models.hasMt) return false
        val target = TARGET_LANGS[targetIndex].code
        return synchronized(preLock) {
            timedCaptions.any { c ->
                c.endMs > pos && (c.targetCode != target || c.translation.isBlank())
            }
        }
    }

    /**
     * Handles user seeks from the progress bar, horizontal scrub gesture, double-tap
     * and +/-10 s buttons. For local files the playback is held at the new position
     * until the first caption there is ready (or the gate timeout expires), matching
     * the initial "pre-generate before playing" behavior.
     */
    private fun onUserSeek(targetMs: Long? = null, resumeAfter: Boolean = player.isPlaying) {
        main.removeCallbacks(preRestartRunnable)
        uiPositionMs = (targetMs ?: player.currentPosition).coerceAtLeast(0)
        pendingRestartMs = -1L
        coordinator.onSeek()
        activeTimedId = -1
        activeTimed = null
        hideCaptionImmediate()
        if (!playerVisible) return
        val pos = (targetMs ?: player.currentPosition).coerceAtLeast(0)
        if (!(preMode && captionsOn && models.resolveAsr(asrChoice) != null)) {
            if (resumeAfter && !player.isPlaying) {
                // STATE_ENDED can still be reported synchronously right after seekTo(0)
                // when replaying, so do not gate this on the stale playback state.
                player.play()
            }
            return
        }
        if (isTimelineCovered(pos)) {
            // Already pre-generated this region: show instantly and keep playing.
            // Restart the worker quietly at the cached frontier / top up missing
            // translations, without hiding the caption or triggering ASR again.
            updateTimedCaption(pos)
            if (preGateActive) {
                preGateAutoPlay = resumeAfter
                releasePreGate("seek-covered")
            } else if (resumeAfter && !player.isPlaying) {
                player.play()
            }
            startPreprocessing(pos, trimFuture = false, keepCaptionVisible = true)
            return
        }
        // Hold at the target and pre-process from here; the first ready caption
        // releases the gate and resumes playback only if it was active before.
        val alreadyGated = preGateActive
        if (!alreadyGated) {
            beginPreGate(PreGateKind.SEEK, resumeAfter, pos)
        } else {
            preGateKind = PreGateKind.SEEK
            preGateAnchorMs = pos
            preGateAwaitingTranslation = false
            preGateGotTranslation = false
            preGateFirstCaptionAt = 0L
            main.removeCallbacks(preGateSoftRunnable)
        }
        preGateToken++
        main.removeCallbacks(preGateRunnable)
        if (player.isPlaying) player.pause()
        player.playWhenReady = false
        showControls(false)
        Log.i(TAG, "seek pre-gate: pos=${pos}ms resume=$preGateAutoPlay")
        schedulePreRestart(180, pos)
    }

    private fun startTicker() {
        main.removeCallbacks(ticker)
        main.post(ticker)
    }

    private fun updatePlaybackUi() {
        if (!::player.isInitialized) return
        val pos = player.currentPosition.coerceAtLeast(0)
        uiPositionMs = pos
        if (!playerVisible || userSeeking) return
        val dur = player.duration
        if (dur > 0) {
            seekBar.progress = (pos * 1000L / dur).toInt().coerceIn(0, 1000)
            timeTotal.text = formatTime(dur)
        } else {
            timeTotal.text = "--:--"
        }
        timeCurrent.text = formatTime(pos)
        refreshPlayButtons()
        if (preMode) {
            if (preGateActive) maybeReleasePreGate("tick")
            checkPreUnderrun(pos)
            updateTimedCaption(pos)
        }
        if (player.isPlaying && pos > 0 && SystemClock.elapsedRealtime() - lastProgressSaveAt > 5000L) {
            rememberCurrent()
        }
    }

    private fun refreshPlayButtons() {
        val playing = player.isPlaying
        btnPlay.setImageResource(if (playing) R.drawable.ic_pause_24 else R.drawable.ic_play_24)
        btnPlayBig.setImageResource(if (playing) R.drawable.ic_pause_24 else R.drawable.ic_play_24)
        btnPlay.contentDescription = if (playing) "暂停" else "播放"
        btnPlayBig.contentDescription = if (playing) "暂停" else "播放"
    }

    private fun updateCaptionMargin(controlsShown: Boolean) {
        val lp = captionHud.layoutParams as? FrameLayout.LayoutParams ?: return
        val margin = dp(if (controlsShown) 150 else 58)
        if (lp.bottomMargin != margin) {
            lp.bottomMargin = margin
            captionHud.layoutParams = lp
        }
    }

    // ==================== 控制条显隐 ====================

    private fun showControls(autoHide: Boolean) {
        if (!playerVisible) return
        controlsVisible = true
        topBar.visibility = View.VISIBLE
        bottomBar.visibility = View.VISIBLE
        centerControls.visibility = if (player.isPlaying && !preGateActive) View.GONE else View.VISIBLE
        updateCaptionMargin(true)
        refreshPlayButtons()
        main.removeCallbacks(hideRunnable)
        if (autoHide && player.isPlaying) main.postDelayed(hideRunnable, CONTROLS_TIMEOUT_MS)
    }

    private fun hideControls() {
        if (!playerVisible || !player.isPlaying || userSeeking) return
        controlsVisible = false
        topBar.visibility = View.GONE
        bottomBar.visibility = View.GONE
        centerControls.visibility = View.GONE
        updateCaptionMargin(false)
    }

    private fun toggleControls() {
        if (controlsVisible) {
            if (player.isPlaying) {
                hideControls()
            } else {
                showControls(false)
            }
        } else {
            showControls(true)
        }
    }

    // ==================== ExoPlayer 回调 ====================

    override fun onIsPlayingChanged(isPlaying: Boolean) {
        if (!playerVisible) return
        coordinator.setPlaybackActive(isPlaying && player.playbackState != Player.STATE_BUFFERING)
        refreshPlayButtons()
        if (isPlaying) showControls(true) else {
            main.removeCallbacks(hideRunnable)
            showControls(false)
        }
    }

    override fun onPlaybackStateChanged(playbackState: Int) {
        if (!playerVisible) return
        val bufferingNow = playbackState == Player.STATE_BUFFERING
        buffering.visibility = if (bufferingNow) View.VISIBLE else View.GONE
        coordinator.setPlaybackActive(player.isPlaying && !bufferingNow)
        if (playbackState == Player.STATE_READY) showControls(true)
        if (playbackState == Player.STATE_ENDED) {
            main.removeCallbacks(hideRunnable)
            showControls(false)
            refreshPlayButtons()
            rememberCurrent()
        }
    }

    override fun onTracksChanged(tracks: Tracks) {
        val audio = tracks.groups.any { it.type == C.TRACK_TYPE_AUDIO && it.length > 0 }
        hasAudioTrack = audio
        if (playerVisible && asrEngine != null && !preMode) {
            chipAsr.text = if (audio) "语音 就绪" else "无音轨"
            chipAsr.setTextColor(if (audio) accentColor() else warnColor())
        }
    }

    override fun onPlayerError(error: PlaybackException) {
        Log.e(TAG, "player error", error)
        buffering.visibility = View.GONE
        coordinator.setPlaybackActive(false)
        stopCaptionPipeline(clearTimeline = true)
        coordinator.onSeek()
        chipAsr.text = "语音 待机"
        chipAsr.setTextColor(dimColor())
        hideCaptionImmediate()
        if (isMissingLocalMediaError(error)) {
            val missingUri = currentUriString
            closePlayer()
            if (missingUri != null) forgetRecent(missingUri)
            showMissingMediaDialog()
            return
        }
        showPlaybackErrorDialog(error)
    }

    private fun isMissingLocalMediaError(error: PlaybackException): Boolean {
        val raw = currentUriString ?: return false
        val scheme = runCatching { Uri.parse(raw).scheme?.lowercase() }.getOrNull()
        if (scheme != "content" && scheme != "file") return false
        var t: Throwable? = error
        while (t != null) {
            if (t is FileNotFoundException) return true
            t = t.cause
        }
        return error.errorCode == PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND
    }

    private fun showMissingMediaDialog() {
        if (errorDialogShowing || isFinishing || isDestroyed) return
        errorDialogShowing = true
        val dialog = AlertDialog.Builder(this)
            .setTitle("文件已不存在")
            .setMessage("该文件可能已被移动或删除，已从最近播放中移除。请重新选择文件。")
            .setPositiveButton("重新选择") { _, _ -> pickMedia() }
            .setNegativeButton("返回首页", null)
            .setCancelable(true)
            .create()
        dialog.setOnDismissListener { errorDialogShowing = false }
        dialog.show()
    }

    private fun showPlaybackErrorDialog(error: PlaybackException) {
        if (errorDialogShowing || isFinishing || isDestroyed) return
        errorDialogShowing = true
        val uriStr = currentUriString
        val isSmb = uriStr?.startsWith("smb://", ignoreCase = true) == true
        val jfServer = uriStr?.let { runCatching { Uri.parse(it) }.getOrNull() }
            ?.let { JellyfinServerStore.serverUrlForUri(this, it) }
        val retryLabel = if (isSmb) "重新连接 SMB" else "重试"
        val detail = error.cause?.message?.takeIf { it.isNotBlank() } ?: error.errorCodeName
        val builder = AlertDialog.Builder(this)
            .setTitle("无法播放")
            .setMessage("${error.errorCodeName}\n${detail.take(160)}")
            .setPositiveButton(retryLabel, null)
            .setNegativeButton("返回首页", null)
            .setCancelable(false)
        if (jfServer != null) builder.setNeutralButton("重新登录", null)
        val dialog = builder.create()
        dialog.setOnDismissListener { errorDialogShowing = false }
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                dialog.dismiss()
                val pos = if (::player.isInitialized) player.currentPosition.coerceAtLeast(0) else lastRequestedPos
                val uri = uriStr?.let { runCatching { Uri.parse(it) }.getOrNull() }
                val title = currentTitle
                if (uri == null) {
                    closePlayer()
                    return@setOnClickListener
                }
                if (isSmb) {
                    val host = uri.authority.orEmpty()
                    val share = uri.path.orEmpty().trim('/').substringBeforeLast('/', "")
                    closePlayer()
                    openSmbConnect(host, share)
                } else {
                    try {
                        player.stop()
                        openMedia(uri, title, pos)
                    } catch (t: Throwable) {
                        toast("重试失败：${t.message}")
                    }
                }
            }
            dialog.getButton(AlertDialog.BUTTON_NEGATIVE).setOnClickListener {
                dialog.dismiss()
                closePlayer()
            }
            if (jfServer != null) {
                dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                    dialog.dismiss()
                    closePlayer()
                    openJellyfinLogin(jfServer)
                }
            }
        }
        dialog.show()
    }

    // ==================== 字幕显示与刷新 ====================

    override fun onCaptionState(state: CaptionUiState) {
        if (!::captionHud.isInitialized) return
        if (!state.visible) {
            hideCaption()
            return
        }
        renderCaption(state.source, state.translation, state.targetLabel)
    }

    /** Renders one complete card atomically. No partial/placeholder states exist here. */
    private fun renderCaption(source: String, translation: String, targetLabel: String) {
        captionHud.animate().cancel()
        captionHud.alpha = 1f
        captionHud.visibility = View.VISIBLE

        lastCaptionSource = source
        lastCaptionTranslation = translation
        lastCaptionLabel = targetLabel
        val cardKey = "$captionMode\u0000$source\u0000$translation\u0000$targetLabel"
        val cardChanged = cardKey != lastCaptionKey
        lastCaptionKey = cardKey
        val mode = captionMode
        val hasTranslation = translationOn && models.hasMt && translation.isNotBlank()
        when {
            mode == CaptionMode.TRANSLATION && hasTranslation -> {
                // Translation-only: never show the source line, even when it differs.
                captionTranslation.visibility = View.VISIBLE
                captionTranslation.text = translation
                captionTranslation.textSize = 22f
                captionTranslation.setTextColor(Color.WHITE)
                captionTranslation.setTypeface(null, Typeface.BOLD)
                captionSource.visibility = View.GONE
            }
            mode == CaptionMode.BILINGUAL && hasTranslation -> {
                captionTranslation.visibility = View.VISIBLE
                captionTranslation.text = translation
                captionTranslation.textSize = 22f
                captionTranslation.setTextColor(Color.WHITE)
                captionTranslation.setTypeface(null, Typeface.BOLD)
                // Same-language target (e.g. Chinese -> Chinese): don't print the same line twice.
                val sameText = normalizeForCompare(translation) == normalizeForCompare(source)
                if (sameText) {
                    captionSource.visibility = View.GONE
                } else {
                    captionSource.visibility = View.VISIBLE
                    captionSource.text = source
                    captionSource.textSize = 15f
                    captionSource.setTextColor(Color.parseColor("#D9FFFFFF"))
                    captionSource.setTypeface(null, Typeface.NORMAL)
                }
            }
            else -> {
                // Source-only mode, or translation still pending / unavailable:
                // show the source line so the viewer is never left with a blank card.
                captionTranslation.visibility = View.GONE
                captionSource.text = source
                captionSource.visibility = View.VISIBLE
                captionSource.textSize = 21f
                captionSource.setTextColor(Color.WHITE)
                captionSource.setTypeface(null, Typeface.BOLD)
            }
        }
        // Gentle fade-up when a new card replaces the old one; avoids a hard cut
        // without delaying readability (unchanged cards are left untouched).
        if (cardChanged) {
            captionHud.alpha = 0.72f
            captionHud.translationY = dp(5).toFloat()
            captionHud.animate()
                .alpha(1f)
                .translationY(0f)
                .setDuration(150L)
                .setInterpolator(DecelerateInterpolator())
                .start()
        } else {
            captionHud.alpha = 1f
            captionHud.translationY = 0f
        }
    }

    private fun normalizeForCompare(s: String): String = CaptionSrt.normalizeForCompare(s)

    private fun hideCaption() {
        if (!::captionHud.isInitialized) return
        if (captionHud.visibility != View.VISIBLE) return
        captionHud.animate().cancel()
        captionHud.animate().alpha(0f).setDuration(160).withEndAction {
            if (captionHud.alpha < 0.1f) captionHud.visibility = View.GONE
        }.start()
    }

    private fun hideCaptionImmediate() {
        if (!::captionHud.isInitialized) return
        captionHud.animate().cancel()
        captionHud.alpha = 1f
        captionHud.translationY = 0f
        lastCaptionKey = ""
        captionHud.visibility = View.GONE
    }

    override fun onCaptionLogChanged() {
        // The log dialog reads on open; history stays in memory for the current session.
    }

    override fun onTranslationError(message: String) {
        if (!playerVisible) return
        if (captionHud.visibility != View.VISIBLE) {
            toastOnce("翻译不可用：${message.take(100)}")
        }
    }

    private fun currentEntries(): List<CaptionEntry> {
        return if (preMode) preLog.toList() else coordinator.entries.toList()
    }

    /**
     * True when the cached offline timeline is a complete, exportable SRT:
     * processed from 0 through EOF, has at least one sentence, and (when the
     * current caption mode needs translation) every sentence is translated for
     * the active target. Seeks are allowed as long as the resulting timeline
     * has no gaps; ordering and de-duplication are enforced again at export.
     */
    private fun computeFullSrtReady(): Boolean {
        if (!preMode || !playerVisible) return false
        val cache = timelineCache ?: return false
        if (!cache.coversWholeTimeline() || cache.sentenceCount() == 0) return false
        val needTranslation = translationOn && models.hasMt
        if (needTranslation && !cache.allTranslated(TARGET_LANGS[targetIndex].code)) return false
        return true
    }

    private fun refreshSrtReadyIndicator() {
        val ready = computeFullSrtReady()
        if (ready == fullSrtReady && ::btnLog.isInitialized) return
        fullSrtReady = ready
        if (!::btnLog.isInitialized) return
        val color = if (ready) accentColor() else Color.WHITE
        btnLog.imageTintList = ColorStateList.valueOf(color)
        btnLog.contentDescription = if (ready) "查看完整字幕（可导出 SRT）" else "字幕记录"
        if (ready) {
            Log.i(TAG, "srt-ready: complete timeline available for export")
        }
    }

    /** Builds export entries from the authoritative timeline cache (not the trimmed log). */
    private fun offlineExportEntries(): List<CaptionEntry> {
        val cache = timelineCache ?: return preLog.toList()
        val target = TARGET_LANGS[targetIndex]
        return cache.snapshot(target).map { c ->
            CaptionEntry(
                id = c.id,
                startMs = c.startMs,
                endMs = c.endMs,
                source = c.source,
                translation = c.translation,
                targetCode = c.targetCode,
                sentenceId = c.sentenceId,
            )
        }
    }

    private fun showLogDialog() {
        val entries = currentEntries()
        val body = if (entries.isEmpty()) {
            "开始播放后，识别原文和译文会显示在这里。"
        } else {
            buildString {
                for (e in entries.takeLast(200)) {
                    append('[').append(formatTime(e.startMs)).append("]  ")
                    append(e.source.trim()).append('\n')
                    val tr = e.translation.trim()
                    if (tr.isNotEmpty()) {
                        val label = TARGET_LANGS.firstOrNull { it.code == e.targetCode }?.label.orEmpty()
                        append("→ ").append(if (label.isNotEmpty()) "[$label] " else "").append(tr).append('\n')
                    }
                    append('\n')
                }
            }.trim()
        }
        val tv = TextView(this).apply {
            text = body
            textSize = 14f
            setTextColor(Color.parseColor("#E8EDF4"))
            setLineSpacing(dp(3).toFloat(), 1f)
            setPadding(dp(18), dp(10), dp(18), dp(10))
            setTextIsSelectable(true)
        }
        val scroll = ScrollView(this).apply {
            addView(tv)
            setPadding(0, dp(4), 0, dp(4))
        }
        AlertDialog.Builder(this)
            .setTitle("字幕记录 · ${entries.size} 条")
            .setView(scroll)
            .setPositiveButton("导出 SRT") { _, _ -> exportSrt() }
            .setNeutralButton("关闭", null)
            .setNegativeButton("清空") { _, _ ->
                if (preMode) preLog.clear() else coordinator.clearLog()
                toast("字幕记录已清空")
            }
            .show()
    }

    private fun exportSrt() {
        val entries = if (preMode) offlineExportEntries() else coordinator.entries.toList()
        val content = CaptionSrt.entriesToSrt(entries)
        if (content.isBlank()) {
            toast("还没有可导出的字幕")
            return
        }
        srtToExport = content
        try {
            val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            val i = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "application/x-subrip"
                putExtra(Intent.EXTRA_TITLE, "${getString(R.string.srt_prefix)}_$stamp.srt")
            }
            startActivityForResult(i, REQ_CREATE_SRT)
        } catch (t: Throwable) {
            toast("无法导出：${t.message}")
        }
    }

    // ==================== 生命周期与返回键 ====================

    override fun onPause() {
        super.onPause()
        if (::player.isInitialized && playerVisible) rememberCurrent()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= ComponentCallbacks2.TRIM_MEMORY_COMPLETE) {
            AsrSessionCache.trimMemory()
        }
    }

    override fun onStart() {
        super.onStart()
        if (!playerVisible) {
            main.postDelayed({ warmUpModels() }, 300L)
            return
        }
        if (playerVisible && captionsOn && !settingsVisible) {
            if (preMode) {
                if (preprocessor == null) {
                    val pos = player.currentPosition.coerceAtLeast(0)
                    if (preDone && isTimelineCovered(pos)) {
                        // Captions already cover this position, but leaving the app may have
                        // interrupted pending translations (or the translation server was
                        // released onStop). Restart silently as translation-only so missing
                        // lines fill in without another gate.
                        if (hasUntranslatedCaptionsFrom(pos)) {
                            startPreprocessing(pos, trimFuture = false, keepCaptionVisible = true)
                        } else {
                            updateTimedCaption(pos)
                        }
                    } else {
                        // The worker was stopped while in background. Always regenerate
                        // from here (even if an older caption still covers pos), otherwise
                        // playback would run past the old frontier with no worker left.
                        // Stay paused until the opening caption exists; tapping play skips.
                        beginPreGate(PreGateKind.START, false, pos)
                        player.playWhenReady = false
                        startPreprocessing(pos, trimFuture = true)
                    }
                }
            } else if (asrEngine == null && models.resolveAsr(asrChoice) != null) {
                coordinator.setPlaybackActive(player.isPlaying && player.playbackState != Player.STATE_BUFFERING)
                startAsrEngineIfNeeded()
            }
        }
    }

    override fun onStop() {
        super.onStop()
        if (playerVisible) {
            rememberCurrent()
            if (player.isPlaying) player.pause()
            if (preMode) {
                // Keep the generated timeline and transcript history; only stop the worker.
                cancelPreGate()
                main.removeCallbacks(preRestartRunnable)
                preGeneration++
                preprocessor?.stop()
                preprocessor = null
            } else {
                stopCaptionPipeline(clearTimeline = true)
                coordinator.onSeek()
            }
            coordinator.setPlaybackActive(false)
        }

        // Leaving the foreground frees the HTP engine, translation worker and ASR
        // models so the sibling app (or another Hexagon app) does not fight for
        // HTP/RAM and trigger LMK. Returning re-warms lazily from onStart.
        releaseTranslationServer("background")
        lastWarmedAsrKey = ""
        Thread({
            try { AsrSessionCache.clearBlocking(1500L) } catch (_: Throwable) {}
        }, "asr-bg-release").apply { isDaemon = true }.start()
    }

    override fun onDestroy() {
        try { unregisterReceiver(htpReleaseReceiver) } catch (_: Throwable) {}
        main.removeCallbacksAndMessages(null)
        preGeneration++
        val pp = preprocessor
        preprocessor = null
        try { pp?.stop() } catch (_: Exception) {}
        val ae = asrEngine
        asrEngine = null
        val srv = server
        server = null
        if (::coordinator.isInitialized) coordinator.release()
        if (::player.isInitialized) player.release()
        // Native ASR stop can join a worker for up to ~1.8 s and server stop may wait
        // on subprocesses; keep both off the main thread during Activity teardown.
        Thread({
            try { ae?.stop() } catch (_: Throwable) {}
            try { srv?.stop() } catch (_: Throwable) {}
        }, "shutdown-models").apply { isDaemon = true }.start()
        super.onDestroy()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (aboutVisible) {
            closeAbout()
        } else if (settingsVisible) {
            closeSettings()
        } else if (playerVisible) {
            closePlayer()
        } else {
            @Suppress("DEPRECATION")
            super.onBackPressed()
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK) return
        when (requestCode) {
            REQ_PICK_MEDIA -> {
                val uri = data?.data ?: return
                try {
                    val take = (data.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    contentResolver.takePersistableUriPermission(uri, if (take != 0) take else Intent.FLAG_GRANT_READ_URI_PERMISSION)
                } catch (_: Exception) {
                }
                openMedia(uri, displayName(uri), 0L)
            }
            REQ_SMB -> {
                val uriStr = data?.getStringExtra(SmbBrowserActivity.RESULT_URI) ?: return
                val name = data.getStringExtra(SmbBrowserActivity.RESULT_NAME)
                    ?: Uri.parse(uriStr).lastPathSegment?.takeIf { it.isNotBlank() }
                    ?: "SMB 视频"
                openMedia(Uri.parse(uriStr), name, 0L)
            }
            REQ_JELLYFIN -> {
                val url = data?.getStringExtra(JellyfinBrowserActivity.RESULT_URL) ?: return
                val name = data.getStringExtra(JellyfinBrowserActivity.RESULT_TITLE)
                    ?.takeIf { it.isNotBlank() }
                    ?: "Jellyfin 视频"
                val startMs = data.getLongExtra(JellyfinBrowserActivity.RESULT_START_MS, 0L)
                val direct = data.getBooleanExtra(JellyfinBrowserActivity.RESULT_DIRECT, false)
                if (!direct) toast("Jellyfin 转码流将使用实时字幕")
                openMedia(Uri.parse(url), name, startMs)
            }
            REQ_IMPORT_PACK -> data?.data?.let { startModelPackImport(it) }
            REQ_CREATE_SRT -> {
                val uri = data?.data ?: return
                try {
                    val out = contentResolver.openOutputStream(uri)
                    if (out == null) {
                        toast("导出失败：无法写入所选位置")
                        return
                    }
                    out.use {
                        it.write(srtToExport.toByteArray(Charsets.UTF_8))
                        it.flush()
                    }
                    toast("字幕已导出为 SRT")
                } catch (t: Throwable) {
                    toast("导出失败：${t.message}")
                }
            }
        }
    }

    // ==================== 通用辅助 ====================

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    private fun toastOnce(message: String) {
        val now = SystemClock.elapsedRealtime()
        if (message == lastErrorToast && now - lastErrorToastAt < 6000) return
        lastErrorToast = message
        lastErrorToastAt = now
        toast(message)
    }

    private fun accentColor() = ContextCompat.getColor(this, R.color.accent)
    private fun dimColor() = ContextCompat.getColor(this, R.color.text_dim)
    private fun warnColor() = ContextCompat.getColor(this, R.color.warn)

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density + 0.5f).toInt()

    private fun mb(bytes: Float): String = mb(bytes.toLong())

    private fun mb(bytes: Long): String {
        return if (bytes >= 1024L * 1024L) String.format(Locale.US, "%.1f MB", bytes / 1048576.0)
        else String.format(Locale.US, "%.0f KB", bytes / 1024.0)
    }

    private fun formatTime(ms: Long): String {
        val total = (ms.coerceAtLeast(0) / 1000).toInt()
        val h = total / 3600
        val m = (total % 3600) / 60
        val s = total % 60
        return if (h > 0) String.format(Locale.US, "%d:%02d:%02d", h, m, s)
        else String.format(Locale.US, "%02d:%02d", m, s)
    }

    companion object {
        private const val TAG = "HY-Main"
        private const val PREFS = "hymvp"
        private const val KEY_RECENTS = "recents.v1"
        private const val KEY_TARGET = "target.index"
        private const val KEY_CAPTIONS = "captions.enabled"
        private const val KEY_CAPTION_MODE = "caption.mode"
        private const val KEY_TRANSLATE = "translation.enabled"
        private const val KEY_ASR_ENGINE = "asr.engine"
        private const val KEY_LAST_URL = "last.url"
        private const val REQ_PICK_MEDIA = 101
        private const val REQ_CREATE_SRT = 203
        private const val REQ_SMB = 204
        private const val REQ_JELLYFIN = 206
        private const val REQ_IMPORT_PACK = 208
        private const val CONTROLS_TIMEOUT_MS = 4500L
        // Subtitle timing vs speech: show at most 45 ms early to hide render latency,
        // keep 60 ms after the speech end during the short fade-out.
        private const val CAPTION_LEAD_MS = 45L
        private const val CAPTION_GRACE_MS = 60L
        // Initial / seek / toggle waits are bounded; a slow first model load still
        // gets enough time to produce the opening caption before audio starts.
        private const val PRE_GATE_TIMEOUT_MS = 12000L
        // Defer automatic NPU warm-up when free memory is clearly tight; this avoids
        // kicking off QNN/Hexagon while another NPU app may still be resident.
        private const val HTP_WARMUP_MIN_AVAIL_BYTES = 900L * 1024 * 1024
        // QNN 模型首次加载会在内部存储生成约 600 MB 的 HTP context 缓存（实测约 28 秒）。
        private const val QNN_FIRST_LOAD_GATE_TIMEOUT_MS = 45000L
        // Once the first caption exists, do not wait longer than this soft window
        // for the adaptive look-ahead buffer if the opening has a long silence.
        private const val PRE_GATE_SOFT_WAIT_MS = 700L
        // Decode look-back used only to recognize a sentence spanning a seek point;
        // matches the 5.8 s ASR segment cap (with decoder preroll added separately).
        private const val SEEK_CONTEXT_LOOKBACK_MS = 5800L
        // Streaming-like under-run gate: pause only when playback catches the
        // pre-generated frontier, resume once the adaptive look-ahead is ready.
        private const val PRE_UNDERRUN_PAUSE_MARGIN_MS = 40L
        private const val PRE_UNDERRUN_COOLDOWN_MS = 700L
    }
}