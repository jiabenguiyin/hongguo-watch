// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.player

import com.hongguo.watch.upstream.DanmakuItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DanmakuLayoutTest {
    @Test
    fun backfillBeforePreloadedWindowPreservesExistingAndPopulatesEarlierLanes() {
        fun page(start: Long) = List(6) { DanmakuItem("$start-$it", "text-$start-$it", start + 3_000 + it * 200) }
        for (lanes in 1..4) {
            val existing = DanmakuLayout.assign(page(60_000), lanes, 7_500, 400, 8, measureText = { 55f })
            val result = DanmakuLayout.assignIncremental(existing, page(30_000), lanes, 7_500, 400, 8,
                nowMs = 31_200, measureText = { 55f })
            assertEquals(existing, result.filter { it.startMs >= 60_000 })
            assertEquals(if (lanes == 1) 4 else 6, result.count { it.startMs < 60_000 })
            assertEquals(result.sortedBy { it.startMs }, result)
        }
    }

    @Test
    fun backfillChecksBothNeighborsOnSameLane() {
        val existing = listOf(
            ScheduledDanmaku("one", 0, 0, 7500, 1, 100f),
            ScheduledDanmaku("two", 4_000, 0, 11500, 1, 100f),
        )
        val combined = DanmakuLayout.assignIncremental(existing, listOf(
            DanmakuItem("gap", "gap", 100), DanmakuItem("too-wide", "wide", 2_100)),
            1, 7500, 400, 8, nowMs=0, measureText = { if (it == "wide") 400f else 100f })
        assertEquals(listOf("one", "gap", "two"), combined.map { it.text })
        assertEquals(1_620L, combined[1].startMs)
    }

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

    @Test
    fun incrementalAssignPreservesInFlightItemsAndNeverPopsInMidScreen() {
        val window1 = (0 until 10).map { i ->
            DanmakuItem("w1_$i", "第一窗$i", i * 1_000L)
        }
        val initial = DanmakuLayout.assignIncremental(
            existing = emptyList(),
            incoming = window1,
            lanes = 3,
            travelMs = 7_500,
            viewportWidthPx = 400,
            gapPx = 8,
            nowMs = 0L,
            merge = true,
            measureText = { 80f },
        )
        assertEquals(10, initial.size)

        // 播放到 6_000ms 时到达第二窗（包含陈旧迟到、刚迟到 800ms、以及未来条目）
        val window2 = listOf(
            DanmakuItem("old", "太陈旧不应刷出", 2_000L),
            DanmakuItem("slight_late", "刚迟到应从右边缘入场", 5_200L),
            DanmakuItem("future", "第二窗未来弹幕", 30_000L),
        )
        val merged = DanmakuLayout.assignIncremental(
            existing = initial,
            incoming = window2,
            lanes = 3,
            travelMs = 7_500,
            viewportWidthPx = 400,
            gapPx = 8,
            nowMs = 6_000L,
            merge = true,
            measureText = { 80f },
        )
        // 所有第一窗已排条目完全原样保留（轨道/起止时间/文案零变化，绝不中途消失或跳轨）
        for (orig in initial) {
            assertTrue("in-flight item must remain intact: $orig", orig in merged)
        }
        // 太陈旧条目（2_000ms < 6_000 - 1_500）被丢弃
        assertTrue(merged.none { it.text == "太陈旧不应刷出" })
        // 刚迟到条目从 >= 6_000ms 入场（xAt(6_000) == viewportWidthPx，绝不在屏幕中间凭空出现）
        val slightLate = merged.first { it.text == "刚迟到应从右边缘入场" }
        assertTrue(slightLate.startMs >= 6_000L)
        assertTrue(slightLate.xAt(6_000L, 400) >= 400f)
        // 未来条目正常排入
        val future = merged.first { it.text == "第二窗未来弹幕" }
        assertEquals(30_000L, future.startMs)
    }
}
