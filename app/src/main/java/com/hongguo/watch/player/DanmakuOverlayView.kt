// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.player

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.util.AttributeSet
import android.util.LruCache
import android.view.View
import com.hongguo.watch.ui.CommentEmoji
import kotlin.math.roundToInt

/**
 * 超轻量 Canvas 弹幕层：不可点击，不抢手势。
 * 只绘制已入场的条目，无在屏条目及到期弹幕时不请求重绘。
 * 表情走 [CommentEmoji] 官方贴图（边长随 textSize）；缺图剥掉 `[xx]`，不裸露占位。
 */
class DanmakuOverlayView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        // DEFAULT 便于系统 ColorEmoji 替补；过粗的 faux-bold 在部分 SoC 上会吃掉表情色字
        typeface = Typeface.DEFAULT_BOLD
        style = Paint.Style.FILL
    }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.BLACK
        typeface = Typeface.DEFAULT_BOLD
        style = Paint.Style.STROKE
        strokeWidth = 2.5f * resources.displayMetrics.density
        strokeJoin = Paint.Join.ROUND
    }
    private val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)

    private var scheduled: List<ScheduledDanmaku> = emptyList()
    private val frames = DanmakuFrames()
    val gapPx = (8 * resources.displayMetrics.density).roundToInt()
    private var clockPositionMs: Long = 0L
    private var region = DanmakuRegion(0, 0)
    private var laneCount = 0
    private var textHeightPx = 0
    private var lineHeightPx = 0
    private var opacity = 0.85f
    private var drawing = true
    private var topControlsEnd = 0
    private var bottomControlsStart = Int.MAX_VALUE
    private val stickerRect = RectF()
    private val runCache = LruCache<ScheduledDanmaku, List<CommentEmoji.CanvasRun>>(32)

    init {
        isClickable = false
        isFocusable = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    /**
     * 弹幕字号与透明度。官方贴图边长跟 Paint.textSize（[CommentEmoji.sizePx]）；
     * 无贴图时的 Unicode 回退与 CJK 共用同一 textSize。
     */
    fun setStyle(textSizePx: Float, opacity: Float) {
        val size = textSizePx.coerceIn(10f, 48f)
        val sizeChanged = textPaint.textSize != size
        textPaint.textSize = size
        strokePaint.textSize = size
        this.opacity = opacity.coerceIn(0.3f, 1f)
        val alpha = (255 * this.opacity).roundToInt().coerceIn(0, 255)
        textPaint.alpha = alpha
        strokePaint.alpha = alpha
        textHeightPx = (size * 1.15f).roundToInt().coerceAtLeast(1)
        lineHeightPx = (size * 1.35f).roundToInt().coerceAtLeast(textHeightPx)
        if (sizeChanged) {
            // Pending widths were measured with the old size. In-flight text keeps its
            // original paint size and measured runs through the last pixel of its exit.
            scheduled = emptyList()
        }
        invalidate()
    }

    fun setRegion(region: DanmakuRegion, lanes: Int): Boolean {
        val clampedLanes = lanes.coerceAtLeast(0)
        if (this.region == region && this.laneCount == clampedLanes) return false
        this.region = region
        this.laneCount = clampedLanes
        invalidate()
        return true
    }

    fun currentScheduled(): List<ScheduledDanmaku> = scheduled

    /** 控件显隐只改变被遮挡轨道的透明度，不重排、不暂停。 */
    fun setControlBounds(topEnd: Int, bottomStart: Int) {
        if (topControlsEnd == topEnd && bottomControlsStart == bottomStart) return
        topControlsEnd = topEnd
        bottomControlsStart = bottomStart
        invalidate()
    }

    fun setScheduled(items: List<ScheduledDanmaku>) {
        scheduled = items
        frames.retainSources(items)
        invalidate()
    }

    fun clearSchedule() {
        scheduled = emptyList()
        frames.reset()
        runCache.evictAll()
        invalidate()
    }

    fun seekTo(timeMs: Long) {
        clockPositionMs = timeMs
        frames.reset(timeMs)
        invalidate()
    }

    /**
     * 推进弹幕时钟；仅当存在在屏弹幕或到期弹幕时触发 [invalidate] 并返回 `true`。
     * 返回 `false` 时调用方可暂停 Choreographer，按 [msUntilNextEntry] 定时唤醒，避免无弹幕时 60Hz 空转。
     */
    fun setClockPosition(timeMs: Long): Boolean {
        clockPositionMs = timeMs
        if (!drawing || laneCount <= 0 || region.heightPx <= 0 || width <= 0) return false
        val needs = frames.needsFrame(scheduled, timeMs)
        if (needs) invalidate()
        return needs
    }

    fun needsFrameAt(timeMs: Long): Boolean {
        if (!drawing || laneCount <= 0 || region.heightPx <= 0 || width <= 0) return false
        return frames.needsFrame(scheduled, timeMs)
    }

    /** 距下一条待入场弹幕的媒体时间差（ms）；无后续弹幕返回 null，已到期返回 0。 */
    fun msUntilNextEntry(timeMs: Long): Long? {
        if (!drawing || laneCount <= 0 || region.heightPx <= 0 || width <= 0) return null
        val nextStart = frames.nextEntryTimeMs(scheduled, timeMs) ?: return null
        return (nextStart - timeMs).coerceAtLeast(0L)
    }

    fun setDrawingEnabled(enabled: Boolean) {
        if (drawing == enabled) return
        drawing = enabled
        // 评论面板关闭时只放行此后到期的弹幕。
        frames.reset(clockPositionMs)
        invalidate()
    }

    fun measureTextWidth(text: String): Float =
        CommentEmoji.measureCanvasWidth(textPaint, CommentEmoji.canvasRuns(context, text, textPaint.textSize))

    /** 生成可安全在后台线程执行的量测闭包，避免主线程重复排布或同步解码贴图。 */
    fun createMeasureSnapshot(): (String) -> Float {
        val paintCopy = Paint(textPaint)
        val appCtx = context.applicationContext
        val sizePx = paintCopy.textSize
        val localCache = HashMap<String, Float>()
        return { text ->
            localCache.getOrPut(text) {
                val runs = CommentEmoji.canvasRuns(appCtx, text, sizePx)
                CommentEmoji.measureCanvasWidth(paintCopy, runs)
            }
        }
    }

    fun textHeightPx(): Int = textHeightPx.coerceAtLeast(1)

    fun lineHeightPx(): Int = lineHeightPx.coerceAtLeast(textHeightPx())

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (!drawing || laneCount <= 0 || region.heightPx <= 0) return
        val w = width
        if (w <= 0) return
        val size = textPaint.textSize
        val normalAlpha = textPaint.alpha
        val visible = frames.frameAt(scheduled, clockPositionMs, laneCount, w, gapPx, size)
        for (i in visible.indices) {
            val item = visible[i]
            if (textPaint.textSize != item.entryTextSizePx) {
                textPaint.textSize = item.entryTextSizePx
                strokePaint.textSize = item.entryTextSizePx
            }
            val x = item.xAt(frames.motionMs, w)
            val y = region.topPx + item.lane * lineHeightPx() + textHeightPx()
            val behindControls = y - item.entryTextSizePx < topControlsEnd ||
                y + item.entryTextSizePx * 0.25f > bottomControlsStart
            val alpha = if (behindControls) normalAlpha / 5 else normalAlpha
            if (textPaint.alpha != alpha) {
                textPaint.alpha = alpha
                strokePaint.alpha = alpha
            }
            val runs = runsFor(item)
            if (runs.isNotEmpty()) {
                CommentEmoji.drawCanvas(
                    canvas = canvas,
                    x = x,
                    baselineY = y.toFloat(),
                    textPaint = textPaint,
                    strokePaint = strokePaint,
                    runs = runs,
                    bitmapPaint = bitmapPaint,
                    scratchRect = stickerRect,
                )
            }
        }
        if (textPaint.textSize != size) {
            textPaint.textSize = size
            strokePaint.textSize = size
        }
        if (textPaint.alpha != normalAlpha) {
            textPaint.alpha = normalAlpha
            strokePaint.alpha = normalAlpha
        }
    }

    private fun runsFor(item: ScheduledDanmaku): List<CommentEmoji.CanvasRun> {
        runCache.get(item)?.let { return it }
        val runs = CommentEmoji.canvasRuns(context, item.text, item.entryTextSizePx)
        runCache.put(item, runs)
        return runs
    }
}
