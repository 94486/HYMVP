package com.hymvp.player.net

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class AdaptiveRangeCacheTest {

    private val totalSize = 1_000L

    private fun byteAt(pos: Long, offset: Int): Byte = ((pos + offset) % 251).toByte()

    private fun newCache(maxBlocks: Int = 2): Pair<AdaptiveRangeCache, MutableList<Pair<Long, Int>>> {
        val calls = ArrayList<Pair<Long, Int>>()
        val cache = AdaptiveRangeCache(
            maxBlocks = maxBlocks,
            smallReadThreshold = 8,
            smallBlockSize = 16,
            dataBlockSize = 32,
        )
        return cache to calls
    }

    private fun read(
        cache: AdaptiveRangeCache,
        calls: MutableList<Pair<Long, Int>>,
        position: Long,
        size: Int,
    ): Pair<Int, ByteArray> {
        val buf = ByteArray(size)
        val n = cache.readAt(position, buf, 0, size, totalSize) { pos, len ->
            calls.add(pos to len)
            ByteArray(len) { i -> byteAt(pos, i) }
        }
        return n to buf
    }

    @Test
    fun smallReadFetchesSmallBlockAndServesFollowUpsFromCache() {
        val (cache, calls) = newCache()

        val (n1, b1) = read(cache, calls, 0, 8)
        assertEquals(8, n1)
        assertEquals(listOf(0L to 16), calls)
        assertArrayEquals(ByteArray(8) { i -> byteAt(0, i) }, b1)

        val (n2, b2) = read(cache, calls, 4, 4)
        assertEquals(4, n2)
        assertEquals(1, calls.size)
        assertArrayEquals(ByteArray(4) { i -> byteAt(4, i) }, b2)
        assertEquals(2L, cache.readCalls)
        assertEquals(1L, cache.fetchCount)
        assertEquals(16L, cache.fetchedBytes)
    }

    @Test
    fun readCrossingBlockBoundaryFetchesNextBlock() {
        val (cache, calls) = newCache()

        read(cache, calls, 0, 4)
        val (n, buf) = read(cache, calls, 12, 8)

        assertEquals(8, n)
        assertEquals(listOf(0L to 16, 16L to 16), calls)
        assertArrayEquals(ByteArray(8) { i -> byteAt(12, i) }, buf)
    }

    @Test
    fun largeReadUsesDataBlockSizeAtLeastRequested() {
        val (cache, calls) = newCache()

        val (n, buf) = read(cache, calls, 100, 40)

        assertEquals(40, n)
        assertEquals(listOf(100L to 40), calls)
        assertArrayEquals(ByteArray(40) { i -> byteAt(100, i) }, buf)
    }

    @Test
    fun readIsClampedAtTotalSizeAndPastEndReturnsMinusOne() {
        val (cache, calls) = newCache()

        val (n, buf) = read(cache, calls, 995, 20)
        assertEquals(5, n)
        assertEquals(listOf(995L to 5), calls)
        assertArrayEquals(ByteArray(5) { i -> byteAt(995, i) }, buf.copyOf(n))

        val after = read(cache, calls, 1_000, 4)
        assertEquals(-1, after.first)
        val negative = read(cache, calls, -1, 4)
        assertEquals(-1, negative.first)
    }

    @Test
    fun emptyFetchStopsWithoutBusyLoop() {
        val cache = AdaptiveRangeCache(maxBlocks = 2, smallReadThreshold = 8, smallBlockSize = 16, dataBlockSize = 32)
        val buf = ByteArray(8)

        val n = cache.readAt(0, buf, 0, 8, totalSize) { _, _ -> ByteArray(0) }

        assertEquals(-1, n)
        assertEquals(0L, cache.fetchCount)
    }

    @Test
    fun leastRecentlyUsedBlockIsEvicted() {
        val (cache, calls) = newCache(maxBlocks = 2)

        read(cache, calls, 0, 4)
        read(cache, calls, 300, 4)
        read(cache, calls, 600, 4)
        assertEquals(3, calls.size)

        read(cache, calls, 0, 4)
        assertEquals(4, calls.size)
        assertEquals(0L to 16, calls.last())
    }

    @Test
    fun zeroSizeReadReturnsZeroWithoutFetch() {
        val (cache, calls) = newCache()

        val n = cache.readAt(0, ByteArray(1), 0, 0, totalSize) { _, _ ->
            calls.add(0L to 0)
            ByteArray(0)
        }

        assertEquals(0, n)
        assertEquals(0, calls.size)
    }
}
