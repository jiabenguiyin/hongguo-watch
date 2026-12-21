package com.hongguo.watch.ui

import kotlin.math.roundToInt

/** 列表使用自己的可见高度，表圈指示条使用整块表盘的直径。所有距离均为像素。 */
internal object RoundListMotion {
    data class DiscussionInsets(val top: Int, val heading: Int, val card: Int, val end: Int)

    fun discussionInsets(
        diameter: Int,
        desired: WatchDisplayGeometry.PreferredInsets,
        density: Float,
        automaticSides: Boolean,
        automaticEnds: Boolean,
    ): DiscussionInsets {
        fun dp(n: Int) = (n * density).roundToInt()
        val radius = diameter / 2
        val top = if (automaticEnds) {
            WatchPresentation.roundNavInset(diameter, dp(140), desired.top)
        } else maxOf(dp(8), desired.top)
        val side = maxOf(dp(8), desired.horizontal)
        val heading = if (automaticSides) {
            maxOf(side, WatchDisplayGeometry.cornerSideInset(radius, top + dp(5)))
        } else side
        val card = if (automaticSides) {
            val expanded = side - WatchPresentation.middleExpansion(radius, top + dp(36), side, dp(4))
            maxOf(expanded, (diameter * 0.095f).roundToInt())
        } else side
        // 底部安全距离仅用于列表末尾，滚动途中内容可以一直画到弧边。
        val end = if (automaticEnds) maxOf(dp(8), diameter * 8 / 100) else maxOf(dp(6), desired.vertical)
        return DiscussionInsets(top, heading, card, end)
    }

    const val READING_LINE = 0.30f

    fun smooth(fraction: Float): Float {
        val x = fraction.coerceIn(0f, 1f)
        return x * x * (3f - 2f * x)
    }

    /** 以靠近阅读区的一边为锚点。即使一条长剧评超过整屏，阅读正文时也不缩小。 */
    fun scale(distanceFromEdge: Float, viewport: Int, fromBottom: Boolean, strength: Float): Float {
        if (viewport <= 0 || strength <= 0f) return 1f
        val band = if (fromBottom) 1f - READING_LINE else READING_LINE
        val focus = smooth(distanceFromEdge / (viewport * band))
        val amount = if (fromBottom) 1f - focus * focus else 1f - focus
        val shrink = if (fromBottom) 0.45f else 0.32f
        return 1f - amount * shrink * strength
    }

    /** 到达首尾时，第一条和最后一条也能显示全尺寸。 */
    fun edgeStrength(remaining: Int, viewport: Int): Float =
        if (viewport <= 0) 0f else smooth(remaining / (viewport * 0.42f))

    /** 方表阅读区保持原大；进出上下边缘时平滑缩放并配合呼吸淡隐，长卡片不缩小。 */
    fun rectangularScale(top: Int, bottom: Int, height: Int, upper: Float, lower: Float): Float {
        if (height <= 0 || bottom <= top) return 1f
        val entering = 1f - smooth((height - top) / (height * 0.48f))
        val leaving = 1f - smooth(bottom / (height * 0.36f))
        return 1f - maxOf(entering * 0.24f * lower, leaving * 0.15f * upper)
    }

    /** 与 [rectangularScale] 联动的边缘呼吸淡隐：阅读区 1.0 全亮，底边最远柔和淡化至 ~0.56。 */
    fun rectangularAlpha(scale: Float): Float {
        if (scale >= 1f) return 1f
        val shrink = ((1f - scale) / 0.24f).coerceIn(0f, 1f)
        return (1f - shrink * 0.44f).coerceIn(0.54f, 1f)
    }

    /** 缩放时朝阅读区方向轻度收拢纵深；同排海报共享 top/bottom，整排齐整移动不重叠。 */
    fun rectangularTranslationY(top: Int, bottom: Int, height: Int, scale: Float): Float {
        if (height <= 0 || scale >= 1f || bottom <= top) return 0f
        val rowHeight = minOf(bottom - top, height / 4)
        val shift = (1f - scale) * rowHeight * 0.28f
        return if (top > height / 2) -shift else shift
    }

    /** 以完整行（含间隔）为单位，页尾加载、重试等辅助行不改变实际评论位置。 */
    fun rowAt(position: Int, y: Int, top: Int, bottom: Int, count: Int): Float {
        if (position < 0 || count <= 0) return 0f
        if (position >= count) return count.toFloat()
        return position + ((y - top).toFloat() / (bottom - top).coerceAtLeast(1)).coerceIn(0f, 1f)
    }

    // 分页时只预留下一页及触发加载的几行。新页接上时，当前阅读位置不会突然倒退。
    fun scrollFraction(start: Float, end: Float, count: Int, lookAhead: Int = 0): Float {
        val range = start + maxOf(count - end, lookAhead.toFloat())
        return if (range > 0f) (start / range).coerceIn(0f, 1f) else 0f
    }
}
