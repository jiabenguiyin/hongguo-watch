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
 * 仅绘制当前时间窗内可见条目；无在屏条目时零 invalidate()；绘图路径零内存分配。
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
    /** 去除迟到抑制项后的当前可绘列表，避免 onDraw() 每帧拼字符串查表。 */
    private var renderList: List<ScheduledDanmaku> = emptyList()
    private var clockPositionMs: Long = 0L
    private var region = DanmakuRegion(0, 0)
    private var laneCount = 0
    private var textHeightPx = 0
    private var lineHeightPx = 0
    private var opacity = 0.85f
    private var drawing = true
    private var hadVisibleLastFrame = false
    private val stickerRect = RectF()
    private val runCache = LruCache<String, List<CommentEmoji.CanvasRun>>(96)
    /** 迟到条目抑制表：新拉到的批次里已经显著晚于当前播放进度的弹幕不半路凭空冒出。 */
    private val suppressedLateKeys = HashSet<String>()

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
            runCache.evictAll()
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

    fun setScheduled(items: List<ScheduledDanmaku>, suppressLatePopIn: Boolean = true) {
        if (items.isEmpty()) {
            scheduled = emptyList()
            renderList = emptyList()
            suppressedLateKeys.clear()
            if (hadVisibleLastFrame) {
                hadVisibleLastFrame = false
                invalidate()
            }
            return
        }
        if (suppressLatePopIn) {
            val prevKeys = HashSet<String>(scheduled.size * 2)
            for (item in scheduled) {
                prevKeys.add(itemKey(item))
            }
            val lateCutoff = clockPositionMs - LATE_POP_IN_GRACE_MS
            if (lateCutoff > 0L) {
                for (item in items) {
                    val key = itemKey(item)
                    if (item.startMs < lateCutoff && key !in prevKeys) {
                        suppressedLateKeys.add(key)
                    }
                }
            }
        }
        scheduled = items
        rebuildRenderList()
        invalidate()
    }

    fun setClockPosition(timeMs: Long) {
        // 往回拖进度或重新播时清空迟到抑制表，确保回看能正常从右侧入场。
        if (timeMs + SEEK_BACK_RESET_MS < clockPositionMs && suppressedLateKeys.isNotEmpty()) {
            suppressedLateKeys.clear()
            rebuildRenderList()
        }
        clockPositionMs = timeMs
        if (!drawing || laneCount <= 0 || region.heightPx <= 0 || width <= 0) return
        val hasVisible = hasVisibleItemsAt(timeMs)
        if (hasVisible || hadVisibleLastFrame) {
            invalidate()
        }
    }

    fun setDrawingEnabled(enabled: Boolean) {
        if (drawing == enabled) return
        drawing = enabled
        // 仅暂停/恢复绘制（例如打开评论 sheet），不销毁已排好的 scheduled。
        invalidate()
    }

    fun measureTextWidth(text: String): Float =
        CommentEmoji.measureCanvasWidth(textPaint, runsFor(text))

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
        if (!drawing || renderList.isEmpty() || laneCount <= 0 || region.heightPx <= 0) {
            hadVisibleLastFrame = false
            return
        }
        val w = width
        if (w <= 0) {
            hadVisibleLastFrame = false
            return
        }
        val time = clockPositionMs
        var drawn = 0
        // 从可能仍在屏上的条目扫起：start 不晚于 now，且 end 晚于 now
        val startIndex = DanmakuLayout.firstStartingAfter(renderList, time - LOOKBACK_WINDOW_MS)
            .coerceIn(0, renderList.size)
        for (i in startIndex until renderList.size) {
            if (drawn >= DanmakuLayout.MAX_ON_SCREEN) break
            val item = renderList[i]
            if (item.startMs > time) break
            if (item.endMs <= time) continue
            if (item.lane !in 0 until laneCount) continue
            val x = item.xAt(time, w)
            if (x + item.widthPx < 0f || x > w) continue
            val y = region.topPx + item.lane * lineHeightPx() + textHeightPx()
            val runs = runsFor(item.text)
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
            drawn++
        }
        hadVisibleLastFrame = drawn > 0
    }

    private fun rebuildRenderList() {
        renderList = if (suppressedLateKeys.isEmpty()) {
            scheduled
        } else {
            scheduled.filter { itemKey(it) !in suppressedLateKeys }
        }
    }

    private fun hasVisibleItemsAt(time: Long): Boolean {
        if (renderList.isEmpty()) return false
        val startIndex = DanmakuLayout.firstStartingAfter(renderList, time - LOOKBACK_WINDOW_MS)
            .coerceIn(0, renderList.size)
        for (i in startIndex until renderList.size) {
            val item = renderList[i]
            if (item.startMs > time) break
            if (item.endMs > time && item.lane in 0 until laneCount) return true
        }
        return false
    }

    private fun runsFor(text: String): List<CommentEmoji.CanvasRun> {
        runCache.get(text)?.let { return it }
        val runs = CommentEmoji.canvasRuns(context, text, textPaint.textSize)
        runCache.put(text, runs)
        return runs
    }

    private fun itemKey(item: ScheduledDanmaku): String = "${item.startMs}:${item.text}"

    companion object {
        /** 超过此宽限才到达的新批次弹幕不半路凭空刷出（ms）。 */
        private const val LATE_POP_IN_GRACE_MS = 150L
        private const val SEEK_BACK_RESET_MS = 1_500L
        /** 兼容慢速弹幕叠加高倍速（如 10s × 2x = 20s，留足裕量至 45s）。 */
        private const val LOOKBACK_WINDOW_MS = 45_000L
    }
}
