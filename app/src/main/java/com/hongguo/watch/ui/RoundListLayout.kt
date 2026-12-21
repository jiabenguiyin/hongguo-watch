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

/** 位置弧条和圆盘排布只用于圆表。方表单独处理，保留原列表和网格布局。 */
internal fun watchListLayout(surface: View, pages: WatchListPages? = null): LinearLayoutManager =
    if (WatchUi.useRoundLayout(surface.context)) RoundListLayout(surface, pages)
    else LinearLayoutManager(surface.context)

internal class WatchListPages(val contentRows: () -> Int, val lookAhead: () -> Int)

private fun motionEnabled() = Build.VERSION.SDK_INT < 26 || ValueAnimator.areAnimatorsEnabled()

/** 只在创建列表时安装一次。后续列表/网格互换沿用监听，横向轮播和选集不挂载。 */
internal fun RecyclerView.enableRectangularMotion() {
    if (!WatchUi.isRectangularWatch(context) || !motionEnabled()) return
    itemAnimator = null
    fun update() {
        if (height <= 0 || childCount == 0) return
        val first = getChildAt(0)
        val last = getChildAt(childCount - 1)
        val upper = when {
            !canScrollVertically(-1) -> 0f
            getChildAdapterPosition(first) == 0 -> RoundListMotion.edgeStrength(paddingTop - first.top, height)
            else -> 1f
        }
        val lower = when {
            !canScrollVertically(1) -> 0f
            getChildAdapterPosition(last) == (adapter?.itemCount ?: 0) - 1 ->
                RoundListMotion.edgeStrength(last.bottom + paddingBottom - height, height)
            else -> 1f
        }
        scaleRectangularRows(this, height, 0, upper, lower)
    }
    addRecyclerListener { holder ->
        holder.itemView.scaleX = 1f
        holder.itemView.scaleY = 1f
    }
    addOnScrollListener(object : RecyclerView.OnScrollListener() {
        override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) = update()
    })
    addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> update() }
}

private fun scaleRectangularRows(
    rows: ViewGroup, h: Int, scroll: Int, upper: Float, lower: Float, fixed: Set<View> = emptySet(),
) {
    for (i in 0 until rows.childCount) {
        val row = rows.getChildAt(i)
        if (row.visibility != View.VISIBLE || row in fixed) continue
        val top = row.top - scroll
        val scale = RoundListMotion.rectangularScale(top, row.bottom - scroll, h, upper, lower)
        if (scale < 1f) {
            // 同排海报共用横向中心。朝屏幕中间的一边固定，避免卡片重叠或改变滚动距离。
            row.pivotX = rows.width / 2f - row.left
            row.pivotY = if (top > h / 2) 0f else row.height.toFloat()
        }
        row.scaleX = scale
        row.scaleY = scale
    }
}

/** 统一使用外层滚动视口。分组只缩放里面的行，避免父子叠加。 */
internal fun ViewGroup.useRectangularScroll(
    groups: List<ViewGroup> = emptyList(),
    fixed: Set<View> = emptySet(),
    includeDirectRows: Boolean = true,
) {
    if (!WatchUi.isRectangularWatch(context) || !motionEnabled()) return
    val content = getChildAt(0) as? ViewGroup ?: return
    val skip = fixed + groups
    fun update() {
        if (height <= 0 || !isShown) return
        val range = (content.height + paddingTop + paddingBottom - height).coerceAtLeast(0)
        val position = scrollY.coerceIn(0, range)
        val upper = RoundListMotion.edgeStrength(position, height)
        val lower = RoundListMotion.edgeStrength(range - position, height)
        val origin = position - content.top
        if (includeDirectRows) scaleRectangularRows(content, height, origin, upper, lower, skip)
        for (group in groups) {
            if (group.parent === content && group.visibility == View.VISIBLE) {
                scaleRectangularRows(group, height, origin - group.top, upper, lower)
            }
        }
    }
    setOnScrollChangeListener { _, _, _, _, _ -> update() }
    content.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> update() }
    addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> update() }
}

/** 简单选项列表沿用同一套缩放；表单和长文只加位置提示，输入和选区不跟着动。 */
internal fun ScrollView.useWatchScroll(surface: View, cards: Boolean = false) {
    if (!WatchUi.useRoundLayout(context)) {
        if (cards) useRectangularScroll()
        return
    }
    val scale = cards && motionEnabled()
    val content = getChildAt(0) ?: return
    val indicator = ArcIndicator()
    surface.overlay.add(indicator)
    isVerticalScrollBarEnabled = false
    fun update() {
        val viewport = height - paddingTop - paddingBottom
        if (!isShown || viewport <= 0) return indicator.hide()
        val range = (content.height - viewport).coerceAtLeast(0)
        val position = scrollY.coerceIn(0, range)
        if (scale && content is ViewGroup) {
            val upper = RoundListMotion.edgeStrength(position, height)
            val lower = RoundListMotion.edgeStrength(range - position, height)
            scaleRows(content, height, position, upper, lower)
        }
        if (range == 0) indicator.hide()
        else indicator.update(surface, position.toFloat() / range, viewport.toFloat() / content.height)
    }
    setOnScrollChangeListener { _, _, _, _, _ -> update() }
    // 设置分组可能在首帧后追加。外框大小不变时也要更新弧条和末行缩放。
    if (cards) content.addOnLayoutChangeListener { _, _, top, _, bottom, _, oldTop, _, oldBottom ->
        if (oldBottom > oldTop && bottom - top != oldBottom - oldTop) update()
    }
    surface.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> update() }
}

private class RoundListLayout(
    private val surface: View,
    private val pages: WatchListPages?,
) : LinearLayoutManager(surface.context) {
    private val indicator = ArcIndicator(if (pages == null) 20f else 28f)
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
        indicator.hide()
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
        val count = pages?.contentRows?.invoke()?.coerceIn(0, itemCount) ?: itemCount
        if (count == 0) return indicator.hide()
        val from = rowAt(start, paddingTop, count)
        val to = rowAt(end, h - paddingBottom, count)
        val ahead = pages?.lookAhead?.invoke() ?: 0
        val position = when {
            upper <= 0f -> 0f
            lower <= 0f && ahead == 0 -> 1f
            else -> RoundListMotion.scrollFraction(from, to, count, ahead)
        }
        indicator.update(surface, position, (to - from) / maxOf(count.toFloat(), to + ahead))
    }

    private fun rowAt(child: View, y: Int, count: Int): Float {
        val lp = child.layoutParams as ViewGroup.MarginLayoutParams
        return RoundListMotion.rowAt(
            getPosition(child), y, getDecoratedTop(child) - lp.topMargin,
            getDecoratedBottom(child) + lp.bottomMargin, count,
        )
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
private class ArcIndicator(private val sweep: Float = 20f) : Drawable() {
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
        val half = sweep * .5f
        val length = sweep * portion
        val start = -half + (sweep - length) * position
        val end = start + length
        // 两段深色弧在端点处收为圆点，不用底色把轨道盖掉。
        paint.color = 0xFF34353D.toInt()
        canvas.drawArc(arc, -half - 4f, (start + half).coerceAtLeast(0.05f), false, paint)
        canvas.drawArc(arc, end + 4f, (half - end).coerceAtLeast(0.05f), false, paint)
        paint.color = 0xFFD1D2DB.toInt()
        canvas.drawArc(arc, start, length, false, paint)
    }

    override fun setAlpha(alpha: Int) = Unit
    override fun setColorFilter(colorFilter: ColorFilter?) = Unit
    @Suppress("DEPRECATION")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}
