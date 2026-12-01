// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.player

import org.junit.Assert.assertEquals
import org.junit.Test

class DanmakuClockTest {
    @Test
    fun hardSeeksOnLargeDrift() {
        var now = 1_000L
        val clock = DanmakuClock(hardSeekThresholdMs = 500L, realtime = { now })
        clock.reconcile(0L, isPlaying = true, speed = 1f)
        now += 200L
        assertEquals(200L, clock.current())
        // 播放器跳到 5000：硬校正
        clock.reconcile(5_000L, isPlaying = true, speed = 1f)
        assertEquals(5_000L, clock.current())
        now += 100L
        assertEquals(5_100L, clock.current())
    }

    @Test
    fun freezesWhilePaused() {
        var now = 0L
        val clock = DanmakuClock(realtime = { now })
        clock.reconcile(1_000L, isPlaying = true, speed = 1f)
        now += 300L
        clock.reconcile(1_300L, isPlaying = false, speed = 1f)
        now += 5_000L
        assertEquals(1_300L, clock.current())
    }

    @Test
    fun playbackSpeedAdvancesClockOnly() {
        var now = 0L
        val clock = DanmakuClock(realtime = { now })
        clock.reconcile(0L, isPlaying = true, speed = 2f)
        now += 500L
        assertEquals(1_000L, clock.current())
    }
}
