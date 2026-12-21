package com.hongguo.watch.ui

/**
 * Wear OS Material 3 (1.7.1) SwipeToReveal 交互参数与状态结算。
 *
 * 对齐 Wear Compose Material 3 SwipeToReveal：
 * - 左侧 15% 边缘保护：避免吞掉手表系统侧滑返回手势
 * - 6%–12% 宽度区间内渐显删除胶囊按钮
 * - 半滑松手停驻在 Revealing 态（点击胶囊触发删除）；快速左甩直接停驻、右甩收回
 * - 继续左滑越过 56% 宽度进入 Full-Swipe Delete 触发区（带 4% 回滞防抖），松手直接触发删除
 */
internal object SwipeRevealMath {
    const val EDGE_SWIPE_GUARD_RATIO = 0.15f
    const val REVEAL_THRESHOLD_RATIO = 0.50f
    const val FULL_SWIPE_ENTER_RATIO = 0.56f
    const val FULL_SWIPE_EXIT_RATIO = 0.52f
    const val FADE_START_RATIO = 0.06f
    const val FADE_END_RATIO = 0.12f
    const val FLING_VELOCITY_DP_PER_SEC = 280f

    const val SETTLE_DURATION_MS = 220L
    const val FULL_SWIPE_COMMIT_DURATION_MS = 140L

    enum class SettleTarget {
        COVERED,
        REVEALED,
        FULL_SWIPE_DELETE,
    }

    fun isInLeftEdgeGuard(downX: Float, containerWidthPx: Int): Boolean {
        if (containerWidthPx <= 0 || !downX.isFinite()) return false
        return downX <= containerWidthPx * EDGE_SWIPE_GUARD_RATIO
    }

    fun maxDragOffsetPx(rowWidthPx: Int, revealDistancePx: Float, fullSwipeEnabled: Boolean): Float {
        if (rowWidthPx <= 0) return revealDistancePx.coerceAtLeast(0f)
        return if (fullSwipeEnabled) {
            maxOf(revealDistancePx, rowWidthPx * 0.88f)
        } else {
            minOf(rowWidthPx.toFloat(), revealDistancePx * 1.15f)
        }
    }

    fun isFullSwipeArmed(
        offsetPx: Float,
        rowWidthPx: Int,
        currentlyArmed: Boolean,
        fullSwipeEnabled: Boolean,
    ): Boolean {
        if (!fullSwipeEnabled || rowWidthPx <= 0 || !offsetPx.isFinite()) return false
        val thresholdRatio = if (currentlyArmed) FULL_SWIPE_EXIT_RATIO else FULL_SWIPE_ENTER_RATIO
        return offsetPx >= rowWidthPx * thresholdRatio
    }

    /** 对应 Wear M3 SwipeToReveal：在 6%..12% 行宽区间内将删除按钮从透明渐显至不透明。 */
    fun actionAlpha(offsetPx: Float, rowWidthPx: Int): Float {
        if (rowWidthPx <= 0 || !offsetPx.isFinite() || offsetPx <= 0f) return 0f
        val start = rowWidthPx * FADE_START_RATIO
        val end = rowWidthPx * FADE_END_RATIO
        if (offsetPx <= start) return 0f
        if (end <= start) return 1f
        return ((offsetPx - start) / (end - start)).coerceIn(0f, 1f)
    }

    /** 滑出超过基础宽度后，胶囊按钮动态拉宽填满卡片后方区域（保留 4dp 间距）。 */
    fun actionPillWidthPx(offsetPx: Float, baseActionWidthPx: Float, gapPx: Float, maxWidthPx: Int): Int {
        val base = baseActionWidthPx.coerceAtLeast(1f)
        val expanded = (offsetPx - gapPx).coerceAtLeast(base)
        val cap = maxWidthPx.coerceAtLeast(base.toInt())
        return expanded.toInt().coerceIn(base.toInt(), cap)
    }

    fun settleTarget(
        offsetPx: Float,
        rowWidthPx: Int,
        revealDistancePx: Float,
        velocityXPxPerSec: Float,
        flingThresholdPx: Float,
        fullSwipeEnabled: Boolean,
    ): SettleTarget {
        if (rowWidthPx <= 0 || revealDistancePx <= 0f || !offsetPx.isFinite()) {
            return SettleTarget.COVERED
        }
        val safeVel = if (velocityXPxPerSec.isFinite()) velocityXPxPerSec else 0f
        val safeFling = flingThresholdPx.coerceAtLeast(1f)
        if (fullSwipeEnabled &&
            offsetPx >= rowWidthPx * FULL_SWIPE_ENTER_RATIO &&
            safeVel <= safeFling
        ) {
            return SettleTarget.FULL_SWIPE_DELETE
        }
        if (safeVel <= -safeFling) {
            return SettleTarget.REVEALED
        }
        if (safeVel >= safeFling) {
            return SettleTarget.COVERED
        }
        return if (offsetPx >= revealDistancePx * REVEAL_THRESHOLD_RATIO) {
            SettleTarget.REVEALED
        } else {
            SettleTarget.COVERED
        }
    }
}
