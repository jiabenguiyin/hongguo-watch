package com.hongguo.watch.ui

import android.content.Context
import android.graphics.Matrix
import android.graphics.drawable.Drawable
import android.util.AttributeSet
import androidx.appcompat.widget.AppCompatImageView

/** 竖版海报放进横幅时优先展示上部人物，保留原始比例。 */
class BannerCoverView(context: Context, attrs: AttributeSet) : AppCompatImageView(context, attrs) {
    private val crop = Matrix()

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        fitCover()
    }

    override fun setImageDrawable(drawable: Drawable?) {
        super.setImageDrawable(drawable)
        fitCover()
    }

    private fun fitCover() {
        if (width <= 0 || height <= 0) return
        val image = drawable ?: return
        val w = image.intrinsicWidth
        val h = image.intrinsicHeight
        crop.reset()
        if (w > 0 && h > 0) {
            val scale = maxOf(width.toFloat() / w, height.toFloat() / h)
            crop.setScale(scale, scale)
            val anchor = if (h > w) 0.115f else 0.5f
            crop.postTranslate((width - w * scale) / 2f, (height - h * scale) * anchor)
        }
        imageMatrix = crop
    }
}
