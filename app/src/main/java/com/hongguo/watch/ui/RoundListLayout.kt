package com.hongguo.watch.ui

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.os.Build
import android.view.View
import android.view.ViewGroup
import android.view.animation.PathInterpolator
import android.widget.ScrollView
import android.widget.TextView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.hongguo.watch.R
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

/** 圆表用圆盘排布与弧形滚动条；方表保留原列表/网格布局并挂接灵动垂直胶囊滚动条。 */
internal fun watchListLayout(surface: View, pages: WatchListPages? = null): LinearLayoutManager = when {
    WatchUi.useRoundLayout(surface.context) -> RoundListLayout(surface, pages)
    WatchUi.isRectangularWatch(surface.context) -> RectangularListLayout(surface, pages)
    else -> LinearLayoutManager(surface.context)
}

internal class WatchListPages(val contentRows: () -> Int, val lookAhead: () -> Int)

private fun motionEnabled() = Build.VERSION.SDK_INT < 26 || ValueAnimator.areAnimatorsEnabled()

private fun resolveRectangularSurface(view: View): View {
    (view.getTag(R.id.tag_watch_indicator_surface) as? View)?.let { return it }
    var current: View = view
    while (true) {
        val parent = current.parent as? View ?: break
        if (parent.id == android.R.id.content) return current
        current = parent
    }
    return view
}

private class RectangularListLayout(
    private val surface: View,
    private val pages: WatchListPages?,
) : LinearLayoutManager(surface.context) {
    override fun onAttachedToWindow(view: RecyclerView) {
        super.onAttachedToWindow(view)
        view.setTag(R.id.tag_watch_indicator_surface, surface)
        view.setTag(R.id.tag_watch_indicator_pages, pages)
    }
}

/** 只在创建列表时安装一次。后续列表/网格互换沿用监听，横向轮播和选集不挂载。 */
internal fun RecyclerView.enableRectangularMotion() {
    if (!WatchUi.isRectangularWatch(context)) return
    val animateRows = motionEnabled()
    if (animateRows) itemAnimator = null
    isVerticalScrollBarEnabled = false

    val attachIndicator = getTag(R.id.tag_watch_indicator_attached) != true
    var indicatorSurface: View? = null
    var indicator: LinearIndicator? = null
    var attachedToOverlay = false
    var cachedTotalRows = -1
    var cachedViewportHeight = -1
    var cachedSizeFraction = WearScrollIndicatorMath.MIN_SIZE_FRACTION

    fun ensureIndicator(): LinearIndicator? {
        if (!attachIndicator) return null
        val desiredSurface = resolveRectangularSurface(this)
        if (indicator != null && indicatorSurface === desiredSurface) {
            if (!attachedToOverlay && isAttachedToWindow) {
                desiredSurface.overlay.add(indicator!!)
                attachedToOverlay = true
            }
            return indicator
        }
        indicator?.detach()
        if (attachedToOverlay) {
            indicatorSurface?.overlay?.remove(indicator!!)
            attachedToOverlay = false
        }
        indicatorSurface = desiredSurface
        val created = LinearIndicator(desiredSurface, this)
        indicator = created
        if (isAttachedToWindow) {
            desiredSurface.overlay.add(created)
            attachedToOverlay = true
        }
        return created
    }

    fun detachIndicator() {
        indicator?.detach()
        if (attachedToOverlay) {
            indicator?.let { indicatorSurface?.overlay?.remove(it) }
            attachedToOverlay = false
        }
    }

    fun updateIndicator(fromScroll: Boolean) {
        val ind = ensureIndicator() ?: return
        val h = height
        val count = adapter?.itemCount ?: 0
        if (!isShown || h <= 0 || childCount == 0 || count == 0) {
            cachedTotalRows = -1
            ind.hide()
            return
        }
        val canUp = canScrollVertically(-1)
        val canDown = canScrollVertically(1)
        if (!canUp && !canDown) {
            cachedTotalRows = -1
            ind.hide()
            return
        }
        val pages = getTag(R.id.tag_watch_indicator_pages) as? WatchListPages
        val lm = layoutManager as? LinearLayoutManager
        val position: Float
        val effectiveTotal: Int
        val rawExtent: Float
        if (pages != null && lm != null) {
            val contentCount = pages.contentRows().coerceIn(0, count)
            val start = lm.findViewByPosition(lm.findFirstVisibleItemPosition())
            val end = lm.findViewByPosition(lm.findLastVisibleItemPosition())
            if (contentCount == 0 || start == null || end == null) {
                cachedTotalRows = -1
                ind.hide()
                return
            }
            val startLp = start.layoutParams as ViewGroup.MarginLayoutParams
            val endLp = end.layoutParams as ViewGroup.MarginLayoutParams
            val from = RoundListMotion.rowAt(
                lm.getPosition(start), paddingTop,
                lm.getDecoratedTop(start) - startLp.topMargin,
                lm.getDecoratedBottom(start) + startLp.bottomMargin,
                contentCount,
            )
            val to = RoundListMotion.rowAt(
                lm.getPosition(end), h - paddingBottom,
                lm.getDecoratedTop(end) - endLp.topMargin,
                lm.getDecoratedBottom(end) + endLp.bottomMargin,
                contentCount,
            )
            val ahead = pages.lookAhead()
            position = when {
                !canUp -> 0f
                !canDown && ahead == 0 -> 1f
                else -> RoundListMotion.scrollFraction(from, to, contentCount, ahead)
            }
            effectiveTotal = maxOf(contentCount, ceil(to.toDouble()).toInt() + ahead).coerceAtLeast(1)
            rawExtent = (to - from) / maxOf(contentCount.toFloat(), to + ahead).coerceAtLeast(1f)
        } else {
            val range = computeVerticalScrollRange()
            val extent = computeVerticalScrollExtent()
            val maxScroll = (range - extent).coerceAtLeast(0)
            if (maxScroll <= 0 || range <= 0) {
                cachedTotalRows = -1
                ind.hide()
                return
            }
            val offset = computeVerticalScrollOffset().coerceIn(0, maxScroll)
            position = when {
                !canUp -> 0f
                !canDown -> 1f
                else -> offset.toFloat() / maxScroll.toFloat()
            }
            effectiveTotal = count
            rawExtent = extent.toFloat() / range.toFloat()
        }
        if (cachedTotalRows != effectiveTotal || cachedViewportHeight != h) {
            cachedTotalRows = effectiveTotal
            cachedViewportHeight = h
            cachedSizeFraction = WearScrollIndicatorMath.clampSizeFraction(rawExtent)
        }
        ind.update(position, cachedSizeFraction, fromScroll)
    }

    fun update(fromScroll: Boolean) {
        if (animateRows && height > 0 && childCount > 0) {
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
        updateIndicator(fromScroll)
    }

    if (attachIndicator) {
        setTag(R.id.tag_watch_indicator_attached, true)
    }
    if (animateRows) {
        addRecyclerListener { holder ->
            holder.itemView.apply {
                scaleX = 1f
                scaleY = 1f
                alpha = 1f
                translationY = 0f
            }
        }
    }
    addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
        override fun onViewAttachedToWindow(v: View) {
            ensureIndicator()
            update(fromScroll = false)
        }

        override fun onViewDetachedFromWindow(v: View) {
            detachIndicator()
        }
    })
    addOnScrollListener(object : RecyclerView.OnScrollListener() {
        override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) {
            if (newState == RecyclerView.SCROLL_STATE_IDLE) {
                indicator?.onScrollIdle()
            } else {
                indicator?.onScrollActive()
            }
        }

        override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
            update(fromScroll = dy != 0)
        }
    })
    addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> update(fromScroll = false) }
    if (isAttachedToWindow) ensureIndicator()
}

private fun scaleRectangularRows(
    rows: ViewGroup, h: Int, scroll: Int, upper: Float, lower: Float, fixed: Set<View> = emptySet(),
) {
    for (i in 0 until rows.childCount) {
        val row = rows.getChildAt(i)
        if (row.visibility != View.VISIBLE || row in fixed) continue
        val top = row.top - scroll
        val bottom = row.bottom - scroll
        val scale = RoundListMotion.rectangularScale(top, bottom, h, upper, lower)
        if (scale < 1f) {
            // 同排海报共用横向中心与纵向位移；朝阅读区一边锚定，卡片灵动收拢且不重叠。
            row.pivotX = rows.width / 2f - row.left
            row.pivotY = if (top > h / 2) 0f else row.height.toFloat()
            row.scaleX = scale
            row.scaleY = scale
            row.alpha = RoundListMotion.rectangularAlpha(scale)
            row.translationY = RoundListMotion.rectangularTranslationY(top, bottom, h, scale)
        } else {
            if (row.scaleX != 1f) row.scaleX = 1f
            if (row.scaleY != 1f) row.scaleY = 1f
            if (row.alpha != 1f) row.alpha = 1f
            if (row.translationY != 0f) row.translationY = 0f
        }
    }
}

/** 统一使用外层滚动视口。分组只缩放里面的行，避免父子叠加；方表同时挂接垂直 M3 滚动条。 */
internal fun ViewGroup.useRectangularScroll(
    groups: List<ViewGroup> = emptyList(),
    fixed: Set<View> = emptySet(),
    includeDirectRows: Boolean = true,
) {
    if (!WatchUi.isRectangularWatch(context)) return
    val content = getChildAt(0) as? ViewGroup ?: return
    val animateRows = motionEnabled()
    val skip = fixed + groups

    val mountLinearIndicator = this is ScrollView && getTag(R.id.tag_watch_indicator_attached) != true
    var indicatorSurface: View? = null
    var indicator: LinearIndicator? = null
    var attachedToOverlay = false
    if (mountLinearIndicator) {
        setTag(R.id.tag_watch_indicator_attached, true)
        isVerticalScrollBarEnabled = false
    }

    fun ensureIndicator(): LinearIndicator? {
        if (!mountLinearIndicator) return null
        val desiredSurface = resolveRectangularSurface(this)
        if (indicator != null && indicatorSurface === desiredSurface) {
            if (!attachedToOverlay && isAttachedToWindow) {
                desiredSurface.overlay.add(indicator!!)
                attachedToOverlay = true
            }
            return indicator
        }
        indicator?.detach()
        if (attachedToOverlay) {
            indicatorSurface?.overlay?.remove(indicator!!)
            attachedToOverlay = false
        }
        indicatorSurface = desiredSurface
        val created = LinearIndicator(desiredSurface, this)
        indicator = created
        if (isAttachedToWindow) {
            desiredSurface.overlay.add(created)
            attachedToOverlay = true
        }
        return created
    }

    fun detachIndicator() {
        indicator?.detach()
        if (attachedToOverlay) {
            indicator?.let { indicatorSurface?.overlay?.remove(it) }
            attachedToOverlay = false
        }
    }

    fun update(fromScroll: Boolean) {
        val viewport = height - paddingTop - paddingBottom
        if (height <= 0 || viewport <= 0 || !isShown) {
            indicator?.hide()
            return
        }
        val range = (content.height - viewport).coerceAtLeast(0)
        val position = scrollY.coerceIn(0, range)
        if (animateRows) {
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
        val ind = ensureIndicator() ?: return
        if (range == 0) {
            ind.hide()
        } else {
            ind.update(
                progress = position.toFloat() / range,
                sizeFraction = WearScrollIndicatorMath.clampSizeFraction(viewport.toFloat() / content.height),
                fromScroll = fromScroll,
            )
        }
    }

    if (mountLinearIndicator) {
        addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) {
                ensureIndicator()
                update(fromScroll = false)
            }

            override fun onViewDetachedFromWindow(v: View) {
                detachIndicator()
            }
        })
        if (isAttachedToWindow) ensureIndicator()
    }
    setOnScrollChangeListener { _, _, scrollY, _, oldScrollY ->
        update(fromScroll = scrollY != oldScrollY)
    }
    content.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> update(fromScroll = false) }
    addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> update(fromScroll = false) }
}

/** 简单选项列表沿用同一套缩放；表单和长文只加位置提示，输入和选区不跟着动。 */
internal fun ScrollView.useWatchScroll(surface: View, cards: Boolean = false) {
    val round = WatchUi.useRoundLayout(context)
    val rectangular = !round && WatchUi.isRectangularWatch(context)
    if (!round && !rectangular) return

    val scaleRound = round && cards && motionEnabled()
    val content = getChildAt(0) ?: return
    val indicator: BaseWatchIndicator = if (round) {
        ArcIndicator(surface, this)
    } else {
        setTag(R.id.tag_watch_indicator_attached, true)
        LinearIndicator(surface, this)
    }
    var attachedToOverlay = false
    fun attachOverlay() {
        if (attachedToOverlay) return
        surface.overlay.add(indicator)
        attachedToOverlay = true
    }
    fun detachOverlay() {
        indicator.detach()
        if (!attachedToOverlay) return
        surface.overlay.remove(indicator)
        attachedToOverlay = false
    }
    attachOverlay()
    isVerticalScrollBarEnabled = false
    fun update(fromScroll: Boolean) {
        val viewport = height - paddingTop - paddingBottom
        if (!isShown || viewport <= 0) return indicator.hide()
        val range = (content.height - viewport).coerceAtLeast(0)
        val position = scrollY.coerceIn(0, range)
        if (scaleRound && content is ViewGroup) {
            val upper = RoundListMotion.edgeStrength(position, height)
            val lower = RoundListMotion.edgeStrength(range - position, height)
            scaleRows(content, height, position, upper, lower)
        }
        if (range == 0) {
            indicator.hide()
        } else {
            indicator.update(
                progress = position.toFloat() / range,
                sizeFraction = WearScrollIndicatorMath.clampSizeFraction(viewport.toFloat() / content.height),
                fromScroll = fromScroll,
            )
        }
    }
    addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
        override fun onViewAttachedToWindow(v: View) {
            attachOverlay()
            update(fromScroll = false)
        }

        override fun onViewDetachedFromWindow(v: View) {
            detachOverlay()
        }
    })
    setOnScrollChangeListener { _, _, scrollY, _, oldScrollY ->
        update(fromScroll = scrollY != oldScrollY)
    }
    // 设置分组可能在首帧后追加。外框大小不变时也要更新滚动条和末行缩放。
    if (cards) content.addOnLayoutChangeListener { _, _, top, _, bottom, _, oldTop, _, oldBottom ->
        if (oldBottom > oldTop && bottom - top != oldBottom - oldTop) update(fromScroll = false)
    }
    surface.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> update(fromScroll = false) }
    if (rectangular && cards) {
        // 已经标记 tag_watch_indicator_attached，此处仅挂载方屏灵动行缩放，不会重复画滚动条。
        useRectangularScroll()
    }
}

private class RoundListLayout(
    private val surface: View,
    private val pages: WatchListPages?,
) : LinearLayoutManager(surface.context) {
    private var indicator: ArcIndicator? = null
    private val motion = motionEnabled()
    private var list: RecyclerView? = null
    private var cachedTotalRows = -1
    private var cachedViewportHeight = -1
    private var cachedSizeFraction = WearScrollIndicatorMath.MIN_SIZE_FRACTION
    private val recycled = RecyclerView.RecyclerListener { holder ->
        holder.itemView.apply {
            scaleX = 1f
            scaleY = 1f
            translationY = 0f
            alpha = 1f
        }
    }
    private val scrollStateListener = object : RecyclerView.OnScrollListener() {
        override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) {
            if (newState == RecyclerView.SCROLL_STATE_IDLE) {
                indicator?.onScrollIdle()
            } else {
                indicator?.onScrollActive()
            }
        }
    }
    private val surfaceLayout = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
        update(fromScroll = false)
    }

    override fun onAttachedToWindow(view: RecyclerView) {
        super.onAttachedToWindow(view)
        list = view
        val created = ArcIndicator(surface, view)
        indicator = created
        view.addRecyclerListener(recycled)
        view.addOnScrollListener(scrollStateListener)
        surface.overlay.add(created)
        surface.addOnLayoutChangeListener(surfaceLayout)
    }

    override fun onDetachedFromWindow(view: RecyclerView, recycler: RecyclerView.Recycler) {
        surface.removeOnLayoutChangeListener(surfaceLayout)
        indicator?.let {
            it.detach()
            surface.overlay.remove(it)
        }
        indicator = null
        view.removeOnScrollListener(scrollStateListener)
        view.removeRecyclerListener(recycled)
        cachedTotalRows = -1
        cachedViewportHeight = -1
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
        update(fromScroll = false)
    }

    override fun scrollVerticallyBy(dy: Int, recycler: RecyclerView.Recycler, state: RecyclerView.State): Int {
        val consumed = super.scrollVerticallyBy(dy, recycler, state)
        if (consumed != 0) update(fromScroll = true)
        return consumed
    }

    private fun update(fromScroll: Boolean) {
        val view = list ?: return
        val ind = indicator ?: return
        val h = height
        val first = getChildAt(0)
        val last = if (childCount > 0) getChildAt(childCount - 1) else null
        if (first == null || last == null || h <= 0 || !view.isShown || itemCount == 0) {
            cachedTotalRows = -1
            ind.hide()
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
            cachedTotalRows = -1
            ind.hide()
            return
        }
        val start = findViewByPosition(findFirstVisibleItemPosition()) ?: return ind.hide()
        val end = findViewByPosition(findLastVisibleItemPosition()) ?: return ind.hide()
        val count = pages?.contentRows?.invoke()?.coerceIn(0, itemCount) ?: itemCount
        if (count == 0) return ind.hide()
        val from = rowAt(start, paddingTop, count)
        val to = rowAt(end, h - paddingBottom, count)
        val ahead = pages?.lookAhead?.invoke() ?: 0
        val position = when {
            upper <= 0f -> 0f
            lower <= 0f && ahead == 0 -> 1f
            else -> RoundListMotion.scrollFraction(from, to, count, ahead)
        }
        // 对齐 Wear M3 ScrollIndicator：滑块比例仅在条目总数或视口高度变化时重算，防止不等高卡片滑过时抖动。
        val effectiveTotal = maxOf(count, ceil(to.toDouble()).toInt() + ahead).coerceAtLeast(1)
        if (cachedTotalRows != effectiveTotal || cachedViewportHeight != h) {
            cachedTotalRows = effectiveTotal
            cachedViewportHeight = h
            val rawExtent = (to - from) / maxOf(count.toFloat(), to + ahead).coerceAtLeast(1f)
            cachedSizeFraction = WearScrollIndicatorMath.clampSizeFraction(rawExtent)
        }
        ind.update(
            progress = position,
            sizeFraction = cachedSizeFraction,
            fromScroll = fromScroll,
        )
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

/**
 * 圆/方表共用的 Wear OS Material 3 (1.7.1) 滚动指示条基类：
 * 统一提供 500ms 减速插值、像素量化防抖与 New / Scrolling / Idle 2.5s 自动淡出状态机，
 * 空闲、隐藏及 detach 时零定时器、零动画残留。
 */
private abstract class BaseWatchIndicator(
    protected val surface: View,
    private val source: View,
) : Drawable() {
    private enum class VisibilityState {
        HIDDEN,
        VISIBLE_ACTIVE,
        VISIBLE_IDLE_TIMER,
        FADING_OUT,
        IDLE_HIDDEN,
    }

    protected val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeCap = Paint.Cap.ROUND
        style = Paint.Style.STROKE
    }
    protected val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val decelerate = PathInterpolator(0f, 0f, 0f, 1f)

    protected var displayedPos = 0f
        private set
    private var targetPos = 0f
    protected var displayedSize = 0f
        private set
    private var targetSize = 0f
    private var initialized = false
    protected var isRtl = false
        private set

    protected var visibilityAlpha = 0f
        private set
    private var state = VisibilityState.HIDDEN
    private var scrollingActive = false

    private var sizeAnimator: ValueAnimator? = null
    private var posAnimator: ValueAnimator? = null
    private var alphaAnimator: ValueAnimator? = null

    private val autoHideRunnable = Runnable {
        if (state == VisibilityState.VISIBLE_IDLE_TIMER && !scrollingActive) {
            beginFadeOut()
        }
    }

    /** 更新几何参数，返回量化用的轨道像素长度；返回 <= 0f 表示当前不可绘制。 */
    protected abstract fun syncGeometry(widthPx: Int, heightPx: Int, density: Float, rtl: Boolean): Float

    protected abstract fun drawIndicator(canvas: Canvas)

    fun hide() {
        cancelHideTimer()
        cancelValueAnimators()
        cancelAlphaAnimator()
        scrollingActive = false
        initialized = false
        displayedSize = 0f
        targetSize = 0f
        if (visibilityAlpha != 0f || state != VisibilityState.HIDDEN) {
            visibilityAlpha = 0f
            state = VisibilityState.HIDDEN
            invalidateSelf()
        }
    }

    fun detach() = hide()

    fun onScrollActive() {
        scrollingActive = true
        if (!initialized || targetSize <= 0f || !source.isShown) return
        cancelHideTimer()
        state = VisibilityState.VISIBLE_ACTIVE
        animateAlphaTo(1f, WearScrollIndicatorMath.FADE_IN_DURATION_MS)
    }

    fun onScrollIdle() {
        scrollingActive = false
        if (!initialized || targetSize <= 0f) return
        if (state == VisibilityState.VISIBLE_ACTIVE || state == VisibilityState.VISIBLE_IDLE_TIMER) {
            scheduleAutoHide()
        }
    }

    fun update(progress: Float, sizeFraction: Float, fromScroll: Boolean) {
        val w = surface.width
        val h = surface.height
        val density = surface.resources.displayMetrics.density
        val nextRtl = surface.layoutDirection == View.LAYOUT_DIRECTION_RTL
        val trackLengthPx = syncGeometry(w, h, density, nextRtl)
        if (trackLengthPx <= 0f) return hide()

        val boundsChanged = bounds.width() != w || bounds.height() != h || isRtl != nextRtl
        isRtl = nextRtl
        if (boundsChanged) setBounds(0, 0, w, h)

        val nextSize = WearScrollIndicatorMath.clampSizeFraction(sizeFraction)
        val nextPos = WearScrollIndicatorMath.quantizePosition(progress, trackLengthPx)

        val wasHidden = !initialized || state == VisibilityState.HIDDEN
        if (wasHidden) {
            cancelValueAnimators()
            initialized = true
            displayedPos = nextPos
            targetPos = nextPos
            displayedSize = nextSize
            targetSize = nextSize
            showForInteraction(pulse = !scrollingActive)
            invalidateSelf()
            return
        }

        var needsDraw = boundsChanged
        if (abs(nextSize - targetSize) > 0.004f) {
            targetSize = nextSize
            animateSizeTo(nextSize)
            needsDraw = true
        }
        if (abs(nextPos - targetPos) > 0.0005f) {
            val jump = abs(nextPos - displayedPos)
            targetPos = nextPos
            if (!scrollingActive && fromScroll && motionEnabled() && surface.isAttachedToWindow && jump > 0.025f) {
                animatePositionTo(nextPos)
            } else {
                posAnimator?.cancel()
                posAnimator = null
                displayedPos = nextPos
            }
            needsDraw = true
        }

        if (fromScroll) {
            showForInteraction(pulse = !scrollingActive)
        }
        if (needsDraw && visibilityAlpha > 0f) {
            invalidateSelf()
        }
    }

    private fun showForInteraction(pulse: Boolean) {
        cancelHideTimer()
        if (pulse) {
            state = VisibilityState.VISIBLE_IDLE_TIMER
            animateAlphaTo(1f, WearScrollIndicatorMath.FADE_IN_DURATION_MS)
            scheduleAutoHide()
        } else {
            state = VisibilityState.VISIBLE_ACTIVE
            animateAlphaTo(1f, WearScrollIndicatorMath.FADE_IN_DURATION_MS)
        }
    }

    private fun scheduleAutoHide() {
        cancelHideTimer()
        state = VisibilityState.VISIBLE_IDLE_TIMER
        if (surface.isAttachedToWindow) {
            surface.postDelayed(autoHideRunnable, WearScrollIndicatorMath.IDLE_HIDE_DELAY_MS)
        }
    }

    private fun beginFadeOut() {
        state = VisibilityState.FADING_OUT
        animateAlphaTo(0f, WearScrollIndicatorMath.FADE_OUT_DURATION_MS) {
            if (state == VisibilityState.FADING_OUT) {
                state = VisibilityState.IDLE_HIDDEN
            }
        }
    }

    private fun animateSizeTo(target: Float) {
        sizeAnimator?.cancel()
        if (!motionEnabled() || !surface.isAttachedToWindow || visibilityAlpha <= 0f) {
            displayedSize = target
            sizeAnimator = null
            return
        }
        val start = displayedSize
        sizeAnimator = ValueAnimator.ofFloat(start, target).apply {
            duration = WearScrollIndicatorMath.VALUE_ANIM_DURATION_MS
            interpolator = decelerate
            addUpdateListener {
                displayedSize = it.animatedValue as Float
                invalidateSelf()
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    if (sizeAnimator === animation) sizeAnimator = null
                }
            })
            start()
        }
    }

    private fun animatePositionTo(target: Float) {
        posAnimator?.cancel()
        val start = displayedPos
        posAnimator = ValueAnimator.ofFloat(start, target).apply {
            duration = WearScrollIndicatorMath.POSITION_SNAP_ANIM_DURATION_MS
            interpolator = decelerate
            addUpdateListener {
                displayedPos = it.animatedValue as Float
                invalidateSelf()
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    if (posAnimator === animation) posAnimator = null
                }
            })
            start()
        }
    }

    private fun animateAlphaTo(target: Float, durationMs: Long, onEnd: (() -> Unit)? = null) {
        cancelAlphaAnimator()
        if (abs(visibilityAlpha - target) <= 0.005f || !motionEnabled() || !surface.isAttachedToWindow) {
            visibilityAlpha = target
            onEnd?.invoke()
            invalidateSelf()
            return
        }
        val start = visibilityAlpha
        alphaAnimator = ValueAnimator.ofFloat(start, target).apply {
            duration = durationMs
            interpolator = decelerate
            addUpdateListener {
                visibilityAlpha = it.animatedValue as Float
                invalidateSelf()
            }
            addListener(object : AnimatorListenerAdapter() {
                private var cancelled = false

                override fun onAnimationCancel(animation: Animator) {
                    cancelled = true
                }

                override fun onAnimationEnd(animation: Animator) {
                    if (alphaAnimator === animation) alphaAnimator = null
                    if (!cancelled) onEnd?.invoke()
                }
            })
            start()
        }
    }

    private fun cancelHideTimer() {
        surface.removeCallbacks(autoHideRunnable)
    }

    private fun cancelValueAnimators() {
        sizeAnimator?.cancel()
        sizeAnimator = null
        posAnimator?.cancel()
        posAnimator = null
    }

    private fun cancelAlphaAnimator() {
        alphaAnimator?.cancel()
        alphaAnimator = null
    }

    final override fun draw(canvas: Canvas) {
        if (!initialized || displayedSize <= 0f || visibilityAlpha <= 0.004f || !source.isShown) return
        drawIndicator(canvas)
    }

    protected fun applyAlpha(color: Int, factor: Float): Int {
        val a = (Color.alpha(color) * factor.coerceIn(0f, 1f)).roundToInt().coerceIn(0, 255)
        return (color and 0x00FFFFFF) or (a shl 24)
    }

    override fun setAlpha(alpha: Int) = Unit
    override fun setColorFilter(colorFilter: ColorFilter?) = Unit
    @Suppress("DEPRECATION")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}

/** 圆表 Wear OS Material 3 (1.7.1) 弧形滚动条：50dp 弦高、2dp 贴边、5dp/6dp 线宽、三段平滑缩点。 */
private class ArcIndicator(surface: View, source: View) : BaseWatchIndicator(surface, source) {
    private val arc = RectF()
    private var geometry: WearScrollIndicatorMath.Geometry? = null

    override fun syncGeometry(widthPx: Int, heightPx: Int, density: Float, rtl: Boolean): Float {
        val next = WearScrollIndicatorMath.computeGeometry(widthPx, heightPx, density) ?: run {
            geometry = null
            return 0f
        }
        if (geometry != next) {
            geometry = next
            strokePaint.strokeWidth = next.strokeWidthPx
            arc.set(
                next.centerX - next.drawRadiusPx,
                next.centerY - next.drawRadiusPx,
                next.centerX + next.drawRadiusPx,
                next.centerY + next.drawRadiusPx,
            )
        }
        return next.arcLengthPx
    }

    override fun drawIndicator(canvas: Canvas) {
        val geo = geometry ?: return
        val layout = WearScrollIndicatorMath.computeLayout(geo, displayedPos, displayedSize, isRtl)
        drawSegment(canvas, geo, layout.topTrack, WearScrollIndicatorMath.COLOR_TRACK)
        drawSegment(canvas, geo, layout.thumb, WearScrollIndicatorMath.COLOR_INDICATOR)
        drawSegment(canvas, geo, layout.bottomTrack, WearScrollIndicatorMath.COLOR_TRACK)
    }

    private fun drawSegment(
        canvas: Canvas,
        geo: WearScrollIndicatorMath.Geometry,
        segment: WearScrollIndicatorMath.Segment,
        baseColor: Int,
    ) {
        when (segment) {
            WearScrollIndicatorMath.Segment.None -> Unit
            is WearScrollIndicatorMath.Segment.Arc -> {
                strokePaint.color = applyAlpha(baseColor, visibilityAlpha)
                canvas.drawArc(arc, segment.startAngleDeg, segment.sweepAngleDeg, false, strokePaint)
            }
            is WearScrollIndicatorMath.Segment.Dot -> {
                val radius = (geo.strokeWidthPx / 2f) * segment.radiusFactor
                if (radius <= 0.1f) return
                val effectiveAlpha = visibilityAlpha * segment.alphaFactor
                if (effectiveAlpha <= 0.004f) return
                dotPaint.color = applyAlpha(baseColor, effectiveAlpha)
                val rad = Math.toRadians(segment.midAngleDeg.toDouble())
                val cx = geo.centerX + geo.drawRadiusPx * cos(rad).toFloat()
                val cy = geo.centerY + geo.drawRadiusPx * sin(rad).toFloat()
                canvas.drawCircle(cx, cy, radius, dotPaint)
            }
        }
    }
}

/** 方表 M3 垂直胶囊滚动条：与圆表同语言（50dp 高度、2dp 贴边、4.5/5dp 线宽、三段平滑缩点与自动淡出）。 */
private class LinearIndicator(surface: View, source: View) : BaseWatchIndicator(surface, source) {
    private var geometry: WearScrollIndicatorMath.LinearGeometry? = null

    override fun syncGeometry(widthPx: Int, heightPx: Int, density: Float, rtl: Boolean): Float {
        val next = WearScrollIndicatorMath.computeLinearGeometry(widthPx, heightPx, density, rtl) ?: run {
            geometry = null
            return 0f
        }
        if (geometry != next) {
            geometry = next
            strokePaint.strokeWidth = next.strokeWidthPx
        }
        return next.trackHeightPx
    }

    override fun drawIndicator(canvas: Canvas) {
        val geo = geometry ?: return
        val layout = WearScrollIndicatorMath.computeLinearLayout(geo, displayedPos, displayedSize)
        drawSegment(canvas, geo, layout.topTrack, WearScrollIndicatorMath.COLOR_TRACK)
        drawSegment(canvas, geo, layout.thumb, WearScrollIndicatorMath.COLOR_INDICATOR)
        drawSegment(canvas, geo, layout.bottomTrack, WearScrollIndicatorMath.COLOR_TRACK)
    }

    private fun drawSegment(
        canvas: Canvas,
        geo: WearScrollIndicatorMath.LinearGeometry,
        segment: WearScrollIndicatorMath.LinearSegment,
        baseColor: Int,
    ) {
        when (segment) {
            WearScrollIndicatorMath.LinearSegment.None -> Unit
            is WearScrollIndicatorMath.LinearSegment.Line -> {
                strokePaint.color = applyAlpha(baseColor, visibilityAlpha)
                canvas.drawLine(geo.centerX, segment.startY, geo.centerX, segment.endY, strokePaint)
            }
            is WearScrollIndicatorMath.LinearSegment.Dot -> {
                val radius = (geo.strokeWidthPx / 2f) * segment.radiusFactor
                if (radius <= 0.1f) return
                val effectiveAlpha = visibilityAlpha * segment.alphaFactor
                if (effectiveAlpha <= 0.004f) return
                dotPaint.color = applyAlpha(baseColor, effectiveAlpha)
                canvas.drawCircle(geo.centerX, segment.centerY, radius, dotPaint)
            }
        }
    }
}
