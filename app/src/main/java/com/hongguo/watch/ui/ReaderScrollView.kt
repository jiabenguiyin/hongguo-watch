// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.Typeface
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.util.AttributeSet
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.widget.OverScroller
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * 在线小说「上下滚动」阅读视图：整章只排一次版，手指/表冠/自动阅读都只是改变滚动位置。
 * 章首继续下拉回上一章、章尾继续上滑进下一章，不再逐页点翻。
 */
internal class ReaderScrollView(context: Context, attrs: AttributeSet) : View(context, attrs) {
    private val scroller = OverScroller(context)
    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    private val minFling = ViewConfiguration.get(context).scaledMinimumFlingVelocity
    private val maxFling = ViewConfiguration.get(context).scaledMaximumFlingVelocity
    private val density = resources.displayMetrics.density
    private val hintPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER }

    private var layout: StaticLayout? = null
    private var clipTop = 0
    private var clipBottom = 0
    private var firstScreenBottom = 0
    private var lastScreenTop = 0
    private var side = 0
    private var topHint: String? = null
    private var bottomHint: String? = null
    private var scrollPos = 0f
    private var lastLine = -1
    private var lastAtEnd = false
    private var tracker: VelocityTracker? = null
    private var downX = 0f
    private var downY = 0f
    private var lastY = 0f
    private var dragging = false
    private var active = false
    private var longPressed = false
    private val longPressTimeout = ViewConfiguration.getLongPressTimeout().toLong()
    private val longPressRunnable = Runnable {
        if (active && !dragging) {
            longPressed = true
            active = false
            parent?.requestDisallowInterceptTouchEvent(false)
            performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            onMenu?.invoke()
        }
    }

    /** 点击屏幕任意处均向下翻一屏（长按或点底部开菜单）。 */
    var fullScreenTap: Boolean = false

    /** (字符偏移, 本章百分比) —— 仅在所在行改变或进出章末时回调。 */
    var onScrolled: ((Int, Int) -> Unit)? = null
    /** -1：已拉到章首继续下拉；1：已到章尾继续上滑 / 点右侧。 */
    var onEdge: ((Int) -> Unit)? = null
    var onMenu: (() -> Unit)? = null
    var onTouchDown: (() -> Unit)? = null
    var onTouchUp: (() -> Unit)? = null

    val viewport: Int get() = (clipBottom - clipTop).coerceAtLeast(1)
    val textLength: Int get() = layout?.text?.length ?: 0
    val currentLayout: StaticLayout? get() = layout

    private val maxScroll: Float
        get() {
            val l = layout ?: return 0f
            val extra = if (bottomHint != null) dp(44) else 0f
            return max(0f, l.height + extra - viewport)
        }

    private fun dp(v: Int) = v * density

    fun setContent(
        text: String,
        spec: PageSpec,
        hintColor: Int,
        topHint: String?,
        bottomHint: String?,
    ) {
        val insets = spec.scrollInsets(dp(4).roundToInt())
        val paint = spec.textPaint()
        val gap = spec.scrollGap(paint.fontMetricsInt.let { it.descent - it.ascent })
        val columnWidth = (spec.width - 2 * insets.side).coerceAtLeast(1)
        // 从翻页切换过来时视图刚变为可见，尚未完成测量。用排版尺寸计算滚动范围。
        clipTop = insets.top
        clipBottom = spec.height - insets.bottom
        side = insets.side
        this.topHint = topHint
        this.bottomHint = bottomHint
        hintPaint.color = hintColor
        hintPaint.textSize = paint.textSize * .78f
        hintPaint.typeface = Typeface.DEFAULT
        val body = ReaderParagraphs.style(text, ReaderParagraphs.marginPx(spec.indentCells, paint.textSize, columnWidth))
        val chapter = StaticLayout.Builder.obtain(body, 0, body.length, paint, columnWidth)
            .setAlignment(Layout.Alignment.ALIGN_NORMAL)
            .setHyphenationFrequency(Layout.HYPHENATION_FREQUENCY_NONE)
            .setIncludePad(false)
            .setLineSpacing(gap.toFloat(), 1f)
            .build()
        layout = chapter
        // 只在排版时检查首屏下沿、末屏上沿。滑动途中仍可停在任意像素。
        firstScreenBottom = clipBottom
        lastScreenTop = clipTop
        val end = maxScroll.roundToInt()
        if (end > 0) {
            chapter.cutLine(text, viewport)?.let { line ->
                if (line > 0) firstScreenBottom = clipTop + chapter.getLineTop(line)
            }
            chapter.cutLine(text, end)?.let { line ->
                if (line < chapter.lineCount - 1) lastScreenTop = clipTop + chapter.getLineBottom(line) - end
            }
        }
        scroller.forceFinished(true)
        scrollPos = 0f
        lastLine = -1
        invalidate()
    }

    /** 边界穿过行距时整行仍然可见，只在切到实际字形时避让。 */
    private fun StaticLayout.cutLine(source: String, y: Int): Int? {
        if (y <= 0 || y >= height) return null
        val line = getLineForVertical(y)
        val ink = Rect()
        paint.getTextBounds(source, getLineStart(line), getLineVisibleEnd(line), ink)
        val relative = y - getLineBaseline(line)
        return line.takeIf { relative > ink.top && relative < ink.bottom }
    }

    fun clear() {
        removeCallbacks(longPressRunnable)
        scroller.forceFinished(true)
        layout = null
        lastLine = -1
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(longPressRunnable)
        super.onDetachedFromWindow()
    }

    /** 滚动可停在半行，重新排版时按新行高还原被裁掉的比例。 */
    fun firstLineFraction(): Float {
        val l = layout ?: return 0f
        val y = scrollPos.coerceIn(0f, maxScroll)
        val line = l.getLineForVertical(y.toInt())
        val top = l.getLineTop(line)
        return ((y - top) / (l.getLineBottom(line) - top).coerceAtLeast(1)).coerceIn(0f, .999f)
    }

    fun scrollToOffset(offset: Int, lineFraction: Float = 0f) {
        val l = layout ?: return
        scroller.forceFinished(true)
        scrollPos = if (offset >= l.text.length) maxScroll else {
            val line = l.getLineForOffset(offset.coerceAtLeast(0))
            val top = l.getLineTop(line)
            min(top + (l.getLineBottom(line) - top) * lineFraction, maxScroll)
        }
        lastLine = -1
        // 换字体后原字符可能落到新行中间。保留该锚点，直到实际滚到另一行。
        notifyScrolled(offset.takeIf { it in 0 until l.text.length })
        invalidate()
    }

    /** 自动阅读 / 表冠：平移 [dy] 像素（不越界）。返回 true 表示已经到章尾。 */
    fun scrollByPx(dy: Float): Boolean {
        if (layout == null) return false
        scroller.forceFinished(true)
        scrollPos = (scrollPos + dy).coerceIn(0f, maxScroll)
        notifyScrolled()
        invalidate()
        return scrollPos >= maxScroll - 0.5f
    }

    val atEnd: Boolean get() = layout != null && scrollPos >= maxScroll - 1f
    val atStart: Boolean get() = scrollPos <= 1f

    /** 平滑滚动约 [fraction] 屏；已在边界则返回 false。 */
    fun smoothPage(direction: Int, fraction: Float = .82f): Boolean {
        if (layout == null) return false
        val target = (scrollPos + direction * viewport * fraction).coerceIn(0f, maxScroll)
        if (abs(target - scrollPos) < 1f) return false
        scroller.forceFinished(true)
        scroller.startScroll(0, scrollPos.toInt(), 0, (target - scrollPos).toInt(), 260)
        postInvalidateOnAnimation()
        return true
    }

    override fun computeScroll() {
        if (scroller.computeScrollOffset()) {
            scrollPos = scroller.currY.toFloat()
            notifyScrolled()
            postInvalidateOnAnimation()
        }
    }

    private fun notifyScrolled(anchor: Int? = null) {
        val l = layout ?: return
        val y = scrollPos.coerceIn(0f, max(0f, l.height.toFloat())).toInt()
        val line = l.getLineForVertical(y)
        val end = atEnd
        if (line == lastLine && lastAtEnd == end) return
        lastLine = line
        lastAtEnd = end
        val offset = anchor ?: l.getLineStart(line)
        onScrolled?.invoke(offset, readerScrollPercent(offset, l.text.length, end))
    }

    override fun onDraw(canvas: Canvas) {
        val l = layout ?: return
        val saved = canvas.save()
        val top = if (abs(scrollPos - maxScroll) < 1f) lastScreenTop else clipTop
        val bottom = if (abs(scrollPos) < 1f) firstScreenBottom else clipBottom
        canvas.clipRect(0, top, width, bottom)
        canvas.translate(side.toFloat(), clipTop - scrollPos)
        l.draw(canvas)
        val cx = l.width / 2f
        topHint?.let { canvas.drawText(it, cx, -dp(16), hintPaint) }
        bottomHint?.let { canvas.drawText(it, cx, l.height + dp(26), hintPaint) }
        canvas.restoreToCount(saved)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (layout == null) return true
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                removeCallbacks(longPressRunnable)
                scroller.forceFinished(true)
                tracker?.recycle()
                tracker = VelocityTracker.obtain()
                downX = event.x
                downY = event.y
                lastY = event.y
                dragging = false
                longPressed = false
                active = true
                parent?.requestDisallowInterceptTouchEvent(true)
                onTouchDown?.invoke()
                postDelayed(longPressRunnable, longPressTimeout)
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                removeCallbacks(longPressRunnable)
            }
            MotionEvent.ACTION_MOVE -> if (active) {
                tracker?.addMovement(event)
                if (abs(event.x - downX) > slop || abs(event.y - downY) > slop) {
                    removeCallbacks(longPressRunnable)
                }
                if (!dragging && abs(event.y - downY) > slop) dragging = true
                if (dragging) {
                    val dy = lastY - event.y
                    val over = scrollPos < 0f || scrollPos > maxScroll
                    val outward = (scrollPos <= 0f && dy < 0f) || (scrollPos >= maxScroll && dy > 0f)
                    scrollPos += if (over || outward) dy * .42f else dy
                    scrollPos = scrollPos.coerceIn(-dp(96), maxScroll + dp(96))
                    notifyScrolled()
                    invalidate()
                }
                lastY = event.y
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                removeCallbacks(longPressRunnable)
                if (active) {
                    active = false
                    parent?.requestDisallowInterceptTouchEvent(false)
                    val cancelled = event.actionMasked == MotionEvent.ACTION_CANCEL
                    tracker?.addMovement(event)
                    tracker?.computeCurrentVelocity(1000, maxFling.toFloat())
                    val vy = tracker?.yVelocity ?: 0f
                    tracker?.recycle()
                    tracker = null
                    onTouchUp?.invoke()
                    if (!dragging) {
                        if (!cancelled && !longPressed) tap(downX)
                    } else if (scrollPos < -dp(56) && !cancelled) {
                        settle()
                        onEdge?.invoke(-1)
                    } else if (scrollPos > maxScroll + dp(56) && !cancelled) {
                        settle()
                        onEdge?.invoke(1)
                    } else if (scrollPos < 0f || scrollPos > maxScroll) {
                        settle()
                    } else if (!cancelled && abs(vy) > minFling) {
                        scroller.fling(0, scrollPos.toInt(), 0, -vy.toInt(), 0, 0, 0, maxScroll.toInt())
                        postInvalidateOnAnimation()
                    }
                    dragging = false
                } else if (longPressed) {
                    longPressed = false
                    tracker?.recycle()
                    tracker = null
                    onTouchUp?.invoke()
                }
            }
        }
        return true
    }

    private fun settle() {
        scroller.forceFinished(true)
        scroller.springBack(0, scrollPos.toInt(), 0, 0, 0, maxScroll.toInt())
        postInvalidateOnAnimation()
    }

    private fun tap(x: Float) {
        if (fullScreenTap) {
            if (!smoothPage(1)) onEdge?.invoke(1)
            return
        }
        when {
            x < width * .32f -> if (!smoothPage(-1)) onEdge?.invoke(-1)
            x > width * .68f -> if (!smoothPage(1)) onEdge?.invoke(1)
            else -> onMenu?.invoke()
        }
    }

    override fun performClick(): Boolean = super.performClick()
}
