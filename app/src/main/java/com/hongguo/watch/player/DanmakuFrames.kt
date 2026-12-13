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

    fun needsFrame(schedule: List<ScheduledDanmaku>, positionMs: Long): Boolean {
        if (active.isNotEmpty()) return true
        if (schedule.isEmpty()) return false
        val next = firstCandidate(schedule, positionMs)
        return next < schedule.size && schedule[next].startMs <= positionMs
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
    ): List<ScheduledDanmaku> {
        // 短暂缓冲、掉帧或内核校时不让旧弹幕倒退或一步跳过半屏。主动拖动由 reset 处理。
        val delta = positionMs - lastFrameMs
        if (delta < -DanmakuLayout.LATE_JOIN_WINDOW_MS) reset(positionMs)
        motionMs = if (active.isEmpty()) positionMs else motionMs + delta.coerceIn(0L, MAX_STEP_MS)
        lastFrameMs = positionMs
        for (i in active.lastIndex downTo 0) {
            val item = active[i]
            if (item.endMs <= motionMs || item.lane >= lanes) active.removeAt(i)
        }

        for (index in firstCandidate(schedule, positionMs) until schedule.size) {
            val item = schedule[index]
            if (item.startMs > positionMs || active.size >= DanmakuLayout.MAX_ON_SCREEN) break
            if (item.lane !in 0 until lanes || item.sourceKey in shown) continue
            val duration = item.endMs - item.startMs
            val previous = active.lastOrNull { it.lane == item.lane }
            if (previous != null) {
                // 前一条可能也晚到了，按实际入场时间重新检查入口和出口处的间距。
                val prevDuration = previous.endMs - previous.startMs
                val entry = DanmakuLayout.clearanceMs(prevDuration, previous.widthPx, viewportPx, gapPx)
                val exit = DanmakuLayout.clearanceMs(duration, item.widthPx, viewportPx, gapPx)
                if (motionMs < maxOf(previous.startMs + entry, previous.endMs - duration + exit)) continue
            }
            shown.add(item.sourceKey)
            active.add(item.copy(startMs = motionMs, endMs = motionMs + duration))
        }
        return active
    }

    private companion object {
        // 低端表 30 fps、3 倍速时每帧约推进 100 ms 视频时间。
        const val MAX_STEP_MS = 150L
    }
}
