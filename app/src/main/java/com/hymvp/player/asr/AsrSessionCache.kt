package com.hymvp.player.asr

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log

/**
 * Process-wide lease cache for native ASR sessions.
 *
 *  - acquire() returns a lease; multiple leases can share one loaded native session.
 *  - lease.close() only releases the lease. The native model stays resident so a
 *    seek / background-return can start immediately.
 *  - Idle session is destroyed after [IDLE_RELEASE_MS], on TRIM_MEMORY_COMPLETE,
 *    or when the user switches model/thread configuration.
 *  - All native recognize calls are serialized by [callLock] because the cache may
 *    briefly hold two leases (an old preprocessor stopping while a new one starts).
 */
object AsrSessionCache {
    private const val TAG = "HY-AsrCache"
    private const val IDLE_RELEASE_MS = 12 * 60 * 1000L
    private const val EVICT_WAIT_MS = 3500L

    private val lock = Object()
    private val callLock = Any()
    private val main = Handler(Looper.getMainLooper())

    private class Session(
        val key: String,
        val native: NativeAsrSession,
    ) {
        var leases = 0
        var destroyed = false
        val idleRunnable = Runnable { releaseIdle(this) }
    }

    private class Lease(private val session: Session) : OfflineAsrRecognizer {
        @Volatile private var closed = false

        override fun recognize(samples: FloatArray): Pair<String, String> {
            if (closed) throw IllegalStateException("ASR lease 已关闭")
            return recognizeSession(session, samples)
        }

        override fun warmUp() {
            if (closed || session.destroyed) return
            synchronized(callLock) {
                if (session.destroyed) return
                // 0.5 s of silence: loads model graphs / kernels without polluting PerfMetrics.
                session.native.recognize(FloatArray(8000))
            }
        }

        override fun close() {
            if (closed) return
            closed = true
            release(session)
        }
    }

    private var current: Session? = null
    @Volatile private var lastKey: String = ""

    fun acquire(spec: AsrModelSpec, threads: Int): OfflineAsrRecognizer {
        val key = "${spec.type}:${spec.modelPath}:${spec.tokensPath.orEmpty()}:t=$threads"
        val session: Session
        synchronized(lock) {
            val cur = current
            if (cur != null && cur.key != key) {
                if (cur.leases > 0) {
                    // Old worker (seek/switch/stop) normally releases in well under a second.
                    val deadline = SystemClock.uptimeMillis() + EVICT_WAIT_MS
                    while (cur.leases > 0) {
                        val remain = deadline - SystemClock.uptimeMillis()
                        if (remain <= 0) break
                        try {
                            (lock as java.lang.Object).wait(remain)
                        } catch (_: InterruptedException) {
                            break
                        }
                    }
                }
                if (cur.leases == 0) {
                    current = null
                    main.removeCallbacks(cur.idleRunnable)
                    destroySession(cur)
                } else {
                    Log.w(TAG, "old session still leased after ${EVICT_WAIT_MS}ms; replacing cache, old destroys on release")
                }
            }
            val reusable = current
            if (reusable != null && reusable.key == key && !reusable.destroyed) {
                reusable.leases++
                main.removeCallbacks(reusable.idleRunnable)
                session = reusable
            } else {
                // Serialize native init with any in-flight recognize() on an evicted
                // lease (Parakeet's JNI loads a single global engine).
                val native = synchronized(callLock) { createNativeAsrSession(spec, threads) }
                val s = Session(key, native)
                s.leases = 1
                // The previous session is no longer the cached one even if an old
                // lease is still draining: its release() destroys it, and the new
                // session becomes the resident one so repeated acquires cannot pile
                // up uncached native models.
                current?.let { main.removeCallbacks(it.idleRunnable) }
                current = s
                session = s
            }
            lastKey = key
        }
        Log.i(TAG, "acquire ${spec.type} threads=$threads leases=${session.leases} resident=${current === session}")
        return Lease(session)
    }

    private fun recognizeSession(session: Session, samples: FloatArray): Pair<String, String> {
        synchronized(callLock) {
            if (session.destroyed) throw IllegalStateException("ASR 会话已释放")
            val t0 = SystemClock.elapsedRealtime()
            val result = session.native.recognize(samples)
            PerfMetrics.recordAsr(SystemClock.elapsedRealtime() - t0)
            return result
        }
    }

    private fun release(session: Session) {
        synchronized(lock) {
            if (session.leases <= 0) return
            session.leases--
            if (session.leases == 0) {
                if (current === session && !session.destroyed) {
                    main.removeCallbacks(session.idleRunnable)
                    main.postDelayed(session.idleRunnable, IDLE_RELEASE_MS)
                } else {
                    destroySession(session)
                }
            }
            (lock as java.lang.Object).notifyAll()
        }
    }

    private fun releaseIdle(session: Session) {
        synchronized(lock) {
            if (current === session && session.leases == 0 && !session.destroyed) {
                current = null
                destroySession(session)
                Log.i(TAG, "idle release")
            }
        }
    }

    /** Loads the session and runs one tiny warm-up pass; keeps it cached for the next play. */
    fun warmUp(spec: AsrModelSpec, threads: Int) {
        val lease = acquire(spec, threads)
        try {
            lease.warmUp()
        } catch (t: Throwable) {
            Log.w(TAG, "warmUp ${spec.type} failed: ${t.message}")
        } finally {
            lease.close()
        }
    }

    /** Called from Activity.onTrimMemory(TRIM_MEMORY_COMPLETE). */
    fun trimMemory() {
        synchronized(lock) {
            val cur = current
            if (cur != null && cur.leases == 0 && !cur.destroyed) {
                current = null
                main.removeCallbacks(cur.idleRunnable)
                destroySession(cur)
                Log.i(TAG, "trimMemory release")
            }
        }
    }

    /** Removes the cached session immediately when it is not leased (used by tests). */
    fun clear() {
        synchronized(lock) {
            val cur = current
            if (cur != null && cur.leases == 0) {
                current = null
                main.removeCallbacks(cur.idleRunnable)
                synchronized(callLock) { destroySessionLocked(cur) }
            }
        }
    }

    /**
     * Waits (up to [waitMs]) for an in-flight lease to finish and then destroys
     * the cached session. Used when the app leaves the foreground or the sibling
     * app needs the shared Hexagon HTP. Must not be called from the main thread.
     */
    fun clearBlocking(waitMs: Long = 1500L) {
        val deadline = SystemClock.uptimeMillis() + waitMs.coerceAtLeast(0L)
        synchronized(lock) {
            while (true) {
                val cur = current ?: return
                if (cur.destroyed || cur.leases <= 0) {
                    current = null
                    main.removeCallbacks(cur.idleRunnable)
                    synchronized(callLock) { destroySessionLocked(cur) }
                    Log.i(TAG, "released session: ${cur.key.substringBefore(':')}")
                    return
                }
                val remain = deadline - SystemClock.uptimeMillis()
                if (remain <= 0L) {
                    Log.w(TAG, "release timed out, leases=${cur.leases}")
                    return
                }
                try {
                    (lock as java.lang.Object).wait(remain.coerceAtMost(100L))
                } catch (_: InterruptedException) {
                    return
                }
            }
        }
    }

    // callers hold lock when leases==0; destroy under callLock is not strictly needed
    // because no call can be in flight, but keep it simple and safe.
    private fun destroySession(session: Session) {
        synchronized(callLock) { destroySessionLocked(session) }
    }

    private fun destroySessionLocked(session: Session) {
        if (session.destroyed) return
        session.destroyed = true
        try { session.native.close() } catch (_: Throwable) {}
    }
}