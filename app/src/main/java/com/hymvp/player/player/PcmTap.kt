package com.hymvp.player.player

import android.util.Log
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import java.nio.ByteBuffer
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * A packet of decoded PCM copied from Media3's audio pipeline, or a FLUSH marker
 * (bytes == null) caused by a seek / track change.
 */
class PcmPacket(
    val bytes: ByteArray?,
    val sampleRate: Int,
    val channelCount: Int,
    val encoding: Int,
    val generation: Int,
    val durationMs: Int = 0,
)

/**
 * Lock-free-ish bridge between Media3's playback thread and the ASR worker.
 * The queue is bounded by audio duration (about 2 s), not packet count, so an
 * overloaded ASR worker can never accumulate 20+ seconds of stale audio.
 */
class PcmTap(private val maxQueuedMs: Int = MAX_QUEUED_MS) {
    /** Only the live streaming-ASR path needs PCM copies; off for offline/pre-generated playback. */
    @Volatile
    var enabled: Boolean = false
    private val queue = ArrayBlockingQueue<PcmPacket>(512)
    private val generation = AtomicInteger(0)
    private val bookkeeping = Any()
    private var queuedMs = 0

    @Volatile
    private var sampleRate = 0

    @Volatile
    private var channelCount = 0

    @Volatile
    private var encoding = C.ENCODING_INVALID

    @Volatile
    private var unsupportedReported = false

    fun onConfigure(sampleRate: Int, channelCount: Int, encoding: Int) {
        this.sampleRate = sampleRate
        this.channelCount = channelCount
        this.encoding = encoding
        unsupportedReported = false
        generation.incrementAndGet()
        synchronized(bookkeeping) {
            queue.clear()
            queuedMs = 0
        }
    }

    fun onPcm(bytes: ByteArray) {
        if (!enabled) return
        val sr = sampleRate
        val ch = channelCount
        val enc = encoding
        if (sr <= 0 || ch <= 0) return
        val gen = generation.get()
        val dur = packetDurationMs(bytes.size, sr, ch, enc)
        val packet = PcmPacket(bytes, sr, ch, enc, gen, dur)
        synchronized(bookkeeping) {
            // Never block the playback thread. Drop the oldest packets until the
            // buffered audio fits the latency budget (~2 s).
            var total = queuedMs + dur
            while (total > maxQueuedMs) {
                val dropped = queue.poll() ?: break
                val d = dropped.durationMs
                queuedMs = (queuedMs - d).coerceAtLeast(0)
                total = queuedMs + dur
            }
            if (!queue.offer(packet)) {
                val dropped = queue.poll()
                if (dropped != null) {
                    queuedMs = (queuedMs - dropped.durationMs).coerceAtLeast(0)
                }
                queue.offer(packet)
            }
            queuedMs += dur
        }
    }

    fun onFlush() {
        val gen = generation.incrementAndGet()
        synchronized(bookkeeping) {
            queue.clear()
            queuedMs = 0
            queue.offer(PcmPacket(null, 0, 0, C.ENCODING_INVALID, gen))
        }
    }

    fun clear() {
        generation.incrementAndGet()
        synchronized(bookkeeping) {
            queue.clear()
            queuedMs = 0
        }
    }

    fun take(timeoutMs: Long): PcmPacket? {
        val p = queue.poll(timeoutMs, TimeUnit.MILLISECONDS) ?: return null
        if (p.bytes != null && p.durationMs > 0) {
            synchronized(bookkeeping) {
                queuedMs = (queuedMs - p.durationMs).coerceAtLeast(0)
            }
        }
        return p
    }

    /** Approximate audio backlog waiting for the ASR worker. */
    fun backlogMs(): Int = synchronized(bookkeeping) { queuedMs }

    private fun packetDurationMs(bytes: Int, sampleRate: Int, channels: Int, encoding: Int): Int {
        val bytesPerSample = when (encoding) {
            C.ENCODING_PCM_8BIT -> 1
            C.ENCODING_PCM_16BIT -> 2
            C.ENCODING_PCM_FLOAT, C.ENCODING_PCM_32BIT -> 4
            else -> 2
        }
        val frameBytes = (bytesPerSample * channels.coerceAtLeast(1)).coerceAtLeast(1)
        val frames = bytes / frameBytes
        return (frames * 1000L / sampleRate.coerceAtLeast(1)).toInt()
    }

    companion object {
        private const val TAG = "HY-PcmTap"
        private const val MAX_QUEUED_MS = 2000
    }
}

/**
 * Inserted first in the audio processor chain so it sees decoded PCM before
 * speed/pitch processing. Playback speed is intentionally fixed at 1x while
 * live captions are enabled.
 */
class PcmTapAudioProcessor(private val tap: PcmTap) : BaseAudioProcessor() {
    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        tap.onConfigure(inputAudioFormat.sampleRate, inputAudioFormat.channelCount, inputAudioFormat.encoding)
        return inputAudioFormat
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val remaining = inputBuffer.remaining()
        if (remaining <= 0) return
        if (!tap.enabled) {
            // Single-copy pass-through for the offline/pre-generated path.
            val out = replaceOutputBuffer(remaining)
            out.put(inputBuffer)
            out.flip()
            return
        }
        val copy = ByteArray(remaining)
        inputBuffer.get(copy)
        tap.onPcm(copy)
        // Pass the exact same PCM downstream to the real AudioSink. Without this
        // pass-through the decoder would race ahead silently and captions would
        // no longer be synchronized with what the viewer hears.
        val out = replaceOutputBuffer(remaining)
        out.put(copy)
        out.flip()
    }

    override fun onFlush() {
        tap.onFlush()
    }

    override fun onReset() {
        tap.onFlush()
    }
}