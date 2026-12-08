// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.ui

import android.content.Context
import android.graphics.BitmapFactory
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Shader
import android.util.AttributeSet
import android.view.View
import com.hongguo.watch.R

class SplashMarkView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : View(context, attrs, defStyleAttr) {

    // 沿 256 × 256 原图的玻璃边缘裁切，去掉被一并裁进 PNG 的背景。
    private val glassOutline = Path().apply {
        moveTo(127f, 35.5f)
        cubicTo(204f, 35.5f, 225.5f, 56.8f, 225.5f, 132.5f)
        cubicTo(225.5f, 208.2f, 204f, 229.5f, 127f, 229.5f)
        cubicTo(50f, 229.5f, 28.5f, 208.2f, 28.5f, 132.5f)
        cubicTo(28.5f, 56.8f, 50f, 35.5f, 127f, 35.5f)
        close()
    }

    private val markPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
        val bitmap = BitmapFactory.decodeResource(resources, R.drawable.ic_splash_mark)
        shader = BitmapShader(bitmap, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
    }

    override fun onDraw(canvas: Canvas) {
        val size = minOf(width, height)
        if (size == 0) return

        val scale = size / 256f
        val saveCount = canvas.save()
        canvas.translate((width - size) / 2f, (height - size) / 2f)
        canvas.scale(scale, scale)
        canvas.drawPath(glassOutline, markPaint)
        canvas.restoreToCount(saveCount)
    }
}
