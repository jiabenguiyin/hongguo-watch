package com.hongguo.watch.ui

import kotlin.math.ceil
import kotlin.math.roundToInt
import kotlin.math.sqrt

internal object WatchDisplayGeometry {
    /** Android 11 的三键导航窗口有时在首帧丢失滑动唤出系统栏的设置。 */
    fun needsThreeButtonFallback(api: Int, stableNavBottom: Int, tappable: Int): Boolean =
        api == 30 && stableNavBottom > 0 && stableNavBottom == tappable

    data class PreferredInsets(val horizontal: Int, val vertical: Int, val topFactor: Float) {
        val top: Int get() = (vertical * topFactor).roundToInt()
    }

    fun isNearlySquare(widthPx: Int, heightPx: Int): Boolean =
        maxOf(widthPx, heightPx) <= minOf(widthPx, heightPx) * 1.25

    private fun hasWatchRatio(widthPx: Int, heightPx: Int): Boolean =
        minOf(widthPx, heightPx) > 0 &&
            maxOf(widthPx, heightPx) <= minOf(widthPx, heightPx) * 4 / 3

    /** 自动 DPI 和紧凑布局共用像素判定，低 DPI 长方表也要保留同样的边距。 */
    fun hasWatchDimensions(widthPx: Int, heightPx: Int): Boolean =
        minOf(widthPx, heightPx) <= 600 && hasWatchRatio(widthPx, heightPx)

    fun isRectangularWatch(widthPx: Int, heightPx: Int, compact: Boolean, round: Boolean): Boolean =
        compact && !round && hasWatchRatio(widthPx, heightPx)

    data class BarInsets(val vertical: Int, val side: Int)

    /** 给定一行的可见宽度，求圆盘上能放下这一行的最小上下距离。 */
    fun roundRowInset(diameter: Int, width: Int): Int {
        val radius = diameter.coerceAtLeast(0) / 2
        val half = (width.coerceIn(0, diameter.coerceAtLeast(0)) + 1) / 2
        return cornerSideInset(radius, radius - half)
    }

    /** 手动把页面边距调小时，仅约束底部胶囊两端的圆心。三项放不下时再略微上移。 */
    fun roundDock(diameter: Int, height: Int, bottom: Int, minWidth: Int, clearance: Int): BarInsets {
        val radius = (diameter / 2 - height / 2 - clearance).coerceAtLeast(0)
        val maxSide = (diameter - minWidth.coerceAtMost(diameter * 2 / 3)) / 2
        val vertical = maxOf(bottom, clearance + cornerSideInset(radius, maxSide - clearance))
        return BarInsets(vertical, clearance + cornerSideInset(radius, vertical - clearance))
    }

    fun rectangularRadius(shortEdge: Int, reportedRadius: Int): Int =
        if (reportedRadius > 0) minOf(reportedRadius, shortEdge / 2) else (shortEdge * 3 + 9) / 10

    /** 弹层圆角和屏幕圆角在 45° 相切时的等距边距。 */
    fun panelInset(screenRadius: Int, panelRadius: Int, clearance: Int): Int =
        ceil((screenRadius - panelRadius).coerceAtLeast(0) * (1.0 - 1.0 / sqrt(2.0))).toInt() + clearance

    /**
     * 方表未上报圆角时按短边的 30% 估算。正文仍使用用户设置的左右边距。
     * 底栏两端本身是半圆，计算外轮廓时可将屏幕圆角半径减去底栏半高。
     */
    fun rectangularBar(
        shortEdge: Int,
        reportedRadius: Int,
        clearance: Int,
        systemInset: Int,
        customInset: Int?,
        dockHeight: Int = 0,
    ): BarInsets {
        val radius = rectangularRadius(shortEdge, reportedRadius)
        val halfDock = (dockHeight / 2).coerceIn(0, shortEdge / 2)
        val corner = (radius - halfDock).coerceAtLeast(0)
        // 标题和底栏使用相同的上下留白，顶部可多内收一点，避免全页被圆角推向屏幕中间。
        val sideLimit = (shortEdge * when {
            customInset != null -> .22f
            halfDock > 0 -> .15f
            else -> .17f
        }).toInt()
        val required = cornerSideInset(corner, (sideLimit - clearance).coerceAtLeast(0))
        val gap = customInset ?: (shortEdge * .035f).roundToInt()
        val vertical = maxOf(systemInset, gap, required)
        val side = cornerSideInset(corner, vertical)
        return BarInsets(vertical, if (side > 0) side + clearance else 0)
    }

    /** A pill can sit inside a rounded display if the distance between its end centre
     * and the screen corner centre is less than the difference of their radii. */
    fun fixedActionInsets(
        shortEdge: Int, radius: Int, pillHeight: Int, clearance: Int, minimum: BarInsets,
    ): BarInsets {
        val arc = (radius - pillHeight / 2).coerceAtLeast(0)
        if (minimum.vertical >= arc + clearance) return minimum
        val maxSide = (shortEdge * 0.18f).roundToInt()
        val vertical = maxOf(minimum.vertical, clearance + cornerSideInset(arc, maxSide - clearance))
        val side = maxOf(minimum.side, clearance + cornerSideInset(arc, vertical - clearance))
        return BarInsets(vertical, side)
    }

    // Some compact watches expose square display bounds with no hardware corner data.
    fun fallbackCornerRadius(widthPx: Int, heightPx: Int, round: Boolean, compact: Boolean): Int {
        val shortEdge = minOf(widthPx, heightPx)
        if (round) return shortEdge / 2
        return if (compact && isNearlySquare(widthPx, heightPx)) (shortEdge * 0.45).roundToInt() else 0
    }

    fun barVerticalInset(current: Int, shortEdge: Int, radius: Int, automatic: Boolean): Int =
        if (automatic) maxOf(current, minOf(shortEdge * 0.13, radius * 0.30).roundToInt()) else current

    // The left/right edge of the bar must be inside the visible arc at its outermost row.
    fun cornerSideInset(radius: Int, verticalInset: Int): Int {
        if (radius <= 0 || verticalInset >= radius) return 0
        val distance = verticalInset.coerceAtLeast(0).toDouble()
        return ceil(radius - sqrt(distance * (2.0 * radius - distance))).toInt()
    }

    /**
     * 底栏「选集 / 倍速」左右内收：够清圆角即可。
     * 全量 [cornerSideInset] 在方屏大圆角上会留下巨大空沟（0.5.6）；横屏必须封顶。
     */
    fun bottomChromeSidePad(
        sidePad: Int,
        cornerSideInset: Int,
        landscape: Boolean,
        cornerSafe: Boolean,
        landscapeCapPx: Int,
        portraitCapPx: Int,
    ): Int {
        if (!landscape && !cornerSafe) return sidePad
        val cap = if (landscape) landscapeCapPx.coerceAtLeast(0) else portraitCapPx.coerceAtLeast(0)
        val cappedCorner = minOf(cornerSideInset.coerceAtLeast(0), cap)
        return maxOf(sidePad.coerceAtLeast(0), cappedCorner)
    }

    fun preferredInsets(
        widthPx: Int,
        heightPx: Int,
        platformDensity: Float,
        layoutDensity: Float,
        round: Boolean,
        compact: Boolean,
        horizontalPercent: Int,
        verticalPercent: Int,
    ): PreferredInsets {
        val edge = minOf(widthPx, heightPx).coerceAtLeast(0)
        val automatic = when {
            round -> automaticInset(edge, platformDensity, 0.14f, 20, 48)
            compact -> automaticInset(edge, platformDensity, 0.05f, 8, 18)
            else -> automaticInset(edge, platformDensity, 0.04f, 8, 18)
        }
        val topFactor = when {
            verticalPercent >= 0 || round -> 1f
            compact -> 0.95f
            else -> 0.5f
        }
        return PreferredInsets(
            horizontal = if (horizontalPercent < 0) automatic else
                manualInset(widthPx, horizontalPercent, (176 * layoutDensity).roundToInt()),
            vertical = if (verticalPercent < 0) automatic else
                manualInset(heightPx, verticalPercent, (120 * layoutDensity).roundToInt()),
            topFactor = topFactor,
        )
    }

    private fun automaticInset(edgePx: Int, density: Float, ratio: Float, minDp: Int, maxDp: Int): Int =
        (edgePx * ratio).roundToInt().coerceIn((minDp * density).roundToInt(), (maxDp * density).roundToInt())

    private fun manualInset(axisPx: Int, percent: Int, minContentPx: Int): Int {
        val limit = ((axisPx - minContentPx) / 2).coerceAtLeast(0)
        return (axisPx * (percent.coerceIn(0, 20) / 100f)).roundToInt().coerceIn(0, limit)
    }
}
