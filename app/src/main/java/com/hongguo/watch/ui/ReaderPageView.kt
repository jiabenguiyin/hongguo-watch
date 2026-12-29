// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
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
) {
    fun inset(y: Int, lower: Int): Int {
        val edge = minOf(y, height - lower)
        return maxOf(minSide, WatchDisplayGeometry.cornerSideInset(radius, edge) +
            (textSize * .35f).roundToInt()).coerceAtMost(width * 3 / 8)
    }
}

internal data class PrintedPage(val start: Int, val end: Int, val layout: StaticLayout, val y: Int, val clip: Int)

/** One small text window per page. Android does line breaking and bidi shaping off the main thread. */
internal class BookTypesetter(
    private val shelf: BookShelf,
    val book: LocalBook,
    val spec: PageSpec,
    private val webText: String? = null,
    webFont: android.graphics.Typeface? = null,
) {
    private val prototype = TextPaint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
        textSize = spec.textSize
        color = spec.color
        if (webFont != null) typeface = webFont
    }
    private val fontHeight = prototype.fontMetricsInt.let { it.descent - it.ascent }.coerceAtLeast(1)
    private val step = fontHeight + spec.gap
    private val available = (spec.height - spec.top - spec.bottom).coerceAtLeast(fontHeight)
    private val lines = ((available + spec.gap) / step).coerceAtLeast(1)
    private val top = spec.top + ((available - (lines * step - spec.gap)) / 2).coerceAtLeast(0)
    private val indents = IntArray(lines + 1) {
        val line = top + it * step
        spec.inset(line, line + fontHeight)
    }

    private val margin = ReaderParagraphs.marginPx(
        spec.indentCells, spec.textSize, spec.width - 2 * (indents.take(lines).maxOrNull() ?: spec.minSide),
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
        val text = ReaderParagraphs.style(raw.substring(from), margin, startsParagraph, heading)
        val layout = StaticLayout.Builder.obtain(text, 0, text.length, TextPaint(prototype), spec.width)
            .setAlignment(Layout.Alignment.ALIGN_NORMAL)
            .setHyphenationFrequency(Layout.HYPHENATION_FREQUENCY_NONE)
            .setIncludePad(false)
            .setLineSpacing(spec.gap.toFloat(), 1f)
            .setIndents(indents, indents)
            .setMaxLines(lines + 1)
            .build()
        var count = minOf(lines, layout.lineCount)
        while (count > 1 && layout.getLineBaseline(count - 1) + prototype.fontMetricsInt.descent > available) count--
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
