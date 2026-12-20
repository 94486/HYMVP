package com.hymvp.player.net

import kotlin.math.min

/**
 * Small LRU of fetched byte ranges. MediaExtractor reads container metadata
 * (4-8 byte stsz/stco entries in the moov box) between every audio sample
 * read. Serving those from a small metadata block and reading audio/video
 * payload in large 512 KiB ranges avoids both metadata thrash and one network
 * round-trip per audio frame. Large reads also collapse the hundreds of tiny
 * per-frame Range/SMB requests that used to stall Jellyfin and SMB caption
 * pre-generation.
 *
 * Fetch sizing adapts to the access pattern:
 *  - tiny metadata reads -> 16 KiB block (covers thousands of table entries)
 *  - sample/stream reads -> 512 KiB block (amortised over many audio frames)
 */
internal class AdaptiveRangeCache(
    private val maxBlocks: Int = 6,
    private val smallReadThreshold: Int = 64,
    private val smallBlockSize: Int = 16 * 1024,
    private val dataBlockSize: Int = 512 * 1024,
) {
    private class Block(val start: Long, val data: ByteArray) {
        val end: Long get() = start + data.size
    }

    private val blocks = ArrayDeque<Block>()

    var readCalls = 0L
        private set
    var fetchCount = 0L
        private set
    var fetchedBytes = 0L
        private set
    var fetchNanos = 0L
        private set

    fun readAt(
        position: Long,
        buffer: ByteArray,
        offset: Int,
        size: Int,
        totalSize: Long,
        fetcher: (Long, Int) -> ByteArray,
    ): Int {
        if (size == 0) return 0
        if (position < 0 || position >= totalSize) return -1
        val want = min(size.toLong(), totalSize - position).toInt()
        var done = 0
        var pos = position
        while (done < want) {
            val cached = find(pos)
            if (cached != null) {
                val rel = (pos - cached.start).toInt()
                val n = min(want - done, cached.data.size - rel)
                System.arraycopy(cached.data, rel, buffer, offset + done, n)
                done += n
                pos += n
                continue
            }
            val remaining = want - done
            val fetchSize = chooseFetchSize(pos, remaining, totalSize)
            val t0 = System.nanoTime()
            val data = fetcher(pos, fetchSize)
            fetchNanos += System.nanoTime() - t0
            if (data.isEmpty()) break
            fetchCount++
            fetchedBytes += data.size
            val block = Block(pos, data)
            blocks.addFirst(block)
            while (blocks.size > maxBlocks) blocks.removeLast()
        }
        readCalls++
        return if (done > 0) done else -1
    }

    private fun find(pos: Long): Block? {
        var i = 0
        while (i < blocks.size) {
            val b = blocks[i]
            if (pos >= b.start && pos < b.end) {
                if (i > 0) {
                    blocks.removeAt(i)
                    blocks.addFirst(b)
                }
                return b
            }
            i++
        }
        return null
    }

    private fun chooseFetchSize(pos: Long, want: Int, totalSize: Long): Int {
        val preferred = if (want <= smallReadThreshold) smallBlockSize else maxOf(want, dataBlockSize)
        return min(preferred.toLong(), totalSize - pos).toInt().coerceAtLeast(1)
    }
}