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

    @Test
    fun speedSwitchMidPlaybackDoesNotJumpClock() {
        var now = 10_000L
        val clock = DanmakuClock(hardSeekThresholdMs = 800L, realtime = { now })
        // 1.0x 播放 600ms：位置 600ms（仍在硬校正阈值内）
        clock.reconcile(0L, isPlaying = true, speed = 1f)
        now += 600L
        assertEquals(600L, clock.current())

        // 切到 2.0x：不得把之前 600ms 乘以 2 导致瞬间跳到 1200ms
        clock.reconcile(600L, isPlaying = true, speed = 2f)
        assertEquals(600L, clock.current())

        // 之后按 2.0x 推进 400ms 现实时间 → +800ms 视频时间 = 1400ms
        now += 400L
        assertEquals(1_400L, clock.current())

        // 再切回 0.75x：不得瞬间回跳
        clock.reconcile(1_400L, isPlaying = true, speed = 0.75f)
        assertEquals(1_400L, clock.current())
        now += 400L
        assertEquals(1_700L, clock.current())
    }
}
