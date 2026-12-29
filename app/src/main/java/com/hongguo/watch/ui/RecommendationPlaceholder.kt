// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.util.AttributeSet
import android.view.View
import com.hongguo.watch.R

/** A static preview of the initial layout. No timers, fake content or touch targets. */
class RecommendationPlaceholder(context: Context, attrs: AttributeSet) : View(context, attrs) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val surface = context.getColor(R.color.bg_elevated)
    private val bar = context.getColor(R.color.stroke)
    private val density = resources.displayMetrics.density
    private val round = WatchUi.useRoundLayout(context)
    var listMode: Boolean = false
        set(value) {
            field = value
            invalidate()
        }

    override fun onDraw(canvas: Canvas) {
        val inset = if (round) width * 0.09f else 3f * density
        val available = width - inset * 2
        if (available < 48 * density) return
        val gap = 6f * density
        fun block(x: Float, y: Float, w: Float, h: Float, shade: Int = surface) {
            paint.color = shade
            val radius = minOf(8f * density, h * 0.5f)
            canvas.drawRoundRect(x, y, x + w, y + h, radius, radius, paint)
        }
        var top = 0f
        if (!round) {
            val hero = WatchPresentation.bannerHeight(
                height, WatchUi.dp(context, 64f), WatchUi.dp(context, 112f),
            ).toFloat()
            block(inset, top, available, hero)
            block(inset + gap, hero - 4 * gap, available * .52f, gap, bar)
            block(inset + gap, hero - 2 * gap, available * .21f, gap * .72f, bar)
            top = hero + gap
        }
        if (listMode || round) {
            val row = 52f * density
            while (top < height) {
                block(inset, top, available, row)
                block(inset + gap, top + gap, row * .58f, row - gap * 2, bar)
                block(inset + row, top + gap * 2, (available - row) * .78f, gap, bar)
                block(inset + row, top + gap * 5, (available - row) * .43f, gap * .8f, bar)
                top += row + gap
            }
        } else {
            val poster = (available - 2 * gap) / 3
            while (top < height) {
                repeat(3) { column ->
                    val left = inset + column * (poster + gap)
                    block(left, top, poster, poster * 1.25f)
                    block(left, top + poster * 1.25f + gap, poster * .74f, gap, bar)
                }
                top += poster * 1.25f + 4 * gap
            }
        }
    }
}
