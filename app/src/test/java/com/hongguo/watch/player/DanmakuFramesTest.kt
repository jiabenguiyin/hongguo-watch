// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.player

import com.hongguo.watch.upstream.DanmakuItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class DanmakuFramesTest {
    private val frames = DanmakuFrames()
    private val width = 400
    private fun draw(ms: Long, schedule: List<ScheduledDanmaku>) =
        frames.frameAt(schedule, ms, lanes = 2, viewportPx = width, gapPx = 8)

    private fun comment(start: Long, key: String = "one", lane: Int = 0) =
        ScheduledDanmaku(key, start, lane, start + 7_500, 1, 100f, key)

    @Test
    fun slowMeasurementAndMissedFirstDrawEnterAtTheEdgeAndTravelTheWholeWidth() {
        val plan = DanmakuLayout.assignIncremental(
            emptyList(), listOf(DanmakuItem("1", "一条很长的弹幕", 6_000)),
            lanes = 1, travelMs = 7_500, viewportWidthPx = width, gapPx = 8, nowMs = 6_000,
            measureText = { 600f },
        )
        // 工作线程在 6 秒排好，主线程直到 7.2 秒才有空绘制。原算法首帧已在 x=240。
        assertEquals(240f, plan.single().xAt(7_200, width), 0.01f)
        val first = draw(7_200, plan).single()
        assertEquals(400f, first.xAt(frames.motionMs, width), 0f)
        for (time in 7_300L..14_600L step 100L) {
            assertSame(first, draw(time, plan).single())
        }
        assertTrue(first.xAt(frames.motionMs, width) + first.widthPx > 0)
        assertTrue(draw(14_700, plan).isEmpty())
        assertFalse(frames.needsFrame(plan, 14_800))
    }

    @Test
    fun refreshAndReflowKeepExistingTextInMotionWithoutDuplicatingIt() {
        val original = comment(1_000)
        val flight = draw(1_000, listOf(original)).single()
        for (time in 1_100L..2_000L step 100L) draw(time, listOf(original))
        val changed = comment(1_950, lane = 1).copy(text = "one ×2", count = 2)
        val next = comment(2_000, "two", 1)
        val refreshed = draw(2_100, listOf(changed, next))
        assertEquals(2, refreshed.size)
        assertSame(flight, refreshed.first())
        assertEquals(0, flight.lane)
        assertEquals(400f, refreshed.last().xAt(frames.motionMs, width), 0f)
        assertTrue(flight.xAt(frames.motionMs, width) < 400f)
        // 旧条目即使已从排布表移除也要滚完。
        assertSame(flight, draw(2_200, listOf(next)).first())
    }

    @Test
    fun emptyRefreshThenLongNetworkGapDoesNotFlashOrRepopulateTheMiddle() {
        val first = draw(0, listOf(comment(0))).single()
        for (time in 100L..7_400L step 100L) {
            assertTrue(frames.needsFrame(emptyList(), time))
            assertSame(first, draw(time, emptyList()).single())
        }
        assertTrue(draw(7_500, emptyList()).isEmpty())
        assertFalse(frames.needsFrame(emptyList(), 11_900))
        // 空屏 4.5 秒后，旧条目和刚到期的新条目一起返回。
        val batch = listOf(comment(8_500, "stale"), comment(11_000, "fresh", lane = 1))
        val resumed = draw(12_000, batch).single()
        assertEquals("fresh", resumed.sourceKey)
        assertEquals(width.toFloat(), resumed.xAt(frames.motionMs, width), 0f)
        draw(12_040, batch)
        assertTrue(resumed.xAt(frames.motionMs, width) in 395f..399f)
    }

    @Test
    fun delayedEntryReservesClearanceForNextItemOnTheSameLane() {
        val plan = listOf(comment(0), comment(1_620, "two"))
        draw(1_200, plan)
        for (time in 1_300L..2_800L step 100L) assertEquals(1, draw(time, plan).size)
        val pair = draw(2_900, plan)
        assertEquals(2, pair.size)
        assertTrue(pair.first().xAt(frames.motionMs, width) + 100 + 8 <= width)
        assertEquals(400f, pair.last().xAt(frames.motionMs, width), 0f)
    }

    @Test
    fun fullOfflineScheduleSkipsStaleItemsAndAllowsReplayFromSeekTarget() {
        val plan = listOf(comment(3_000), comment(10_000, "new"))
        assertTrue(draw(9_000, plan).isEmpty())
        assertFalse(frames.needsFrame(plan, 9_999))
        assertTrue(frames.needsFrame(plan, 10_010))
        assertEquals(400f, draw(10_010, plan).single().xAt(frames.motionMs, width), 0f)
        frames.reset(10_020)
        assertTrue(draw(10_020, plan).isEmpty())
        frames.reset(3_000)
        assertEquals("one", draw(3_000, plan).single().text)
        frames.reset(10_000)
        assertEquals("new", draw(10_000, plan).single().text)
    }

    @Test
    fun pausedOrCorrectedClockDoesNotMoveTextBackwardsOrTeleportIt() {
        val plan = listOf(comment(1_000))
        val flight = draw(1_000, plan).single()
        draw(1_100, plan)
        val x = flight.xAt(frames.motionMs, width)
        draw(1_100, plan)
        assertEquals(x, flight.xAt(frames.motionMs, width), 0f)
        draw(800, plan)
        assertEquals(x, flight.xAt(frames.motionMs, width), 0f)
        draw(2_000, plan)
        assertTrue(flight.xAt(frames.motionMs, width) in (x - 10f)..x)
    }

    @Test
    fun resumingAfterLongGapDropsOldFlightsAndAdmitsCurrentFromRight() {
        val plan = listOf(comment(0), comment(10_000, "now"))
        for (ms in 0L..1_000 step 50) draw(ms, plan)
        val current = draw(10_000, plan).single()
        assertEquals("now", current.text)
        assertEquals(400f, current.xAt(frames.motionMs, width), 0f)
        assertSame(current, draw(10_050, plan).single())
    }

    @Test
    fun lateNetworkAndLateMeasureDoNotEachGetAFullGracePeriod() {
        val plan = DanmakuLayout.assignIncremental(emptyList(), listOf(DanmakuItem("1", "old", 9_000)),
            1, 7_500, 400, 8, 10_500, measureText = { 90f })
        assertTrue(draw(12_000, plan).isEmpty())
        frames.reset()
        assertEquals(1, draw(10_500, plan).size)
    }

    @Test
    fun changingSizeOnlyAffectsNewEntries() {
        val first = comment(0)
        val old = frames.frameAt(listOf(first), 0, 2, width, 8, 21f).single()
        val plan = listOf(first.copy(widthPx = 150f), comment(500, "larger", 1))
        val two = frames.frameAt(plan, 500, 2, width, 8, 30f)
        assertSame(old, two.first())
        assertEquals(21f, two.first().entryTextSizePx, 0f)
        assertEquals(30f, two.last().entryTextSizePx, 0f)
        for (ms in 600L..7_400 step 100) draw(ms, plan)
        assertTrue(old.xAt(frames.motionMs, width) + old.widthPx in 0f..7f)
        assertEquals("larger", draw(7_500, plan).single().text)
    }

    @Test
    fun denseFastPlaybackAccountsForEntireFrameIntervalWithoutOverlap() {
        val plan = DanmakuLayout.assign(List(30) { DanmakuItem("k$it", "m$it", it * 2_000L) },
            1, 7_500, width, 8, merge = false, measureText = { 120f })
        for (step in listOf(16L, 33L, 50L, 100L, 150L, 200L, 300L)) {
            frames.reset()
            val seen = mutableSetOf<String>()
            for (time in 0L until 60_000L step step) {
                val items = draw(time, plan)
                for ((i, item) in items.withIndex()) {
                    val x = item.xAt(frames.motionMs, width)
                    if (seen.add(item.sourceKey)) assertEquals(width.toFloat(), x, 0f)
                    if (i != 0) {
                        val prev = items[i - 1]
                        assertTrue("step=$step t=$time", prev.xAt(frames.motionMs, width) + prev.widthPx <= x)
                    }
                }
            }
            assertEquals("step=$step", 30, seen.size)
        }
    }

    @Test
    fun nextEntryTimeReportsExactWakeTimeAndNullWhenExhausted() {
        assertEquals(null, frames.nextEntryTimeMs(emptyList(), 0L))
        val plan = listOf(comment(5_000, "first"), comment(18_000, "second"))
        assertEquals(5_000L, frames.nextEntryTimeMs(plan, 1_000L))
        assertEquals(5_000L, frames.nextEntryTimeMs(plan, 5_000L))
        // 入场后在屏期间返回当前时刻（需持续推进）
        assertEquals(1, draw(5_000L, plan).size)
        assertEquals(6_000L, frames.nextEntryTimeMs(plan, 6_000L))
        // 离屏后返回下一条入场时刻，期间无需 VSync 空转
        assertTrue(draw(12_600L, plan).isEmpty())
        assertEquals(18_000L, frames.nextEntryTimeMs(plan, 12_600L))
        // 全部播完后返回 null，彻底休眠 Choreographer
        assertEquals(1, draw(18_000L, plan).size)
        assertTrue(draw(26_000L, plan).isEmpty())
        assertEquals(null, frames.nextEntryTimeMs(plan, 26_000L))
    }
}
