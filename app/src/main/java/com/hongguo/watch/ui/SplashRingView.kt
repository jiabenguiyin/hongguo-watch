// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import androidx.core.content.ContextCompat
import com.hongguo.watch.R
import kotlin.math.min

/**
 * v3 开屏单圈细轨 + 红橙弧高光（非双环）。
 * [arcAlpha] 0..1 供入场动效。
 */
class SplashRingView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : View(context, attrs, defStyleAttr) {

    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val arcPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val oval = RectF()

    var arcAlpha: Float = 1f
        set(value) {
            field = value.coerceIn(0f, 1f)
            invalidate()
        }

    override fun onDraw(canvas: Canvas) {
        val stroke = min(width, height) * 0.012f
        val inset = stroke * 0.5f + min(width, height) * 0.04f
        oval.set(inset, inset, width - inset, height - inset)

        trackPaint.strokeWidth = stroke
        trackPaint.color = ContextCompat.getColor(context, R.color.splash_ring_track)
        canvas.drawOval(oval, trackPaint)

        arcPaint.strokeWidth = stroke * 1.15f
        val accent = ContextCompat.getColor(context, R.color.accent)
        val a = (arcAlpha * 230f).toInt().coerceIn(0, 255)
        arcPaint.color = (accent and 0x00FFFFFF) or (a shl 24)
        // 右上弧
        canvas.drawArc(oval, -48f, 56f, false, arcPaint)
        // 左下弧（略柔）
        arcPaint.color = (accent and 0x00FFFFFF) or ((a * 0.75f).toInt().coerceIn(0, 255) shl 24)
        canvas.drawArc(oval, 132f, 58f, false, arcPaint)
    }
}
