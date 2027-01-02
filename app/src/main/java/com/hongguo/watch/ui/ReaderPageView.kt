// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.text.Layout
import android.text.SpannableString
import android.text.Spanned
import android.text.StaticLayout
import android.text.TextPaint
import android.text.style.LineHeightSpan
import android.util.AttributeSet
import android.view.View
import com.hongguo.watch.data.reader.BookShelf
import com.hongguo.watch.data.reader.LocalBook
import kotlin.math.roundToInt

internal data class PageSpec(
    val width: Int,
    val height: Int,
    val top: Int,
    val bottom: Int,
    val minSide: Int,
    val radius: Int,
    val textSize: Float,
    val gap: Int,
    val color: Int,
    val indentCells: Int = 2,
    val typeface: Typeface? = null,
    val mode: ReaderLayoutMode = ReaderLayoutMode.PAGE,
    val corners: ReaderCorners? = null,
) {
    fun textPaint() = TextPaint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
        textSize = this@PageSpec.textSize
        color = this@PageSpec.color
        typeface = this@PageSpec.typeface
    }

    private val glyphPadding = (textSize * .35f).roundToInt()

    /** 方屏极简滚动保留原来的整章行宽和行距补偿。 */
    fun scrollGap(fontHeight: Int): Int {
        if (mode != ReaderLayoutMode.FULL_SCREEN_SCROLL || fontHeight <= 0) return gap
        val space = height - top - bottom + gap
        val step = fontHeight + gap
        val intervals = space / step - 1
        if (intervals < 1) return gap
        return gap + minOf(space % step / intervals, (textSize * .1f).roundToInt())
    }

    fun inset(y: Int, lower: Int): Int {
        val edge = minOf(y, height - lower)
        return maxOf(minSide, WatchDisplayGeometry.cornerSideInset(radius, edge) + glyphPadding)
            .coerceAtMost(width * 3 / 8)
    }

    data class ScrollInsets(val side: Int, val top: Int, val bottom: Int)

    fun scrollInsets(minPadding: Int): ScrollInsets {
        if (mode == ReaderLayoutMode.FULL_SCREEN_SCROLL) return ScrollInsets(minSide, top, bottom)
        // 滚动整章只有一个行宽。圆角最多占每侧 1/4 半径（圆屏保留约 75% 宽度），
        // 再按圆弧反求首尾行的位置。已有的标题、底栏和用户边距无需重复留白。
        // 字号只影响正文的最小留白。圆角处另留约 2dp，避免放大字体时上下也跟着缩窄。
        val clearance = minPadding / 2
        val arc = WatchDisplayGeometry.cornerSideInset(radius, minOf(top, bottom))
        val cornerSide = minOf(arc + clearance, (radius + 3) / 4)
        val side = maxOf(minSide, minPadding, glyphPadding, cornerSide).coerceAtMost(width * 3 / 8)
        val vertical = WatchDisplayGeometry.cornerSideInset(radius, side - clearance)
        return ScrollInsets(side, maxOf(top, vertical), maxOf(bottom, vertical))
    }
}

internal data class PrintedPage(val start: Int, val end: Int, val layout: StaticLayout, val y: Int, val clip: Int)

/** One small text window per page. Android does line breaking and bidi shaping off the main thread. */
internal class BookTypesetter(
    private val shelf: BookShelf,
    val book: LocalBook,
    val spec: PageSpec,
    private val webText: String? = null,
) {
    private val prototype = spec.textPaint()
    private val metrics = prototype.fontMetricsInt
    private val fontHeight = (metrics.descent - metrics.ascent).coerceAtLeast(1)
    private val geometry = if (spec.mode == ReaderLayoutMode.WATCH_PAGE) ReaderPageGeometry(spec, fontHeight) else null
    private val step = fontHeight + spec.gap
    private val available = (spec.height - (geometry?.top ?: spec.top) - (geometry?.bottom ?: spec.bottom))
        .coerceAtLeast(fontHeight)
    private val lines = geometry?.lines ?: ((available + spec.gap) / step).coerceAtLeast(1)
    private val top = geometry?.top ?: (spec.top + ((available - (lines * step - spec.gap)) / 2).coerceAtLeast(0))
    private val left = geometry?.left ?: IntArray(lines + 1) {
        val line = top + it * step
        spec.inset(line, line + fontHeight)
    }
    private val right = geometry?.right ?: left
    // 调整行间空白，保留字形、基线和原文中的字符偏移。整页仍只绘制一次。
    private val rowSpacing = geometry?.let { rows ->
        LineHeightSpan { _, _, _, _, y, current ->
            val extra = rows.spacingAfter(y)
            // Android 会在同一段内复用上一行的度量，行距必须从原始字体度量重新计算。
            current.top = metrics.top
            current.ascent = metrics.ascent
            current.descent = metrics.descent + extra
            current.bottom = metrics.bottom + extra
        }
    }
    private val margin = ReaderParagraphs.marginPx(
        spec.indentCells, spec.textSize, spec.width - (0 until lines).maxOf { left[it] + right[it] },
    )

    fun forward(offset: Int, until: Int = book.length): PrintedPage {
        val at = offset.coerceIn(0, book.length - 1)
        val index = book.chapterAt(at)
        val chapter = book.chapters[index]
        // Include the previous character in the same disk read to distinguish a page cut from a real newline.
        val start = maxOf(chapter.start, at - 1)
        val limit = minOf(book.chapterEnd(index), start + BookShelf.MAX_WINDOW, until)
        val raw = (webText?.substring(start, limit) ?: shelf.read(book, start, limit)).dropLastWhile { it.isHighSurrogate() }
        val from = if (at == start || raw.first().isHighSurrogate()) 0 else 1
        return layout(raw, start, from, index)
    }

    /** After a cold start, find a page that ends exactly at the saved character, even after reflow. */
    fun before(offset: Int): PrintedPage {
        val index = book.chapterAt(offset - 1)
        val chapter = book.chapters[index]
        val windowStart = maxOf(chapter.start, offset - BookShelf.MAX_WINDOW)
        val raw = webText?.substring(windowStart, offset) ?: shelf.read(book, windowStart, offset)
        var lo = if (raw.first().isLowSurrogate()) 1 else 0
        var hi = raw.lastIndex
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            val from = if (mid > 0 && raw[mid].isLowSurrogate()) mid - 1 else mid
            val trial = layout(raw, windowStart, from, index)
            if (trial.end == offset) hi = mid else lo = mid + 1
        }
        if (lo > 0 && raw[lo].isLowSurrogate()) lo--
        return layout(raw, windowStart, lo, index)
    }

    private fun layout(raw: String, start: Int, from: Int, chapterIndex: Int): PrintedPage {
        val at = start + from
        val chapter = book.chapters[chapterIndex]
        val startsParagraph = at == chapter.start || (from > 0 && raw[from - 1] == '\n')
        val heading = chapter.name.takeIf { webText == null && at == chapter.start }
        val body = ReaderParagraphs.style(raw.substring(from), margin, startsParagraph, heading)
        val text = if (rowSpacing == null) body else SpannableString.valueOf(body).apply {
            setSpan(rowSpacing, 0, length, Spanned.SPAN_PARAGRAPH)
        }
        val layout = StaticLayout.Builder.obtain(text, 0, text.length, TextPaint(prototype), spec.width)
            .setAlignment(Layout.Alignment.ALIGN_NORMAL)
            .setHyphenationFrequency(Layout.HYPHENATION_FREQUENCY_NONE)
            .setIncludePad(false)
            .setLineSpacing(if (rowSpacing == null) spec.gap.toFloat() else 0f, 1f)
            .setIndents(left, right)
            .setMaxLines(lines + 1)
            .build()
        var count = minOf(lines, layout.lineCount)
        while (count > 1 && layout.getLineBaseline(count - 1) + metrics.descent > available) count--
        val end = layout.getLineEnd(count - 1)
        check(end in 1..text.length)
        return PrintedPage(at, at + end, layout, top, minOf(available, layout.getLineBottom(count - 1)))
    }
}

internal class ReaderPageView(context: Context, attrs: AttributeSet) : View(context, attrs) {
    var page: PrintedPage? = null
        set(value) {
            field = value
            contentDescription = value?.let { it.layout.text.subSequence(0, it.end - it.start).toString() }
            invalidate()
        }
    override fun onDraw(canvas: Canvas) {
        val printed = page ?: return
        val saved = canvas.save()
        canvas.translate(0f, printed.y.toFloat())
        canvas.clipRect(0, 0, width, printed.clip)
        printed.layout.draw(canvas)
        canvas.restoreToCount(saved)
    }
}
