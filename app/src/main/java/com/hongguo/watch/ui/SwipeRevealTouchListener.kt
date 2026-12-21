package com.hongguo.watch.ui

import android.graphics.Rect
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.ViewConfiguration
import androidx.recyclerview.widget.RecyclerView
import kotlin.math.abs

/**
 * Wear OS Material 3 SwipeToReveal 触摸控制器：
 * - 保护左侧 15% 边缘区域与未展开时的右滑手势，不与手表系统侧滑返回冲突
 * - 兼容圆/方表缩放行坐标补偿
 * - 支持甩动速度停驻（Revealing）与持续左滑直接触发删除（Full-Swipe Delete）
 */
internal class SwipeRevealTouchListener(
    list: RecyclerView,
) : RecyclerView.SimpleOnItemTouchListener() {
    private val touchSlop = ViewConfiguration.get(list.context).scaledTouchSlop.toFloat()
    private val flingThresholdPx = SwipeRevealMath.FLING_VELOCITY_DP_PER_SEC * list.resources.displayMetrics.density
    private var openRow: SwipeRevealRow? = null
    private var touchedRow: SwipeRevealRow? = null
    private var velocityTracker: VelocityTracker? = null
    private var downX = 0f
    private var downY = 0f
    private var startOffsetPx = 0f
    private var startedInLeftEdgeGuard = false
    private val scaledRows = WatchUi.useRoundLayout(list.context) || WatchUi.isRectangularWatch(list.context)
    private val bounds = Rect()

    private fun touchedItem(list: RecyclerView, event: MotionEvent): SwipeRevealRow? {
        if (!scaledRows) return list.findChildViewUnder(event.x, event.y) as? SwipeRevealRow
        // RecyclerView.findChildViewUnder 只补偿位移，手表要按缩放后的实际触控矩形命中。
        for (i in list.childCount - 1 downTo 0) {
            val row = list.getChildAt(i)
            row.getHitRect(bounds)
            if (bounds.contains(event.x.toInt(), event.y.toInt())) return row as? SwipeRevealRow
        }
        return null
    }

    private fun resetVelocityTracker() {
        velocityTracker?.recycle()
        velocityTracker = null
    }

    private fun addVelocityMovement(event: MotionEvent) {
        val tracker = velocityTracker ?: VelocityTracker.obtain().also { velocityTracker = it }
        tracker.addMovement(event)
    }

    override fun onInterceptTouchEvent(rv: RecyclerView, event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                resetVelocityTracker()
                val row = touchedItem(rv, event)
                if (openRow !== row) closeOpenRow()
                touchedRow = row?.takeIf { it.canRevealAction }
                downX = event.x
                downY = event.y
                startedInLeftEdgeGuard = (openRow == null) && SwipeRevealMath.isInLeftEdgeGuard(event.x, rv.width)
                if (touchedRow != null) addVelocityMovement(event)
            }

            MotionEvent.ACTION_MOVE -> {
                val row = touchedRow ?: return false
                addVelocityMovement(event)
                val deltaX = event.x - downX
                val dx = abs(deltaX)
                val dy = abs(event.y - downY)
                if (dy > touchSlop && dy >= dx) {
                    touchedRow = null
                    resetVelocityTracker()
                    closeOpenRow()
                } else if (dx > touchSlop && dx > dy * 1.25f && row.canRevealAction) {
                    val allowDirection = row.isActionRevealed || (deltaX < 0f && !startedInLeftEdgeGuard)
                    if (!allowDirection) {
                        touchedRow = null
                        resetVelocityTracker()
                        return false
                    }
                    startOffsetPx = row.currentOffsetPx
                    rv.parent?.requestDisallowInterceptTouchEvent(true)
                    row.dragOffset(dragOffsetPx(row, event))
                    return true
                }
            }

            MotionEvent.ACTION_UP -> {
                touchedRow = null
                resetVelocityTracker()
            }

            MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_POINTER_DOWN -> {
                touchedRow = null
                resetVelocityTracker()
                closeOpenRow()
            }
        }
        return false
    }

    override fun onTouchEvent(rv: RecyclerView, event: MotionEvent) {
        val row = touchedRow ?: return
        when (event.actionMasked) {
            MotionEvent.ACTION_MOVE -> {
                addVelocityMovement(event)
                row.dragOffset(dragOffsetPx(row, event))
            }

            MotionEvent.ACTION_UP -> {
                addVelocityMovement(event)
                val velocityX = velocityTracker?.let {
                    it.computeCurrentVelocity(1000)
                    it.xVelocity / row.scaleX.coerceAtLeast(0.5f)
                } ?: 0f
                resetVelocityTracker()
                val offset = dragOffsetPx(row, event)
                val target = if (row.parent === rv && row.canRevealAction) {
                    SwipeRevealMath.settleTarget(
                        offsetPx = offset,
                        rowWidthPx = row.width,
                        revealDistancePx = row.revealDistance,
                        velocityXPxPerSec = velocityX,
                        flingThresholdPx = flingThresholdPx,
                        fullSwipeEnabled = row.isFullSwipeEnabled,
                    )
                } else {
                    SwipeRevealMath.SettleTarget.COVERED
                }
                when (target) {
                    SwipeRevealMath.SettleTarget.FULL_SWIPE_DELETE -> {
                        openRow = null
                        row.commitFullSwipeDelete()
                    }
                    SwipeRevealMath.SettleTarget.REVEALED -> {
                        row.settleAction(reveal = true)
                        openRow = row
                    }
                    SwipeRevealMath.SettleTarget.COVERED -> {
                        row.settleAction(reveal = false)
                        openRow = null
                    }
                }
                touchedRow = null
                rv.parent?.requestDisallowInterceptTouchEvent(false)
            }

            MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_POINTER_DOWN -> {
                resetVelocityTracker()
                row.settleAction(reveal = false)
                openRow = null
                touchedRow = null
                rv.parent?.requestDisallowInterceptTouchEvent(false)
            }
        }
    }

    fun closeOpenRow(animate: Boolean = true) {
        openRow?.dismissAction(animate)
        openRow = null
    }

    private fun dragOffsetPx(row: SwipeRevealRow, event: MotionEvent): Float {
        val scale = row.scaleX.coerceAtLeast(0.5f)
        val raw = startOffsetPx + (downX - event.x) / scale
        val maxOffset = SwipeRevealMath.maxDragOffsetPx(row.width, row.revealDistance, row.isFullSwipeEnabled)
        return raw.coerceIn(0f, maxOffset)
    }
}
