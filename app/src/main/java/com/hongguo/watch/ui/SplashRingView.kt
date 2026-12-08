// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.ui

import android.content.Context
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import kotlin.math.min

/**
 * v3 开屏单圈细轨 + 红橙弧高光（带 soft bloom，对齐参考 05，非双环）。
 * [arcAlpha] 0..1 供入场动效。
 */
class SplashRingView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : View(context, attrs, defStyleAttr) {

    init {
        // BlurMaskFilter 需要软件层
        setLayerType(LAYER_TYPE_SOFTWARE, null)
    }

    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val bloomPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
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
        val short = min(width, height).toFloat()
        val stroke = short * 0.0105f
        // 轨略靠内，给 bloom 留边
        val inset = short * 0.085f
        oval.set(inset, inset, width - inset, height - inset)

        // 浅灰细轨（近透明玻璃边）
        trackPaint.strokeWidth = stroke
        trackPaint.color = 0x55FFFFFF
        canvas.drawOval(oval, trackPaint)

        val a = arcAlpha
        // 右上主弧 + 左下辅弧（对齐参考：rim light）
        drawGlowingArc(
            canvas = canvas,
            startAngle = -42f,
            sweep = 62f,
            coreStroke = stroke * 1.35f,
            coreColor = 0xFFFF4D6A.toInt(),
            alphaScale = a,
        )
        drawGlowingArc(
            canvas = canvas,
            startAngle = 128f,
            sweep = 64f,
            coreStroke = stroke * 1.2f,
            coreColor = 0xFFFF3B5C.toInt(),
            alphaScale = a * 0.88f,
        )
    }

    private fun drawGlowingArc(
        canvas: Canvas,
        startAngle: Float,
        sweep: Float,
        coreStroke: Float,
        coreColor: Int,
        alphaScale: Float,
    ) {
        val baseA = ((coreColor ushr 24) * alphaScale).toInt().coerceIn(0, 255)
        val rgb = coreColor and 0x00FFFFFF

        // 外层 soft bloom
        bloomPaint.strokeWidth = coreStroke * 4.2f
        bloomPaint.color = rgb or ((baseA * 0.22f).toInt().coerceIn(0, 255) shl 24)
        bloomPaint.maskFilter = BlurMaskFilter(coreStroke * 2.4f, BlurMaskFilter.Blur.NORMAL)
        canvas.drawArc(oval, startAngle, sweep, false, bloomPaint)

        bloomPaint.strokeWidth = coreStroke * 2.4f
        bloomPaint.color = rgb or ((baseA * 0.40f).toInt().coerceIn(0, 255) shl 24)
        bloomPaint.maskFilter = BlurMaskFilter(coreStroke * 1.2f, BlurMaskFilter.Blur.NORMAL)
        canvas.drawArc(oval, startAngle, sweep, false, bloomPaint)

        // 芯线高光
        arcPaint.maskFilter = null
        arcPaint.strokeWidth = coreStroke
        arcPaint.color = rgb or (baseA shl 24)
        canvas.drawArc(oval, startAngle, sweep, false, arcPaint)

        // 更亮的内芯（略偏橙）
        arcPaint.strokeWidth = coreStroke * 0.45f
        arcPaint.color = 0xFFFF8A7A.toInt() and 0x00FFFFFF or
            (((baseA * 0.85f).toInt().coerceIn(0, 255)) shl 24)
        canvas.drawArc(oval, startAngle + sweep * 0.12f, sweep * 0.76f, false, arcPaint)
    }
}
