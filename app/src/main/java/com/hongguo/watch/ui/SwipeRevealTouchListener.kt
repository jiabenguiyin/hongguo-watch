package com.hongguo.watch.ui

import android.view.MotionEvent
import android.view.ViewConfiguration
import androidx.recyclerview.widget.RecyclerView
import kotlin.math.abs

/** Observe the whole row, including touches that start on a play or resume button. */
internal class SwipeRevealTouchListener(
    list: RecyclerView,
) : RecyclerView.SimpleOnItemTouchListener() {
    private val touchSlop = ViewConfiguration.get(list.context).scaledTouchSlop.toFloat()
    private var openRow: SwipeRevealRow? = null
    private var touchedRow: SwipeRevealRow? = null
    private var downX = 0f
    private var downY = 0f
    private var startProgress = 0f

    override fun onInterceptTouchEvent(rv: RecyclerView, event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val row = rv.findChildViewUnder(event.x, event.y) as? SwipeRevealRow
                if (openRow !== row) closeOpenRow()
                touchedRow = row?.takeIf { it.canRevealAction }
                downX = event.x
                downY = event.y
            }

            MotionEvent.ACTION_MOVE -> {
                val row = touchedRow ?: return false
                val dx = abs(event.x - downX)
                val dy = abs(event.y - downY)
                if (dy > touchSlop && dy >= dx) {
                    touchedRow = null
                    closeOpenRow()
                } else if (dx > touchSlop && dx > dy * 1.25f && row.canRevealAction) {
                    startProgress = row.actionProgress
                    rv.parent?.requestDisallowInterceptTouchEvent(true)
                    row.dragAction(progress(row, event))
                    return true
                }
            }

            MotionEvent.ACTION_UP -> touchedRow = null
            MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_POINTER_DOWN -> {
                touchedRow = null
                closeOpenRow()
            }
        }
        return false
    }

    override fun onTouchEvent(rv: RecyclerView, event: MotionEvent) {
        val row = touchedRow ?: return
        when (event.actionMasked) {
            MotionEvent.ACTION_MOVE -> row.dragAction(progress(row, event))
            MotionEvent.ACTION_UP -> {
                val reveal = row.parent === rv && row.canRevealAction && progress(row, event) >= 0.5f
                row.settleAction(reveal)
                openRow = row.takeIf { reveal }
                touchedRow = null
                rv.parent?.requestDisallowInterceptTouchEvent(false)
            }
            MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_POINTER_DOWN -> {
                row.settleAction(false)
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

    private fun progress(row: SwipeRevealRow, event: MotionEvent): Float =
        (startProgress + (downX - event.x) / row.revealDistance).coerceIn(0f, 1f)
}
