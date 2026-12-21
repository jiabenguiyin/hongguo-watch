package com.hongguo.watch.ui

import kotlin.math.PI
import kotlin.math.asin
import kotlin.math.floor

/**
 * Wear OS Material 3 (1.7.1) 原生弧形滚动条几何与三段渲染计算。
 *
 * 参数对齐 Wear Compose Material 3 ScrollIndicatorDefaults / ScrollIndicator：
 * - 固定 50dp 弦高自适应总弧角，不写死固定角度
 * - 距表盘外缘固定 2dp，线宽在 >=225dp 大表为 6dp、其余 5dp，段间视觉间隔 3dp
 * - 滑块占比稳定限定在 [0.30, 0.70]，支持像素对齐防抖与过滑压缩
 * - 当上/下轨道弧长 <= gapSweep 时平滑收缩为圆点并同步淡出，到顶/到底完全消失
 */
internal object WearScrollIndicatorMath {
    const val INDICATOR_HEIGHT_DP = 50f
    const val EDGE_PADDING_DP = 2f
    const val GAP_DP = 3f
    const val LARGE_SCREEN_THRESHOLD_DP = 225f
    const val STROKE_WIDTH_SMALL_DP = 5f
    const val STROKE_WIDTH_LARGE_DP = 6f
    const val LINEAR_STROKE_WIDTH_SMALL_DP = 4.5f
    const val LINEAR_STROKE_WIDTH_LARGE_DP = 5f

    const val MIN_SIZE_FRACTION = 0.30f
    const val MAX_SIZE_FRACTION = 0.70f
    const val MAX_OVERSCROLL_COMPRESSION = 0.10f

    const val VALUE_ANIM_DURATION_MS = 500L
    const val POSITION_SNAP_ANIM_DURATION_MS = 240L
    const val IDLE_HIDE_DELAY_MS = 2500L
    const val FADE_IN_DURATION_MS = 150L
    const val FADE_OUT_DURATION_MS = 500L

    /** Material 3 深色表盘 onBackground Tone 80 / Tone 20。 */
    const val COLOR_INDICATOR = 0xFFE2E3EC.toInt()
    const val COLOR_TRACK = 0xFF34353D.toInt()

    private const val EPSILON_DEG = 0.0001f

    data class Geometry(
        val centerX: Float,
        val centerY: Float,
        val strokeWidthPx: Float,
        val outerRadiusPx: Float,
        val drawRadiusPx: Float,
        val gapSweepDeg: Float,
        val totalSweepDeg: Float,
        val arcLengthPx: Float,
    )

    sealed class Segment {
        data object None : Segment()

        data class Arc(
            val startAngleDeg: Float,
            val sweepAngleDeg: Float,
        ) : Segment()

        data class Dot(
            val midAngleDeg: Float,
            val radiusFactor: Float,
            val alphaFactor: Float,
        ) : Segment()
    }

    data class Layout(
        val topTrack: Segment,
        val thumb: Segment,
        val bottomTrack: Segment,
    )

    data class LinearGeometry(
        val centerX: Float,
        val topY: Float,
        val strokeWidthPx: Float,
        val gapSpanPx: Float,
        val trackHeightPx: Float,
    )

    sealed class LinearSegment {
        data object None : LinearSegment()

        data class Line(
            val startY: Float,
            val endY: Float,
        ) : LinearSegment()

        data class Dot(
            val centerY: Float,
            val radiusFactor: Float,
            val alphaFactor: Float,
        ) : LinearSegment()
    }

    data class LinearLayout(
        val topTrack: LinearSegment,
        val thumb: LinearSegment,
        val bottomTrack: LinearSegment,
    )

    fun computeLinearGeometry(
        widthPx: Int,
        heightPx: Int,
        density: Float,
        isRtl: Boolean = false,
    ): LinearGeometry? {
        val shortPx = minOf(widthPx, heightPx).toFloat()
        if (shortPx <= 0f || !density.isFinite() || density <= 0f) return null
        val shortDp = shortPx / density
        val strokeWidthDp = if (shortDp >= LARGE_SCREEN_THRESHOLD_DP) {
            LINEAR_STROKE_WIDTH_LARGE_DP
        } else {
            LINEAR_STROKE_WIDTH_SMALL_DP
        }
        val strokeWidthPx = strokeWidthDp * density
        val paddingPx = EDGE_PADDING_DP * density
        val gapPx = GAP_DP * density
        val gapSpanPx = strokeWidthPx + gapPx
        val desiredHeightPx = INDICATOR_HEIGHT_DP * density + gapSpanPx
        val trackHeightPx = minOf(desiredHeightPx, heightPx * 0.48f).coerceAtLeast(gapSpanPx + 1f)
        val centerX = if (isRtl) {
            paddingPx + strokeWidthPx / 2f
        } else {
            widthPx - paddingPx - strokeWidthPx / 2f
        }
        val topY = (heightPx - trackHeightPx) / 2f
        return LinearGeometry(
            centerX = centerX,
            topY = topY,
            strokeWidthPx = strokeWidthPx,
            gapSpanPx = gapSpanPx,
            trackHeightPx = trackHeightPx,
        )
    }

    fun computeLinearLayout(
        geometry: LinearGeometry,
        position: Float,
        sizeFraction: Float,
    ): LinearLayout {
        val pos = if (position.isFinite()) position.coerceIn(0f, 1f) else 0f
        val size = if (sizeFraction.isFinite()) sizeFraction.coerceIn(0f, 1f) else 0f

        val topSpan = (geometry.trackHeightPx * (1f - size) * pos).coerceAtLeast(0f)
        val thumbSpan = (geometry.trackHeightPx * size).coerceAtLeast(0f)
        val bottomSpan = (geometry.trackHeightPx * (1f - size) * (1f - pos)).coerceAtLeast(0f)

        val thumbStart = geometry.topY + topSpan
        val bottomStart = thumbStart + thumbSpan
        return LinearLayout(
            topTrack = resolveLinearSegment(geometry.topY, topSpan, geometry.gapSpanPx),
            thumb = resolveLinearSegment(thumbStart, thumbSpan, geometry.gapSpanPx),
            bottomTrack = resolveLinearSegment(bottomStart, bottomSpan, geometry.gapSpanPx),
        )
    }

    internal fun resolveLinearSegment(startY: Float, spanPx: Float, gapSpanPx: Float): LinearSegment {
        if (spanPx <= 0.001f) return LinearSegment.None
        if (spanPx > gapSpanPx) {
            val inset = gapSpanPx / 2f
            val s = startY + inset
            val e = (startY + spanPx - inset).coerceAtLeast(s)
            return LinearSegment.Line(startY = s, endY = e)
        }
        val t = if (gapSpanPx > 0.001f) (spanPx / gapSpanPx).coerceIn(0f, 1f) else 0f
        if (t <= 0.001f) return LinearSegment.None
        return LinearSegment.Dot(
            centerY = startY + spanPx / 2f,
            radiusFactor = t,
            alphaFactor = t,
        )
    }

    fun computeGeometry(widthPx: Int, heightPx: Int, density: Float): Geometry? {
        val diameterPx = minOf(widthPx, heightPx).toFloat()
        if (diameterPx <= 0f || !density.isFinite() || density <= 0f) return null
        val diameterDp = diameterPx / density
        val strokeWidthDp = if (diameterDp >= LARGE_SCREEN_THRESHOLD_DP) {
            STROKE_WIDTH_LARGE_DP
        } else {
            STROKE_WIDTH_SMALL_DP
        }
        val strokeWidthPx = strokeWidthDp * density
        val paddingPx = EDGE_PADDING_DP * density
        val gapPx = GAP_DP * density
        val indicatorHeightPx = INDICATOR_HEIGHT_DP * density

        val outerRadiusPx = (diameterPx / 2f - paddingPx).coerceAtLeast(strokeWidthPx)
        val drawRadiusPx = (outerRadiusPx - strokeWidthPx / 2f).coerceAtLeast(1f)

        val gapSinArg = (((strokeWidthPx + gapPx) / 2f) / outerRadiusPx).coerceIn(0f, 0.99f)
        val gapSweepDeg = (2.0 * Math.toDegrees(asin(gapSinArg.toDouble()))).toFloat()

        val heightSinArg = ((indicatorHeightPx / 2f) / outerRadiusPx).coerceIn(0f, 0.99f)
        val totalSweepDeg = ((2.0 * Math.toDegrees(asin(heightSinArg.toDouble()))).toFloat() + gapSweepDeg)
            .coerceAtMost(120f)

        val arcLengthPx = (2.0 * PI * outerRadiusPx * totalSweepDeg / 360.0)
            .toFloat()
            .coerceAtLeast(1f)

        return Geometry(
            centerX = widthPx / 2f,
            centerY = heightPx / 2f,
            strokeWidthPx = strokeWidthPx,
            outerRadiusPx = outerRadiusPx,
            drawRadiusPx = drawRadiusPx,
            gapSweepDeg = gapSweepDeg,
            totalSweepDeg = totalSweepDeg,
            arcLengthPx = arcLengthPx,
        )
    }

    fun clampSizeFraction(rawFraction: Float): Float {
        if (!rawFraction.isFinite()) return MIN_SIZE_FRACTION
        return rawFraction.coerceIn(MIN_SIZE_FRACTION, MAX_SIZE_FRACTION)
    }

    /** 对应 Wear M3 ScrollIndicator 过滑压缩曲线（CubicBezier(0, 0, 0.3, 1)，最多压缩 10%）。 */
    fun compressForOverscroll(baseSizeFraction: Float, overscrollFraction: Float): Float {
        val clampedBase = clampSizeFraction(baseSizeFraction)
        val progress = kotlin.math.abs(overscrollFraction).coerceIn(0f, 1f)
        if (progress <= 0f) return clampedBase
        // 快速衰减缓出近似 CubicBezier(0, 0, 0.3, 1)
        val inv = 1f - progress
        val eased = 1f - inv * inv * inv
        return (clampedBase - eased * MAX_OVERSCROLL_COMPRESSION).coerceIn(0f, 1f)
    }

    /** 沿弧长像素量化，避免低 PPI 表盘子像素闪烁；首尾端点 0 / 1 精确保留。 */
    fun quantizePosition(position: Float, arcLengthPx: Float): Float {
        if (!position.isFinite()) return 0f
        val clamped = position.coerceIn(0f, 1f)
        if (clamped <= 0f) return 0f
        if (clamped >= 1f) return 1f
        if (!arcLengthPx.isFinite() || arcLengthPx <= 1f) return clamped
        return (floor((clamped * arcLengthPx).toDouble()).toFloat() / arcLengthPx).coerceIn(0f, 1f)
    }

    fun computeLayout(
        geometry: Geometry,
        position: Float,
        sizeFraction: Float,
        isRtl: Boolean = false,
    ): Layout {
        val pos = if (position.isFinite()) position.coerceIn(0f, 1f) else 0f
        val size = if (sizeFraction.isFinite()) sizeFraction.coerceIn(0f, 1f) else 0f
        val effectivePos = if (isRtl) 1f - pos else pos
        val centerAngle = if (isRtl) 180f else 0f
        val startAngle = centerAngle - geometry.totalSweepDeg / 2f

        val topSweep = (geometry.totalSweepDeg * (1f - size) * effectivePos).coerceAtLeast(0f)
        val thumbSweep = (geometry.totalSweepDeg * size).coerceAtLeast(0f)
        val bottomSweep = (geometry.totalSweepDeg * (1f - size) * (1f - effectivePos)).coerceAtLeast(0f)

        val thumbStart = startAngle + topSweep
        val bottomStart = thumbStart + thumbSweep
        return Layout(
            topTrack = resolveSegment(startAngle, topSweep, geometry.gapSweepDeg),
            thumb = resolveSegment(thumbStart, thumbSweep, geometry.gapSweepDeg),
            bottomTrack = resolveSegment(bottomStart, bottomSweep, geometry.gapSweepDeg),
        )
    }

    internal fun resolveSegment(startAngleDeg: Float, sweepAngleDeg: Float, gapSweepDeg: Float): Segment {
        if (sweepAngleDeg <= EPSILON_DEG) return Segment.None
        if (sweepAngleDeg > gapSweepDeg) {
            return Segment.Arc(
                startAngleDeg = startAngleDeg + gapSweepDeg / 2f,
                sweepAngleDeg = (sweepAngleDeg - gapSweepDeg).coerceAtLeast(0f),
            )
        }
        val t = if (gapSweepDeg > EPSILON_DEG) (sweepAngleDeg / gapSweepDeg).coerceIn(0f, 1f) else 0f
        if (t <= EPSILON_DEG) return Segment.None
        return Segment.Dot(
            midAngleDeg = startAngleDeg + sweepAngleDeg / 2f,
            radiusFactor = t,
            alphaFactor = t,
        )
    }
}
