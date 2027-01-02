package com.hongguo.watch.ui

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.roundToInt
import kotlin.math.sqrt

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

    fun smooth(fraction: Float): Float {
        val x = fraction.coerceIn(0f, 1f)
        return x * x * (3f - 2f * x)
    }

    /** 给表圈指示条和卡片之间留 2dp。滚动条隐去时保持同样的卡片宽度。 */
    fun dialInset(diameter: Int, density: Float): Int {
        val inset = WearScrollIndicatorMath.EDGE_PADDING_DP + WearScrollIndicatorMath.STROKE_WIDTH_LARGE_DP + 2f
        return ceil(inset * density).toInt().coerceIn(0, diameter.coerceAtLeast(0) / 8)
    }

    /** 只借用自动安全边距内的空间。保留显示缺口、手调边距及表圈滚动条。 */
    fun cardExpansion(diameter: Int, density: Float, side: Int, cutout: Int, automatic: Boolean): Int {
        if (!automatic || diameter <= 0) return 0
        return (side - maxOf(dialInset(diameter, density), cutout)).coerceAtLeast(0)
    }

    fun readingInset(window: Int, width: Int, side: Int, height: Int, viewport: Int): Int =
        if (viewport > 0 && height >= viewport) (side - (window - width) / 2).coerceAtLeast(0) else 0

    /** 对话共用一列。只看标题和输入栏之间的可见弦长，不随单条回复的行数变宽或变窄。 */
    fun conversationSide(diameter: Int, top: Int, bottom: Int, density: Float): Int {
        if (diameter <= 0) return 0
        val radius = diameter / 2
        val edge = minOf(top, bottom).coerceIn(0, radius)
        fun dp(value: Int) = (value * density).roundToInt()
        // 消息气泡至少有 14dp 圆角。滚动经过栏边时，保证最靠外的剧卡封面（8dp 内边距）也在圆内。
        val bubble = WatchDisplayGeometry.cornerSideInset(radius - dp(14), edge) + dp(1)
        val content = WatchDisplayGeometry.cornerSideInset(radius, edge) - dp(8) + dp(2)
        return maxOf(bubble, content, dialInset(diameter, density))
    }

    /** 跨过圆心的高卡片可能只有一端被固定栏挡住，取两端各自允许的宽度，避免越过中线时跳变。 */
    fun rowScale(
        radius: Float, width: Int, height: Int, corner: Float, offset: Float,
        upperClip: Float, lowerClip: Float, strength: Float,
    ): Float {
        if (radius <= 0f || width <= 0 || height <= 0) return 1f
        val clip = if (offset < 0f) upperClip else lowerClip
        val s = arcScale(radius, width, height, corner, offset, clip, strength)
        val half = height * .5f
        if (abs(offset) >= half || clip >= abs(offset) + half || upperClip == lowerClip) return s
        val otherClip = if (offset < 0f) lowerClip else upperClip
        val other = (half - abs(offset)).coerceAtLeast(0f)
        return minOf(s, fitArc(radius, width * .5f, 0f, other, corner.coerceIn(0f, minOf(width * .5f, half)), otherClip))
    }

    /**
     * 圆心处的点固定，两侧的卡片固定朝向圆心的那条边。远端圆角的圆心到表心的
     * 距离，加上缩放后的圆角半径，不能大于可用半径。直接解二次式，滚动时不重排。
     * 若卡片被固定栏截断，只需保证可见部分落在圆内，避免一进视口就缩成小点。
     */
    fun arcScale(
        radius: Float, width: Int, height: Int, corner: Float, centerOffset: Float,
        clipDistance: Float, strength: Float,
    ): Float {
        if (radius <= 0f || width <= 0 || height <= 0) return 1f
        val half = width / 2f
        val distance = abs(centerOffset)
        val near = (distance - height / 2f).coerceAtLeast(0f)
        val depth = minOf(height.toFloat(), distance + height / 2f)
        val r = corner.coerceIn(0f, minOf(half, height / 2f))
        val fit = fitArc(radius, half, near, depth, r, clipDistance)
        // 较窄的列表也保留轻微收边。首尾静止时仅做必要的避让。
        val relative = minOf(near, clipDistance.coerceIn(0f, radius)) / radius
        val curve = 1f - strength * (1f - sqrt(1f - relative * relative))
        return minOf(curve, fit).coerceIn(.05f, 1f)
    }

    private fun fitArc(radius: Float, half: Float, near: Float, depth: Float, r: Float, clipDistance: Float): Float {
        val x = half - r
        val y = (depth - r).coerceAtLeast(0f)
        val a = x * x + y * y - r * r
        val b = near * y + radius * r
        val c = (radius * radius - near * near).coerceAtLeast(0f)
        val fit = c / (b + sqrt((b * b + a * c).coerceAtLeast(0f))).coerceAtLeast(1f)
        val clip = clipDistance.coerceIn(0f, radius)
        val visibleFit = sqrt(radius * radius - clip * clip) / half
        // 没有固定底栏的页面会一直滚到表盘底端，不能沿用首页 60% 的宽度下限。
        return maxOf(fit, visibleFit).coerceIn(.05f, 1f)
    }

    fun cardAlpha(scale: Float): Float = (.5f + scale * .5f) * smooth((scale - .22f) / .32f)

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
