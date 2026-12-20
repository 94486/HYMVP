package com.hymvp.player.asr

import android.content.Context
import android.content.Intent
import android.util.Log
import com.hymvp.player.BuildConfig

/**
 * Serializes Hexagon HTP use between the two sibling apps.
 *
 * HYSubtitlePlayer runs Hy-MT3 on Hexagon, while VoxTrans can run Parakeet TDT v3
 * QNN on the same HTP. Real-device testing on TB730FU (SM8650) showed that keeping
 * both loaded leaves under 800 MB available memory and can make LMK kill the
 * background app; active HTP inference must not overlap either. Each side asks the
 * sibling to tear down its HTP engine before initializing its own, in addition to
 * releasing its own engine when backgrounded.
 *
 * Must be called from a worker thread: the short settle wait lets the peer's
 * broadcast receiver finish stopping its native session/subprocess first.
 */
object HtpArbiter {
    private const val TAG = "HY-HtpArbiter"
    private const val HY_PACKAGE = "com.hymvp.player"
    private const val VOX_PACKAGE = "com.hymvp.vox"
    const val ACTION_STOP_HY_ENGINE = "com.hymvp.player.action.STOP_ENGINE"
    const val ACTION_RELEASE_VOX_QNN = "com.hymvp.vox.action.RELEASE_QNN"
    private const val PEER_SETTLE_MS = 700L

    private val isVox: Boolean get() = BuildConfig.MT_ENGINE == "voxnexus"

    /** Action this package listens to when the sibling app needs HTP. */
    val inboundAction: String
        get() = if (isVox) ACTION_RELEASE_VOX_QNN else ACTION_STOP_HY_ENGINE

    /**
     * Broadcasts the sibling package and waits briefly so it can release its
     * Hexagon engine before the caller initializes or loads an HTP model.
     */
    fun requestPeerRelease(context: Context) {
        val action = if (isVox) ACTION_STOP_HY_ENGINE else ACTION_RELEASE_VOX_QNN
        val pkg = if (isVox) HY_PACKAGE else VOX_PACKAGE
        val app = context.applicationContext ?: context
        try {
            app.sendBroadcast(Intent(action).setPackage(pkg))
            Log.i(TAG, "requested peer release: $pkg ($action)")
        } catch (t: Throwable) {
            Log.w(TAG, "peer release broadcast failed: ${t.message}")
        }
        try {
            Thread.sleep(PEER_SETTLE_MS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }
}