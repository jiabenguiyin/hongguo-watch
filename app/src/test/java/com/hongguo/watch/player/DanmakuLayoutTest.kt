// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.player

import com.hongguo.watch.upstream.DanmakuItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DanmakuLayoutTest {
    @Test
    fun mergesSameTextWithinFiveSeconds() {
        val items = listOf(
            DanmakuItem("1", "好看", 1000),
            DanmakuItem("2", "好看", 2500),
            DanmakuItem("3", "好看", 8000),
        )
        val scheduled = DanmakuLayout.assign(
            items = items,
            lanes = 2,
            travelMs = 6000,
            viewportWidthPx = 400,
            gapPx = 8,
            merge = true,
            measureText = { it.length * 12f },
        )
        assertEquals(2, scheduled.size)
        assertTrue(scheduled[0].text.contains("×2"))
        assertEquals("好看", scheduled[1].text)
    }

    @Test
    fun dropsWhenCannotFitWithoutOverlap() {
        val items = (0 until 20).map { i ->
            DanmakuItem("$i", "很长很长的弹幕文字$i", i * 100L)
        }
        val scheduled = DanmakuLayout.assign(
            items = items,
            lanes = 1,
            travelMs = 8000,
            viewportWidthPx = 200,
            gapPx = 16,
            merge = false,
            allowOverlap = false,
            maxDelayMs = 500,
            measureText = { 180f },
        )
        assertTrue(scheduled.size < items.size)
        assertTrue(scheduled.all { it.lane == 0 })
    }

    @Test
    fun topAreaUsesFewLanesOnRound() {
        assertEquals(1, DanmakuArea.SINGLE.maxLanes(roundScreen = true))
        assertEquals(2, DanmakuArea.TOP.maxLanes(roundScreen = true))
        assertEquals(3, DanmakuArea.TOP.maxLanes(roundScreen = false))
        assertEquals(0, DanmakuArea.OFF.maxLanes(false))
    }

    @Test
    fun playbackSpeedScalesVisualScrollDistanceProportionally() {
        val item = ScheduledDanmaku(
            text = "测试弹幕",
            startMs = 0L,
            lane = 0,
            endMs = 7_500L,
            count = 1,
            widthPx = 100f,
        )
        val viewport = 400
        fun distanceAfterOneSecond(speed: Float): Float {
            var now = 0L
            val clock = DanmakuClock(realtime = { now })
            clock.reconcile(0L, isPlaying = true, speed = speed)
            val startX = item.xAt(clock.current(), viewport)
            now += 1_000L
            val endX = item.xAt(clock.current(), viewport)
            return startX - endX
        }
        val d100 = distanceAfterOneSecond(1.0f)
        assertEquals(d100 * 0.75f, distanceAfterOneSecond(0.75f), 0.5f)
        assertEquals(d100 * 1.25f, distanceAfterOneSecond(1.25f), 0.5f)
        assertEquals(d100 * 1.50f, distanceAfterOneSecond(1.50f), 0.5f)
        assertEquals(d100 * 2.00f, distanceAfterOneSecond(2.00f), 0.5f)
        assertEquals(d100 * 3.00f, distanceAfterOneSecond(3.00f), 0.5f)
    }
}
