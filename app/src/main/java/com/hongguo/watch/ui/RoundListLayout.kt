package com.hongguo.watch.ui

import android.animation.ValueAnimator
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.os.Build
import android.view.View
import android.view.ViewGroup
import android.widget.ScrollView
import android.widget.TextView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView

/** 方屏和横向列表不安装圆屏效果。手势、回收和分页仍使用原来的 RecyclerView。 */
internal fun watchListLayout(surface: View, total: (() -> Int)? = null): LinearLayoutManager =
    if (WatchUi.useRoundLayout(surface.context)) RoundListLayout(surface, total)
    else LinearLayoutManager(surface.context)

private fun motionEnabled() = Build.VERSION.SDK_INT < 26 || ValueAnimator.areAnimatorsEnabled()

/** 简单选项列表沿用同一套缩放；表单和长文只加位置提示，输入和选区不跟着动。 */
internal fun ScrollView.useRoundScroll(surface: View, cards: Boolean = false) {
    if (!WatchUi.useRoundLayout(context)) return
    val content = getChildAt(0) ?: return
    val indicator = ArcIndicator()
    surface.overlay.add(indicator)
    isVerticalScrollBarEnabled = false
    val scale = cards && motionEnabled()
    fun update() {
        val viewport = height - paddingTop - paddingBottom
        if (!isShown || viewport <= 0) return indicator.hide()
        val range = (content.height - viewport).coerceAtLeast(0)
        val position = scrollY.coerceIn(0, range)
        if (scale && content is ViewGroup) {
            scaleRows(
                content, height, position,
                RoundListMotion.edgeStrength(position, height),
                RoundListMotion.edgeStrength(range - position, height),
            )
        }
        if (range == 0) indicator.hide()
        else indicator.update(surface, position.toFloat() / range, viewport.toFloat() / content.height)
    }
    setOnScrollChangeListener { _, _, _, _, _ -> update() }
    surface.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> update() }
}

private class RoundListLayout(
    private val surface: View,
    private val total: (() -> Int)?,
) : LinearLayoutManager(surface.context) {
    private val indicator = ArcIndicator()
    private val motion = motionEnabled()
    private var list: RecyclerView? = null
    private val recycled = RecyclerView.RecyclerListener { holder ->
        holder.itemView.apply {
            scaleX = 1f
            scaleY = 1f
            translationY = 0f
            alpha = 1f
        }
    }
    private val surfaceLayout = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> update() }

    override fun onAttachedToWindow(view: RecyclerView) {
        super.onAttachedToWindow(view)
        list = view
        view.addRecyclerListener(recycled)
        surface.overlay.add(indicator)
        surface.addOnLayoutChangeListener(surfaceLayout)
    }

    override fun onDetachedFromWindow(view: RecyclerView, recycler: RecyclerView.Recycler) {
        surface.removeOnLayoutChangeListener(surfaceLayout)
        surface.overlay.remove(indicator)
        view.removeRecyclerListener(recycled)
        list = null
        super.onDetachedFromWindow(view, recycler)
    }

    override fun calculateExtraLayoutSpace(state: RecyclerView.State, extraLayoutSpace: IntArray) {
        super.calculateExtraLayoutSpace(state, extraLayoutSpace)
        if (!motion) return
        // 缩短可见卡片后，相邻项需要在进入原始视口前就能绘制。
        extraLayoutSpace[0] = maxOf(extraLayoutSpace[0], height / 4)
        extraLayoutSpace[1] = maxOf(extraLayoutSpace[1], height / 3)
    }

    override fun onLayoutCompleted(state: RecyclerView.State?) {
        super.onLayoutCompleted(state)
        update()
    }

    override fun scrollVerticallyBy(dy: Int, recycler: RecyclerView.Recycler, state: RecyclerView.State): Int {
        val consumed = super.scrollVerticallyBy(dy, recycler, state)
        if (consumed != 0) update()
        return consumed
    }

    private fun update() {
        val view = list ?: return
        val h = height
        val first = getChildAt(0)
        val last = if (childCount > 0) getChildAt(childCount - 1) else null
        if (first == null || last == null || h <= 0 || !view.isShown || itemCount == 0) {
            indicator.hide()
            return
        }
        val upper = if (getPosition(first) == 0) {
            val margin = (first.layoutParams as ViewGroup.MarginLayoutParams).topMargin
            RoundListMotion.edgeStrength(paddingTop - getDecoratedTop(first) + margin, h)
        } else 1f
        val lower = if (getPosition(last) == itemCount - 1) {
            val margin = (last.layoutParams as ViewGroup.MarginLayoutParams).bottomMargin
            RoundListMotion.edgeStrength(getDecoratedBottom(last) + margin + paddingBottom - h, h)
        } else 1f
        if (motion) scaleRows(view, h, 0, upper, lower)
        if (upper <= 0f && lower <= 0f) {
            indicator.hide()
            return
        }
        val start = findViewByPosition(findFirstVisibleItemPosition()) ?: return indicator.hide()
        val end = findViewByPosition(findLastVisibleItemPosition()) ?: return indicator.hide()
        val from = getPosition(start) +
            ((paddingTop - start.top).toFloat() / start.height.coerceAtLeast(1)).coerceIn(0f, 1f)
        val to = getPosition(end) +
            ((h - paddingBottom - end.top).toFloat() / end.height.coerceAtLeast(1)).coerceIn(0f, 1f)
        val count = maxOf(itemCount, total?.invoke() ?: 0)
        val position = when {
            upper <= 0f -> 0f
            lower <= 0f && count == itemCount -> 1f
            else -> RoundListMotion.scrollFraction(from, to, count)
        }
        indicator.update(surface, position, (to - from) / count)
    }

}

/** 从阅读区向两个方向排，收回缩短的高度。只修改现有视图的绘制属性，不启动动画或重新测量。 */
private fun scaleRows(rows: ViewGroup, h: Int, scroll: Int, upper: Float, lower: Float) {
    val line = scroll + h * RoundListMotion.READING_LINE
    var split = 0
    while (split < rows.childCount) {
        val child = rows.getChildAt(split)
        if (child.visibility != View.GONE && child.top >= line) break
        split++
    }
    var offset = 0f
    for (i in split until rows.childCount) {
        val child = rows.getChildAt(i)
        if (child.visibility == View.GONE) continue
        val strength = if (child is TextView && !child.isClickable) lower * 0.35f else lower
        val scale = RoundListMotion.scale(h + scroll - child.top - offset, h, true, strength)
        transform(child, scale, offset, true)
        offset -= child.height * (1f - scale)
    }
    offset = 0f
    for (i in split - 1 downTo 0) {
        val child = rows.getChildAt(i)
        if (child.visibility == View.GONE) continue
        val strength = if (child is TextView && !child.isClickable) upper * 0.35f else upper
        val scale = RoundListMotion.scale(child.bottom - scroll + offset, h, false, strength)
        transform(child, scale, offset, false)
        offset += child.height * (1f - scale)
    }
}

private fun transform(child: View, scale: Float, offset: Float, bottom: Boolean) {
    child.pivotX = child.width * 0.5f
    child.pivotY = if (bottom) 0f else child.height.toFloat()
    child.scaleX = scale
    child.scaleY = scale
    child.translationY = offset
    child.alpha = scale
}

/** 不占用触控区域。位置按首尾两项可见比例计算，支持长短不一的评论。 */
private class ArcIndicator : Drawable() {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeCap = Paint.Cap.ROUND
        style = Paint.Style.STROKE
    }
    private val arc = RectF()
    private var position = 0f
    private var portion = 0f

    fun hide() {
        if (portion == 0f) return
        portion = 0f
        invalidateSelf()
    }

    fun update(surface: View, progress: Float, extent: Float) {
        val diameter = minOf(surface.width, surface.height)
        if (diameter <= 0) return hide()
        val next = extent.coerceIn(0.3f, 1f)
        if (portion == next && position == progress &&
            bounds.width() == surface.width && bounds.height() == surface.height
        ) return
        portion = next
        position = progress
        setBounds(0, 0, surface.width, surface.height)
        paint.strokeWidth = diameter * 0.024f
        val radius = diameter * 0.464f
        val centerX = surface.width / 2f
        val centerY = surface.height / 2f
        arc.set(centerX - radius, centerY - radius, centerX + radius, centerY + radius)
        invalidateSelf()
    }

    override fun draw(canvas: Canvas) {
        if (portion <= 0f) return
        val length = 20f * portion
        val start = -10f + (20f - length) * position
        val end = start + length
        // 两段深色弧在端点处收为圆点，不用底色把轨道盖掉。
        paint.color = 0xFF34353D.toInt()
        canvas.drawArc(arc, -14f, (start + 10f).coerceAtLeast(0.05f), false, paint)
        canvas.drawArc(arc, end + 4f, (10f - end).coerceAtLeast(0.05f), false, paint)
        paint.color = 0xFFD1D2DB.toInt()
        canvas.drawArc(arc, start, length, false, paint)
    }

    override fun setAlpha(alpha: Int) = Unit
    override fun setColorFilter(colorFilter: ColorFilter?) = Unit
    @Suppress("DEPRECATION")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}
