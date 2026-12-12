// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlayerSeekTrackerTest {
    @Test
    fun holdsTargetUntilEngineCatchesUp() {
        val tracker = PlayerSeekTracker(settleTimeoutMs = 1_500L, settleToleranceMs = 1_500L)
        assertEquals(45_000L, tracker.onSeekRequested(45_000L, durationMs = 90_000L, nowElapsedMs = 1_000L))
        assertTrue(tracker.hasPendingSeek())

        // IJK/Media3 异步 seek 尚未生效，仍报旧位置 10_000ms → 保持 45_000ms 不回弹
        assertEquals(45_000L, tracker.resolvePosition(10_000L, durationMs = 90_000L, nowElapsedMs = 1_400L))
        assertTrue(tracker.hasPendingSeek())

        // 引擎追到 45_200ms（在容差内）→ 解除锁定并跟随真实进度
        assertEquals(45_200L, tracker.resolvePosition(45_200L, durationMs = 90_000L, nowElapsedMs = 1_700L))
        assertFalse(tracker.hasPendingSeek())
        assertEquals(45_800L, tracker.resolvePosition(45_800L, durationMs = 90_000L, nowElapsedMs = 2_300L))
    }

    @Test
    fun releasesHoldAfterTimeout() {
        val tracker = PlayerSeekTracker(settleTimeoutMs = 1_500L, settleToleranceMs = 1_000L)
        tracker.onSeekRequested(60_000L, durationMs = 90_000L, nowElapsedMs = 5_000L)
        assertEquals(20_000L, tracker.resolvePosition(20_000L, durationMs = 90_000L, nowElapsedMs = 6_500L))
        assertFalse(tracker.hasPendingSeek())
    }

    @Test
    fun clearCancelsPendingHoldAndPermilleClamps() {
        val tracker = PlayerSeekTracker()
        tracker.onSeekRequested(120_000L, durationMs = 90_000L, nowElapsedMs = 100L)
        assertEquals(90_000L, tracker.resolvePosition(5_000L, durationMs = 90_000L, nowElapsedMs = 200L))
        tracker.clear()
        assertFalse(tracker.hasPendingSeek())
        assertEquals(5_000L, tracker.resolvePosition(5_000L, durationMs = 90_000L, nowElapsedMs = 300L))

        assertEquals(0, PlayerSeekTracker.progressPermille(5_000L, 0L))
        assertEquals(500, PlayerSeekTracker.progressPermille(45_000L, 90_000L))
        assertEquals(1000, PlayerSeekTracker.progressPermille(120_000L, 90_000L))
    }
}
