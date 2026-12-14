// SPDX-License-Identifier: GPL-3.0-only
// Adapted from N3urda/hongguoTV DanmakuLayout (GPL-3.0-only); watch defaults: few lanes, no overlap.
package com.hongguo.watch.player

import com.hongguo.watch.upstream.DanmakuItem
import kotlin.math.ceil

data class ScheduledDanmaku(
    val text: String,
    val startMs: Long,
    val lane: Int,
    val endMs: Long,
    val count: Int,
    val widthPx: Float,
    val sourceKey: String = "$startMs:$text",
    val latestEntryMs: Long = startMs + DanmakuLayout.LATE_JOIN_WINDOW_MS,
    val entryTextSizePx: Float = 0f,
) {
    fun xAt(timeMs: Long, viewportWidthPx: Int): Float =
        viewportWidthPx - (viewportWidthPx + widthPx) * (timeMs - startMs).toFloat() / (endMs - startMs)
}

data class DanmakuRegion(val topPx: Int, val heightPx: Int) {
    fun laneCount(textHeightPx: Int, lineHeightPx: Int, maxRows: Int): Int =
        if (heightPx < textHeightPx) {
            0
        } else {
            minOf(maxRows, 1 + (heightPx - textHeightPx) / lineHeightPx.coerceAtLeast(1))
        }
}

enum class DanmakuArea(val preference: String, val labelResHint: String, private val fraction: Float) {
    SINGLE("single", "只显一行", 0.2f),
    TOP("top", "上方", 0.45f),
    FULL("full", "全屏", 1f),
    OFF("off", "关闭", 0f);

    fun region(viewHeightPx: Int, topInsetPx: Int, bottomInsetPx: Int, textHeightPx: Int): DanmakuRegion {
        if (this == OFF) return DanmakuRegion(0, 0)
        val available = (viewHeightPx - topInsetPx - bottomInsetPx).coerceAtLeast(0)
        val height = when (this) {
            SINGLE -> textHeightPx.coerceAtMost(available)
            else -> (available * fraction).toInt().coerceAtLeast(textHeightPx).coerceAtMost(available)
        }
        return DanmakuRegion(topInsetPx, height)
    }

    fun maxLanes(roundScreen: Boolean): Int = when (this) {
        SINGLE -> 1
        TOP -> if (roundScreen) 2 else 3
        FULL -> if (roundScreen) 3 else 4
        OFF -> 0
    }

    companion object {
        fun fromPreference(value: String?): DanmakuArea =
            entries.firstOrNull { it.preference == value } ?: TOP
    }
}

object DanmakuLayout {
    const val MIN_GAP_MS = 400L
    const val MAX_DELAY_MS = 3000L
    /** 新批次迟到弹幕允许顺延到当前时间由右侧入场的最大宽限（ms），更陈旧的直接跳过。 */
    const val LATE_JOIN_WINDOW_MS = 1_500L
    /** 手表屏上同时条数硬顶。 */
    const val MAX_ON_SCREEN = 16

    fun itemStableKey(item: DanmakuItem): String =
        item.id.ifBlank { "${item.timeMs}:${item.text}" }

    private data class Prepared(val item: DanmakuItem, val text: String, val at: Long, var count: Int = 1)

    /** 同轨相邻两条取较大的净空时间，兼顾后一条更长、移动更快的情况。 */
    internal fun clearanceMs(travelMs: Long, widthPx: Float, viewportPx: Int, gapPx: Int): Long =
        ceil(travelMs * (widthPx.toDouble() + gapPx) / (viewportPx + widthPx))
            .toLong().coerceAtLeast(MIN_GAP_MS)

    fun assign(
        items: List<DanmakuItem>,
        lanes: Int,
        travelMs: Int,
        viewportWidthPx: Int,
        gapPx: Int,
        merge: Boolean = true,
        allowOverlap: Boolean = false,
        maxDelayMs: Long = MAX_DELAY_MS,
        measureText: (String) -> Float,
    ): List<ScheduledDanmaku> = assignInternal(
        existing = emptyList(),
        items = items,
        lanes = lanes,
        travelMs = travelMs,
        viewportWidthPx = viewportWidthPx,
        gapPx = gapPx,
        clampNowMs = null,
        lateJoinWindowMs = LATE_JOIN_WINDOW_MS,
        merge = merge,
        allowOverlap = allowOverlap,
        maxDelayMs = maxDelayMs,
        measureText = measureText,
    )

    /**
     * 增量排布（新时间窗到达时调用）：
     * - 已排好的 [existing] 条目完全保持原轨道、原文案与原起止时间，绝不中途消失或跳轨；
     * - 回拖补齐较早时间段时，优先使用未来排期之前的空位；
     * - 迟于 [nowMs] 到达的新条目：在 [lateJoinWindowMs] 内则从 [nowMs] 由右边缘平滑入场，
     *   更早的陈旧条目直接忽略，杜绝在屏幕中间凭空刷出。
     */
    fun assignIncremental(
        existing: List<ScheduledDanmaku>,
        incoming: List<DanmakuItem>,
        lanes: Int,
        travelMs: Int,
        viewportWidthPx: Int,
        gapPx: Int,
        nowMs: Long,
        lateJoinWindowMs: Long = LATE_JOIN_WINDOW_MS,
        merge: Boolean = true,
        allowOverlap: Boolean = false,
        maxDelayMs: Long = MAX_DELAY_MS,
        measureText: (String) -> Float,
    ): List<ScheduledDanmaku> = assignInternal(
        existing = existing,
        items = incoming,
        lanes = lanes,
        travelMs = travelMs,
        viewportWidthPx = viewportWidthPx,
        gapPx = gapPx,
        clampNowMs = nowMs.takeIf { it > 0L },
        lateJoinWindowMs = lateJoinWindowMs,
        merge = merge,
        allowOverlap = allowOverlap,
        maxDelayMs = maxDelayMs,
        measureText = measureText,
    )

    private fun assignInternal(
        existing: List<ScheduledDanmaku>,
        items: List<DanmakuItem>,
        lanes: Int,
        travelMs: Int,
        viewportWidthPx: Int,
        gapPx: Int,
        clampNowMs: Long?,
        lateJoinWindowMs: Long,
        merge: Boolean,
        allowOverlap: Boolean,
        maxDelayMs: Long,
        measureText: (String) -> Float,
    ): List<ScheduledDanmaku> {
        if (lanes <= 0 || travelMs <= 0 || viewportWidthPx <= 0) return emptyList()
        val keptExisting = existing.filter { it.lane in 0 until lanes }.sortedBy { it.startMs }
        if (items.isEmpty()) return keptExisting
        val unique = items.distinctBy(::itemStableKey)
            .sortedWith(compareBy<DanmakuItem> { it.timeMs }.thenBy { it.id })
        val prepared = mutableListOf<Prepared>()
        val latest = mutableMapOf<String, Prepared>()
        for (item in unique) {
            val text = item.text.trim()
            if (text.isEmpty()) continue
            val effectiveTime = if (clampNowMs != null) {
                if (item.timeMs < clampNowMs - lateJoinWindowMs) continue
                maxOf(item.timeMs, clampNowMs)
            } else {
                item.timeMs
            }
            val previous = if (merge) latest[text] else null
            if (previous != null && effectiveTime - previous.at <= 5000L) {
                previous.count++
            } else {
                val entry = Prepared(item, text, effectiveTime)
                if (merge) latest[text] = entry
                prepared += entry
            }
        }

        // Each lane is chronological. A preloaded later window must not block an earlier gap.
        val reservations = Array(lanes) { ArrayList<ScheduledDanmaku>() }
        for (item in keptExisting) {
            reservations[item.lane].add(item)
        }
        val output = ArrayList<ScheduledDanmaku>(keptExisting.size + prepared.size)
        output.addAll(keptExisting)
        for ((item, text, at, count) in prepared) {
            val display = if (count > 1) "$text ×$count" else text
            val widthPx = measureText(display)
            val clearance = clearanceMs(travelMs.toLong(), widthPx, viewportWidthPx, gapPx)
            var bestLane = 0
            var bestStart = Long.MAX_VALUE
            val latestStart = at + maxDelayMs.coerceAtLeast(0)
            for (lane in 0 until lanes) {
                val booked = reservations[lane]
                var earliest = at
                var index = (firstStartingAfter(booked, at) - 1).coerceAtLeast(0)
                while (index < booked.size) {
                    val other = booked[index++]
                    val duration = other.endMs - other.startMs
                    val space = clearanceMs(duration, other.widthPx, viewportWidthPx, gapPx)
                    if (earliest + clearance <= other.startMs &&
                        earliest + travelMs + space <= other.endMs
                    ) break
                    earliest = maxOf(earliest, other.startMs + space, other.endMs - travelMs + clearance)
                    if (earliest > latestStart) break
                }
                if (earliest < bestStart) {
                    bestStart = earliest
                    bestLane = lane
                    if (earliest == at) break
                }
            }
            if (bestStart > latestStart) {
                if (!allowOverlap) continue
                bestStart = latestStart
            }
            val scheduled = ScheduledDanmaku(
                text = display,
                startMs = bestStart,
                lane = bestLane,
                endMs = bestStart + travelMs,
                count = count,
                widthPx = widthPx,
                sourceKey = itemStableKey(item),
                // Network delay and draw delay share one budget. Deliberate lane spacing is separate.
                latestEntryMs = bestStart + lateJoinWindowMs - (at - item.timeMs),
            )
            val lane = reservations[bestLane]
            lane.add(firstStartingAfter(lane, bestStart), scheduled)
            output += scheduled
        }
        output.sortBy { it.startMs }
        return output
    }

    fun firstStartingAfter(items: List<ScheduledDanmaku>, timeMs: Long): Int {
        var low = 0
        var high = items.size
        while (low < high) {
            val mid = (low + high) ushr 1
            if (items[mid].startMs <= timeMs) low = mid + 1 else high = mid
        }
        return low
    }
}
