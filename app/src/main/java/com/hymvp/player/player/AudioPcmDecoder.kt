package com.hymvp.player.player

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaDataSource
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.util.Log
import com.hymvp.player.net.HttpMediaDataSource
import com.hymvp.player.net.SmbMediaDataSource
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.ceil
import kotlin.math.floor

/**
 * Fast, non-realtime audio decoder: MediaExtractor + MediaCodec -> 16 kHz mono
 * float PCM. Used by the caption preprocessor to get ahead of playback.
 * Callback is invoked on the calling thread with arrays of 16 kHz samples.
 *
 * When [startAtMs] > 0 the extractor seeks near the target sync frame and the
 * decoder discards preroll samples before emitting PCM. Emitted samples start at
 * [effectiveStartMs] (target minus a small preroll so VAD can catch speech that
 * began right before the seek target).
 */
object AudioPcmDecoder {
    private const val TARGET_RATE = 16000
    const val SEEK_PREROLL_MS = 300L

    fun effectiveStartMs(requestedMs: Long): Long = (requestedMs - SEEK_PREROLL_MS).coerceAtLeast(0L)

    @Throws(IOException::class)
    fun decode(
        context: Context,
        uri: Uri,
        running: () -> Boolean,
        onPcm16k: (FloatArray) -> Unit,
        onProgress: (Int) -> Unit,
        startAtMs: Long = 0L,
        httpHeaders: Map<String, String> = emptyMap(),
    ) {
        val scheme = uri.scheme?.lowercase()
        if (scheme == "smb") {
            val ds = SmbMediaDataSource(uri)
            try {
                decodeInternal(
                    context, uri, ds, running, onPcm16k, onProgress, startAtMs,
                )
            } finally {
                try { ds.close() } catch (_: Throwable) {}
            }
        } else if ((scheme == "http" || scheme == "https") && httpHeaders.isNotEmpty()) {
            // Authenticated HTTP(S) stream such as Jellyfin Direct Play.
            val ds = HttpMediaDataSource(uri, httpHeaders)
            try {
                decodeInternal(
                    context, uri, ds, running, onPcm16k, onProgress, startAtMs,
                )
            } finally {
                try { ds.close() } catch (_: Throwable) {}
            }
        } else {
            decodeInternal(
                context, uri, null, running, onPcm16k, onProgress, startAtMs,
            )
        }
    }

    @Throws(IOException::class)
    private fun decodeInternal(
        context: Context,
        uri: Uri,
        mediaDataSource: MediaDataSource?,
        running: () -> Boolean,
        onPcm16k: (FloatArray) -> Unit,
        onProgress: (Int) -> Unit,
        startAtMs: Long = 0L,
    ) {
        var extractor: MediaExtractor? = null
        var codec: MediaCodec? = null
        try {
            extractor = MediaExtractor()
            if (mediaDataSource != null) {
                extractor.setDataSource(mediaDataSource)
            } else {
                extractor.setDataSource(context, uri, null)
            }
            var track = -1
            var format: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val f = extractor.getTrackFormat(i)
                val mime = f.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("audio/") && f.getInteger(MediaFormat.KEY_CHANNEL_COUNT, 0) > 0) {
                    track = i
                    format = f
                    break
                }
            }
            if (track < 0 || format == null) throw IOException("没有可用的音轨")
            extractor.selectTrack(track)
            val mime = format.getString(MediaFormat.KEY_MIME)
                ?: throw IOException("音轨格式未知")
            val durationMsHint = if (format.containsKey(MediaFormat.KEY_DURATION)) {
                format.getLong(MediaFormat.KEY_DURATION) / 1000L
            } else 0L

            val startSeekMs = effectiveStartMs(startAtMs)
            val dropBeforeUs = startSeekMs * 1000L
            if (startSeekMs > 0) {
                extractor.seekTo(dropBeforeUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            }

            var sampleRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE, TARGET_RATE)
            var channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT, 1)
            var encoding = format.getInteger(
                MediaFormat.KEY_PCM_ENCODING,
                AudioFormat.ENCODING_PCM_16BIT
            )
            var resampler = Downsampler(sampleRate, TARGET_RATE)

            codec = MediaCodec.createDecoderByType(mime)
            codec.configure(format, null, null, 0)
            codec.start()

            val info = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false
            var emittedSamples = 0L
            var lastPct = -1
            var eosWait = 0
            var firstOutput = true
            var useSyntheticClock = false
            var syntheticClockUs = dropBeforeUs
            // Real media PTS of the first sample queued after seeking. If a decoder
            // resets output PTS to zero, the synthetic clock must start here (the
            // previous sync frame), not at the seek target, or pre-roll is emitted
            // at the wrong timestamp and captions drift.
            var firstInputPtsUs = -1L

            while (running() && !outputDone) {
                if (!inputDone) {
                    val inIdx = codec.dequeueInputBuffer(10_000)
                    if (inIdx >= 0) {
                        val buf = codec.getInputBuffer(inIdx)
                        if (buf == null) {
                            codec.queueInputBuffer(inIdx, 0, 0, 0, 0)
                        } else {
                            val size = extractor.readSampleData(buf, 0)
                            if (size < 0) {
                                codec.queueInputBuffer(
                                    inIdx, 0, 0, 0,
                                    MediaCodec.BUFFER_FLAG_END_OF_STREAM
                                )
                                inputDone = true
                            } else {
                                val pts = extractor.sampleTime.coerceAtLeast(0)
                                if (firstInputPtsUs < 0L) firstInputPtsUs = pts
                                codec.queueInputBuffer(inIdx, 0, size, pts, 0)
                                extractor.advance()
                            }
                        }
                    }
                }

                val outIdx = codec.dequeueOutputBuffer(info, 10_000)
                when {
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val of = codec.outputFormat
                        sampleRate = of.getInteger(MediaFormat.KEY_SAMPLE_RATE, sampleRate)
                        channels = of.getInteger(MediaFormat.KEY_CHANNEL_COUNT, channels).coerceAtLeast(1)
                        encoding = if (of.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                            of.getInteger(MediaFormat.KEY_PCM_ENCODING)
                        } else AudioFormat.ENCODING_PCM_16BIT
                        resampler = Downsampler(sampleRate, TARGET_RATE)
                    }

                    outIdx >= 0 -> {
                        try {
                            if (info.size > 0) {
                                val outBuf = codec.getOutputBuffer(outIdx)
                                if (outBuf != null) {
                                    outBuf.position(info.offset)
                                    outBuf.limit(info.offset + info.size)
                                    val bytes = ByteArray(info.size)
                                    outBuf.get(bytes)
                                    val mono = toMono(bytes, channels, encoding)
                                    var pcm16k = resampler.process(mono)
                                    if (pcm16k.isNotEmpty()) {
                                        // Normally output PTS is the real media time. If a decoder
                                        // resets timestamps to zero after seeking we switch to a
                                        // synthetic clock anchored at the seek target.
                                        val rawPtsUs = info.presentationTimeUs
                                        if (firstOutput && startSeekMs > 0 &&
                                            rawPtsUs >= 0 && rawPtsUs < dropBeforeUs - 3_000_000L
                                        ) {
                                            useSyntheticClock = true
                                            syntheticClockUs =
                                                if (firstInputPtsUs >= 0L) firstInputPtsUs else dropBeforeUs
                                            Log.i(
                                                "HY-AudioDec",
                                                "decoder reset PTS after seek: raw=${rawPtsUs}us " +
                                                    "anchor=${syntheticClockUs}us drop=$dropBeforeUs",
                                            )
                                        }
                                        firstOutput = false
                                        val chunkStartUs = if (useSyntheticClock) syntheticClockUs else rawPtsUs
                                        val originalSize = pcm16k.size
                                        if (useSyntheticClock) {
                                            syntheticClockUs += originalSize * 1_000_000L / TARGET_RATE
                                        }
                                        if (chunkStartUs >= 0 && chunkStartUs < dropBeforeUs) {
                                            val dropCount = ceil(
                                                (dropBeforeUs - chunkStartUs) * TARGET_RATE / 1_000_000.0
                                            ).toInt().coerceAtLeast(0)
                                            pcm16k = if (dropCount >= pcm16k.size) FloatArray(0)
                                            else pcm16k.copyOfRange(dropCount, pcm16k.size)
                                        }
                                        if (pcm16k.isNotEmpty()) {
                                            emittedSamples += pcm16k.size
                                            onPcm16k(pcm16k)
                                        }
                                        if (durationMsHint > 0) {
                                            val timelineMs = startSeekMs + emittedSamples * 1000L / TARGET_RATE
                                            val pct = (timelineMs * 100L / durationMsHint).toInt().coerceIn(0, 99)
                                            if (pct >= lastPct + 3) {
                                                lastPct = pct
                                                onProgress(pct)
                                            }
                                        }
                                    }
                                }
                            }
                            val eos = (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                            codec.releaseOutputBuffer(outIdx, false)
                            if (eos) outputDone = true
                        } catch (t: Throwable) {
                            try { codec.releaseOutputBuffer(outIdx, false) } catch (_: Throwable) {}
                            throw t
                        }
                    }

                    outIdx == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                        if (inputDone) {
                            eosWait++
                            if (eosWait > 300) throw IOException("解码器未返回结束帧")
                        }
                    }
                }
            }
            if (running()) onProgress(100)
        } catch (e: Throwable) {
            if (e is IOException) throw e
            throw IOException("音频解码失败：${e.message ?: e.javaClass.simpleName}", e)
        } finally {
            try { codec?.stop() } catch (_: Throwable) {}
            try { codec?.release() } catch (_: Throwable) {}
            try { extractor?.release() } catch (_: Throwable) {}
        }
    }

    private fun toMono(bytes: ByteArray, channels: Int, encoding: Int): FloatArray {
        val ch = channels.coerceAtLeast(1)
        return when (encoding) {
            AudioFormat.ENCODING_PCM_FLOAT -> {
                val bb = ByteBuffer.wrap(bytes).order(ByteOrder.nativeOrder())
                val frames = bytes.size / 4 / ch
                FloatArray(frames) {
                    var sum = 0f
                    for (c in 0 until ch) sum += bb.float
                    sum / ch
                }
            }
            AudioFormat.ENCODING_PCM_32BIT -> {
                val bb = ByteBuffer.wrap(bytes).order(ByteOrder.nativeOrder())
                val frames = bytes.size / 4 / ch
                FloatArray(frames) {
                    var sum = 0f
                    for (c in 0 until ch) sum += bb.int / 2147483648f
                    sum / ch
                }
            }
            AudioFormat.ENCODING_PCM_8BIT -> {
                val frames = bytes.size / ch
                FloatArray(frames) {
                    var sum = 0f
                    for (c in 0 until ch) {
                        sum += ((bytes[it * ch + c].toInt() and 0xFF) - 128) / 128f
                    }
                    sum / ch
                }
            }
            else -> { // PCM 16-bit is by far the common output
                val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
                val frames = bytes.size / 2 / ch
                FloatArray(frames) {
                    var sum = 0f
                    for (c in 0 until ch) sum += bb.short / 32768f
                    sum / ch
                }
            }
        }
    }

    /** Same intent as the live tap downsampler: anti-alias bucket average down, linear up. */
    private class Downsampler(private val inRate: Int, private val outRate: Int) {
        private val ratio = inRate.toDouble() / outRate.toDouble()
        private val down = inRate > outRate
        private var bucket = 0.0
        private var bucketCount = 0
        private var phase = 0.0
        private var pos = 0.0
        private var prev = 0f

        fun process(input: FloatArray): FloatArray {
            if (inRate == outRate || input.isEmpty()) return input
            if (down) {
                val outCap = ceil(input.size / ratio).toInt() + 2
                val out = FloatArray(outCap)
                var n = 0
                for (v in input) {
                    bucket += v
                    bucketCount++
                    phase += 1.0
                    while (phase >= ratio) {
                        if (n < out.size) out[n++] = (bucket / bucketCount).toFloat()
                        bucket = 0.0
                        bucketCount = 0
                        phase -= ratio
                    }
                }
                return if (n == out.size) out else out.copyOf(n)
            } else {
                val outCap = ceil(input.size / ratio).toInt() + 4
                val out = FloatArray(outCap)
                var n = 0
                while (pos < input.size) {
                    val i = floor(pos).toInt().coerceIn(0, input.size - 1)
                    val frac = (pos - i).toFloat()
                    val a = if (i == 0) prev else input[i - 1]
                    val b = input[i]
                    if (n < out.size) out[n++] = a + (b - a) * frac
                    pos += ratio
                }
                prev = input[input.size - 1]
                pos -= input.size
                if (pos < 0) pos = 0.0
                return if (n == out.size) out else out.copyOf(n)
            }
        }
    }
}