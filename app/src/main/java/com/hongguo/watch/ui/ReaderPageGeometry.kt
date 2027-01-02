// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.ui

import kotlin.math.ceil

/** 本地书没有滚动视图，不能沿用上一本在线小说的滚动偏好。 */
internal enum class ReaderLayoutMode(val scrolling: Boolean) {
    PAGE(false), WATCH_PAGE(false), SCROLL(true), FULL_SCREEN_SCROLL(true);

    companion object {
        fun resolve(
            round: Boolean,
            rectangularWatch: Boolean,
            simple: Boolean,
            scrollRequested: Boolean,
            hasNovelChapter: Boolean,
        ): ReaderLayoutMode {
            if (!scrollRequested || !hasNovelChapter) return if (round || rectangularWatch) WATCH_PAGE else PAGE
            return if (rectangularWatch && !round && simple) FULL_SCREEN_SCROLL else SCROLL
        }
    }
}

internal data class ReaderCorners(val topLeft: Int, val topRight: Int, val bottomLeft: Int, val bottomRight: Int) {
    constructor(radius: Int) : this(radius, radius, radius, radius)

    val largest: Int get() = maxOf(topLeft, topRight, bottomLeft, bottomRight)
}

/** 翻页时只按字行实际占用的高度计算圆弧，不把行距和段首缩进算成屏幕边距。 */
internal class ReaderPageGeometry(spec: PageSpec, val fontHeight: Int) {
    private val corners = spec.corners ?: ReaderCorners(spec.radius)
    private val width = spec.width
    private val minSide = spec.minSide
    // 圆盘顶点的弦宽为零。首末行至少容纳两字缩进和两个正文汉字。
    private val minWidth = maxOf(width / 3, ceil(spec.textSize * 4).toInt()).coerceAtMost(width - 2 * minSide)
    val top = maxOf(spec.top, edgeForWidth(corners.topLeft, corners.topRight))
    val bottom = maxOf(spec.bottom, edgeForWidth(corners.bottomLeft, corners.bottomRight))
    private val span = (spec.height - top - bottom - fontHeight).coerceAtLeast(0)
    private val step = fontHeight + spec.gap
    private val intervals = ((span + step / 2) / step).coerceAtMost(span / fontHeight)
    val lines = intervals + 1
    val left = IntArray(lines)
    val right = IntArray(lines)

    init {
        for (i in 0 until lines) {
            val y = top + offset(i)
            val remaining = spec.height - y - fontHeight
            left[i] = maxOf(side(corners.topLeft, y), side(corners.bottomLeft, remaining))
            right[i] = maxOf(side(corners.topRight, y), side(corners.bottomRight, remaining))
        }
    }

    /** 每行从同一原点取整，避免逐行舍入后末行偏离下边缘。 */
    fun offset(line: Int): Int = if (intervals == 0) 0 else (span * line + intervals / 2) / intervals

    fun spacingAfter(y: Int): Int {
        if (intervals == 0 || y >= span) return 0
        val index = (y * intervals + span / 2) / span
        if (index >= intervals) return 0
        return (offset(index + 1) - y - fontHeight).coerceAtLeast(0)
    }

    private fun side(radius: Int, distance: Int): Int =
        maxOf(minSide, WatchDisplayGeometry.cornerSideInset(radius, distance))

    private fun edgeForWidth(left: Int, right: Int): Int {
        var lo = 0
        var hi = maxOf(left, right)
        while (lo < hi) {
            val mid = (lo + hi) / 2
            if (width - side(left, mid) - side(right, mid) >= minWidth) hi = mid else lo = mid + 1
        }
        return lo
    }
}
