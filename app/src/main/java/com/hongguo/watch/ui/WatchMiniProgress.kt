package com.hongguo.watch.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.widget.ProgressBar
import androidx.core.content.ContextCompat
import com.hongguo.watch.R
import com.hongguo.watch.player.PlayerChromeInsets.MiniTrack

/** 收起控件后的只读进度。圆表用贴下沿的短弧，方表把横条两端收进圆角。 */
class WatchMiniProgress(context: Context, attrs: AttributeSet) : ProgressBar(context, attrs) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val accent = ContextCompat.getColor(context, R.color.accent)
    private val arc = RectF()
    private var track: MiniTrack? = null
    var durationKnown = false
        set(value) {
            if (field == value) return
            field = value
            invalidate()
        }

    internal fun fit(geometry: MiniTrack?) {
        if (track == geometry) return
        track = geometry
        val target = geometry?.height ?: resources.getDimensionPixelSize(R.dimen.watch_mini_progress_h)
        if (layoutParams.height != target) layoutParams = layoutParams.apply { height = target }
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        if (!durationKnown) return
        val shape = track ?: return super.onDraw(canvas)
        if (shape.round) {
            val cx = width * .5f
            val cy = height - shape.diameter * .5f
            val r = shape.radius
            arc.set(cx - r, cy - r, cx + r, cy + r)
        }
        paint.strokeWidth = shape.stroke + 1.5f
        paint.color = 0x66000000
        drawTrack(canvas, shape, 1f)
        paint.strokeWidth = shape.stroke
        paint.color = 0x55FFFFFF
        drawTrack(canvas, shape, 1f)
        val limit = max.coerceAtLeast(1)
        if (secondaryProgress > progress) {
            paint.color = 0x66FFFFFF
            drawTrack(canvas, shape, secondaryProgress.toFloat() / limit)
        }
        if (progress > 0) {
            paint.color = accent
            drawTrack(canvas, shape, progress.toFloat() / limit)
        }
    }

    private fun drawTrack(canvas: Canvas, shape: MiniTrack, fraction: Float) {
        if (shape.round) {
            canvas.drawArc(arc, 90f + MiniTrack.HALF_ANGLE, -2f * MiniTrack.HALF_ANGLE * fraction, false, paint)
        } else {
            val y = height - shape.gap
            val length = (width - 2f * shape.side).coerceAtLeast(0f)
            canvas.drawLine(shape.side, y, shape.side + length * fraction, y, paint)
        }
    }
}
