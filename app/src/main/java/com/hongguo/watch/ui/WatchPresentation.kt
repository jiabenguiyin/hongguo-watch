package com.hongguo.watch.ui

import java.util.Locale
import kotlin.math.roundToInt

/** 续播卡展示本集时间；库里海报仍使用整剧进度。 */
internal object WatchPresentation {
    fun shortViewport(heightDp: Int, availableWidthDp: Int): Boolean =
        heightDp < 330 || availableWidthDp < 230

    fun navigationHeightDp(round: Boolean, short: Boolean): Int = when {
        round -> 33
        short -> 36
        else -> 44
    }

    fun episodeTime(positionMs: Long): String {
        val seconds = positionMs.coerceAtLeast(0) / 1_000L
        return String.format(Locale.ROOT, "%02d:%02d", seconds / 60, seconds % 60)
    }

    fun episodeProgress(positionMs: Long, durationMs: Long): Int? {
        if (durationMs <= 0) return null
        return (positionMs.coerceIn(0L, durationMs).toDouble() * 100 / durationMs).toInt()
    }

    fun showDockIcons(round: Boolean, tabWidth: Int, labelWidth: Float, requiredSpace: Int): Boolean =
        !round && tabWidth >= labelWidth + requiredSpace

    fun bannerHeight(viewport: Int, minimum: Int, normal: Int): Int =
        if (viewport <= 0) normal else (viewport * 3 / 4).coerceIn(minimum, normal)

    fun posterColumns(round: Boolean, widthDp: Int): Int =
        if (round || widthDp < 190) 2 else 3

    /** 小说相关推荐页：列表模式=行；海报模式沿用圆屏/窄屏 2 列、矩形屏 3 列。 */
    fun novelColumns(listMode: Boolean, round: Boolean, widthDp: Int): Int =
        if (listMode) 1 else posterColumns(round, widthDp)

    /** 小方屏网格优先给两行片名和集数留位置，封面使用原有 centerCrop，不拉伸。 */
    fun posterHeight(width: Int, viewport: Int, caption: Int): Int =
        (viewport - caption).coerceIn(width, (width * 4f / 3f).roundToInt())

    /** 对齐 EpisodeAdapter 的 40dp 单元和 6dp 行距，只展示完整行。剩余分集上下滑动。 */
    fun pickerHeight(count: Int, columns: Int, available: Int, density: Float): Int {
        val line = ((40f * density).toInt() + (6f * density).toInt()).coerceAtLeast(1)
        val width = columns.coerceAtLeast(1)
        val rows = ((count + width - 1) / width).coerceIn(1, 4)
        val room = available.coerceAtLeast(1)
        return minOf(room, minOf(rows, (room / line).coerceAtLeast(1)) * line)
    }

    data class MenuRow(val height: Int, val gap: Int, val icon: Int)

    /** 已扣除表圈和标题的可用高度。三行优先同屏，极小窗口保留触控高度并允许滚动。 */
    fun roundMenuRow(viewportPx: Int, density: Float): MenuRow {
        fun dp(n: Int) = (n * density).roundToInt().coerceAtLeast(1)
        val lane = viewportPx / 3
        val gap = if (lane < dp(42)) dp(2) else dp(4)
        val height = (lane - gap).coerceIn(dp(30), dp(48))
        val icon = (height - dp(20)).coerceIn(dp(10), dp(16))
        return MenuRow(height, gap, icon)
    }

    /** 首页和二级页以相同的四字标题、左右按钮和两侧间隔计算圆盘可用弦长。 */
    fun roundPageInset(diameter: Int, density: Float, titlePx: Float, navWidth: Int): Int {
        val toolbar = (84f * density + 4 * titlePx).roundToInt()
        return roundNavInset(diameter, maxOf(toolbar, navWidth), (diameter * .14f).roundToInt())
    }

    /** 圆盘首尾的短导航条可更靠外，但必须给四个页签留足可见弦长。 */
    fun roundNavInset(diameter: Int, minWidth: Int, defaultInset: Int): Int {
        val required = WatchDisplayGeometry.roundRowInset(diameter, minWidth)
        return maxOf(required, diameter * 9 / 100).coerceAtMost(defaultInset)
    }

    data class RoundClock(val textPx: Float, val top: Int, val gap: Int)

    /** 让时钟位于表盘上弧中央。跟随文字缩放，但在极端 DPI 下仍要留出完整的 HH:mm。 */
    fun roundClock(diameter: Int, preferredTextPx: Float, cutoutTop: Int): RoundClock {
        val edge = diameter.coerceAtLeast(1)
        return RoundClock(
            textPx = preferredTextPx.coerceIn(edge * .039f, edge * .05f),
            top = maxOf(cutoutTop, (edge * .025f).roundToInt()),
            gap = (edge * .01f).roundToInt(),
        )
    }

    /** 圆盘上下保留安全边距，夹在导航栏之间的列表可用更宽的弦长。 */
    fun middleExpansion(radius: Int, edgeDistance: Int, sideInset: Int, clearance: Int): Int {
        val needed = WatchDisplayGeometry.cornerSideInset(radius, edgeDistance) + clearance
        return (sideInset - needed).coerceIn(0, sideInset.coerceAtLeast(0) / 2)
    }
}
