// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.player

/**
 * 排布时间决定何时可以入场，第一次实际绘制决定从右边缘开始滚动的时间。
 * 换窗或重排只更新候选表，不替换已经入场的弹幕。
 */
internal class DanmakuFrames {
    private val active = ArrayList<ScheduledDanmaku>(DanmakuLayout.MAX_ON_SCREEN)
    private val shown = HashSet<String>()
    private var lastFrameMs = 0L
    private var earliestStartMs = 0L
    var motionMs = 0L
        private set

    fun reset(positionMs: Long = 0L) {
        active.clear()
        shown.clear()
        lastFrameMs = positionMs
        earliestStartMs = positionMs
        motionMs = positionMs
    }

    /** The current window can be replaced without interrupting comments already on screen. */
    fun retainSources(schedule: List<ScheduledDanmaku>) {
        if (shown.isEmpty()) return
        val retained = schedule.mapTo(HashSet()) { it.sourceKey }
        for (item in active) retained.add(item.sourceKey)
        shown.retainAll(retained)
    }

    fun needsFrame(schedule: List<ScheduledDanmaku>, positionMs: Long): Boolean {
        if (active.isNotEmpty()) return true
        if (schedule.isEmpty()) return false
        val next = firstCandidate(schedule, positionMs)
        return next < schedule.size && schedule[next].startMs <= positionMs
    }

    /**
     * 计算下一条尚未入场的弹幕预计入场时间（媒体毫秒）：
     * - 有在屏弹幕或已到期弹幕 → 返回 [positionMs]（应立刻绘制）；
     * - 当前排布表后续还有未展示的弹幕 → 返回其 `startMs`（可休眠至该时刻再唤醒 VSync）；
     * - 后续已无待播弹幕 → 返回 `null`（彻底停转 Choreographer，直到新窗口到达）。
     */
    fun nextEntryTimeMs(schedule: List<ScheduledDanmaku>, positionMs: Long): Long? {
        if (active.isNotEmpty()) return positionMs
        if (schedule.isEmpty()) return null
        val start = firstCandidate(schedule, positionMs)
        for (i in start until schedule.size) {
            val item = schedule[i]
            if (item.sourceKey in shown) continue
            if (positionMs > item.latestEntryMs) continue
            return if (item.startMs <= positionMs) positionMs else item.startMs
        }
        return null
    }

    private fun firstCandidate(schedule: List<ScheduledDanmaku>, positionMs: Long): Int =
        DanmakuLayout.firstStartingAfter(
            schedule,
            maxOf(earliestStartMs, positionMs - DanmakuLayout.LATE_JOIN_WINDOW_MS) - 1,
        )

    fun frameAt(
        schedule: List<ScheduledDanmaku>,
        positionMs: Long,
        lanes: Int,
        viewportPx: Int,
        gapPx: Int,
        textSizePx: Float = 0f,
    ): List<ScheduledDanmaku> {
        val delta = positionMs - lastFrameMs
        if (delta < -DanmakuLayout.LATE_JOIN_WINDOW_MS ||
            (active.isNotEmpty() && delta > DanmakuLayout.LATE_JOIN_WINDOW_MS)
        ) reset(positionMs)
        // Normal low-fps frames must consume the whole video delta. Only smooth isolated
        // corrections, then pay back the remaining drift gradually while time advances.
        val step = when {
            delta <= 0L -> 0L
            delta > CORRECTION_MS -> 150L
            else -> delta + minOf(delta / 2, 50L)
        }
        motionMs = if (active.isEmpty()) positionMs else positionMs.coerceIn(motionMs, motionMs + step)
        lastFrameMs = maxOf(lastFrameMs, positionMs)
        for (i in active.lastIndex downTo 0) {
            val item = active[i]
            if (item.endMs <= motionMs || item.lane >= lanes) active.removeAt(i)
        }

        for (index in firstCandidate(schedule, positionMs) until schedule.size) {
            val item = schedule[index]
            if (item.startMs > positionMs || active.size >= DanmakuLayout.MAX_ON_SCREEN) break
            if (item.lane !in 0 until lanes || item.sourceKey in shown || positionMs > item.latestEntryMs) continue
            // An entry rounded to the next frame should still clear the lane on time.
            // A genuinely late delivery gets its full trip, starting at the right edge.
            val rounding = (positionMs - item.startMs).takeIf { it in 1..delta && delta <= CORRECTION_MS } ?: 0L
            val duration = (item.endMs - item.startMs - rounding).coerceAtLeast(1L)
            val previous = active.lastOrNull { it.lane == item.lane }
            if (previous != null) {
                // 前一条可能也晚到了，按实际入场时间重新检查入口和出口处的间距。
                val prevDuration = previous.endMs - previous.startMs
                val entry = DanmakuLayout.clearanceMs(prevDuration, previous.widthPx, viewportPx, gapPx)
                val exit = DanmakuLayout.clearanceMs(duration, item.widthPx, viewportPx, gapPx)
                if (motionMs < maxOf(previous.startMs + entry, previous.endMs - duration + exit)) continue
            }
            shown.add(item.sourceKey)
            active.add(item.copy(startMs = motionMs, endMs = motionMs + duration, entryTextSizePx = textSizePx))
        }
        return active
    }

    private companion object {
        const val CORRECTION_MS = 500L
    }
}
