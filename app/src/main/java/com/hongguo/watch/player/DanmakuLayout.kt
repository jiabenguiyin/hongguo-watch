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
    /** 手表屏上同时条数硬顶。 */
    const val MAX_ON_SCREEN = 16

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
    ): List<ScheduledDanmaku> {
        if (items.isEmpty() || lanes <= 0 || travelMs <= 0 || viewportWidthPx <= 0) return emptyList()
        val unique = items.distinctBy { it.id.ifBlank { "${it.timeMs}:${it.text}" } }
            .sortedWith(compareBy<DanmakuItem> { it.timeMs }.thenBy { it.id })
        val prepared = mutableListOf<Triple<String, Long, Int>>()
        val latest = mutableMapOf<String, Int>()
        for (item in unique) {
            val text = item.text.trim()
            if (text.isEmpty()) continue
            val index = if (merge) latest[text] else null
            val previous = index?.let { prepared.getOrNull(it) }
            if (index != null && previous != null && item.timeMs - previous.second <= 5000L) {
                prepared[index] = previous.copy(third = previous.third + 1)
            } else {
                latest[text] = prepared.size
                prepared += Triple(text, item.timeMs, 1)
            }
        }

        val lastOnLane = arrayOfNulls<ScheduledDanmaku>(lanes)
        val clearanceMs = LongArray(lanes)
        val output = ArrayList<ScheduledDanmaku>(prepared.size)
        for ((text, at, count) in prepared) {
            val display = if (count > 1) "$text ×$count" else text
            val widthPx = measureText(display)
            val clearance = ceil(travelMs * (widthPx.toDouble() + gapPx) / (viewportWidthPx + widthPx))
                .toLong().coerceAtLeast(MIN_GAP_MS)
            var bestLane = 0
            var bestStart = Long.MAX_VALUE
            for (lane in 0 until lanes) {
                val previous = lastOnLane[lane]
                val earliest = if (previous == null) {
                    at
                } else {
                    maxOf(at, previous.startMs + maxOf(clearanceMs[lane], clearance))
                }
                if (earliest < bestStart) {
                    bestStart = earliest
                    bestLane = lane
                }
            }
            val latestStart = at + maxDelayMs.coerceAtLeast(0)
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
            )
            lastOnLane[bestLane] = scheduled
            clearanceMs[bestLane] = clearance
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
