package com.hongguo.watch.data.cache

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class VideoCacheBudgetTest {
    private val mb = 1024L * 1024L
    private val gb = 1024L * mb

    @Test
    fun noDownwardJumpAtTwoGiBAndBothModesKeepSystemSpace() {
        var lastAuto = 0L
        var lastMore = 0L
        for (available in (0..8192).map { it * mb } + 128 * gb) {
            val auto = VideoCacheBudget.compute(available, 128 * gb, 0)
            val more = VideoCacheBudget.compute(available, 128 * gb, 0, storeMore = true)
            assertTrue(auto >= lastAuto && more >= lastMore && more >= auto)
            assertTrue(more <= (available - gb).coerceAtLeast(0))
            if (available >= 4 * gb) assertTrue(more <= available - 2 * gb)
            lastAuto = auto
            lastMore = more
        }
        assertTrue(VideoCacheBudget.compute(2 * gb, 16 * gb, 0) >= 409 * mb)
        assertEquals(0L, VideoCacheBudget.compute(gb - 1, 8 * gb, 0, storeMore = true))
        assertEquals(1536 * mb, VideoCacheBudget.compute(4 * gb, 16 * gb, 0, storeMore = true))
        assertEquals(16 * gb, lastMore)
    }

    @Test
    fun downloadingAndPromotingPartFilesDoNotShrinkTheLimit() {
        for (more in listOf(false, true)) {
            val initial = VideoCacheBudget.compute(2 * gb, 8 * gb, 0L, more)
            assertEquals(initial, VideoCacheBudget.compute(2 * gb - 128 * mb, 8 * gb, 128 * mb, more))
        }
    }

    @Test
    fun largerThanOldFixed512OnTypicalWatchFree() {
        // 16GB 表，约 4GB 空闲，无已缓存 → 预算应明显高于旧固定 512MB
        val budget = VideoCacheBudget.compute(
            freeBytes = 4 * gb,
            totalBytes = 16 * gb,
            usedCacheBytes = 0,
        )
        assertTrue("budget=$budget", budget > 512 * mb)
        assertTrue("budget=$budget", budget <= 8 * gb)
    }

    @Test
    fun lowFreeShrinksBelowFloorWhenUsableTight() {
        // 可用 350MB，低于 1GB → 不给缓存预算。
        val budget = VideoCacheBudget.compute(
            freeBytes = 300 * mb,
            totalBytes = 8 * gb,
            usedCacheBytes = 50 * mb,
        )
        assertEquals(0L, budget)
    }

    @Test
    fun includesUsedCacheInUsable() {
        // 若不把 used 加回，free 变小会虚压预算；加回后应接近「清空前」容量
        val withUsed = VideoCacheBudget.compute(
            freeBytes = 2 * gb,
            totalBytes = 16 * gb,
            usedCacheBytes = 1 * gb,
        )
        val empty = VideoCacheBudget.compute(
            freeBytes = 3 * gb,
            totalBytes = 16 * gb,
            usedCacheBytes = 0,
        )
        assertEquals(empty, withUsed)
    }

    @Test
    fun neverExceedsUsable() {
        val free = 900 * mb
        val total = 4 * gb
        val used = 100 * mb
        val headroom = maxOf(128 * mb, (total * 0.05).toLong())
        val usable = (free + used - headroom).coerceAtLeast(0)
        val budget = VideoCacheBudget.compute(free, total, used)
        assertTrue(budget <= usable)
    }

    @Test
    fun capsAtCeiling() {
        val budget = VideoCacheBudget.compute(
            freeBytes = 64 * gb,
            totalBytes = 128 * gb,
            usedCacheBytes = 0,
        )
        assertEquals(VideoCacheBudget.CEILING_BYTES, budget)
    }

    @Test
    fun largePhoneWithLowFreeSpaceStillGetsBudget() {
        // 128GB 手机只剩 5.9GB：可用 ≥ 2GB，留 2GB 后约 1.56GB 预算。
        val budget = VideoCacheBudget.compute(
            freeBytes = 5_900 * mb,
            totalBytes = 128 * gb,
            usedCacheBytes = 0,
        )
        assertTrue("budget=$budget", budget > 1 * gb)
        assertTrue("budget=$budget", budget <= (5_900 - 2_048) * mb)
    }

    @Test
    fun lowFreeBetweenOneAndTwoGbReservesOneGb() {
        val budget = VideoCacheBudget.compute(
            freeBytes = 1_500 * mb,
            totalBytes = 128 * gb,
            usedCacheBytes = 0,
        )
        // 可用 1.5GB，预留 1GB；usable=512MB，floor=256MB，raw=204.8MB → 取 floor 256MB。
        assertEquals(256 * mb, budget)
    }

    @Test
    fun belowOneGbGivesNoBudget() {
        assertEquals(
            0L,
            VideoCacheBudget.compute(
                freeBytes = 900 * mb,
                totalBytes = 128 * gb,
                usedCacheBytes = 0,
            ),
        )
    }
}
