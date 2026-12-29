// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.ui

import android.text.SpannableString
import android.text.Spanned
import android.text.style.LeadingMarginSpan
import kotlin.math.roundToInt

/** Only style the layout. Every UTF-16 offset must still refer to the original chapter. */
internal object ReaderParagraphs {
    fun marginPx(cells: Int, em: Float, usableWidth: Int): Int =
        (em * cells.coerceIn(0, 2)).roundToInt()
            .coerceIn(0, (usableWidth - (2 * em).roundToInt()).coerceAtLeast(0))

    fun firstBodyStart(text: String, startsParagraph: Boolean, heading: String? = null): Int {
        if (text.isEmpty()) return -1
        val hasHeading = heading != null && heading.isNotEmpty() && text.startsWith(heading) &&
            (text.length == heading.length || text[heading.length] == '\n')
        if (startsParagraph && !hasHeading) return 0
        val next = text.indexOf('\n') + 1
        return if (next in 1 until text.length) next else -1
    }

    fun style(text: String, margin: Int, startsParagraph: Boolean = true, heading: String? = null): CharSequence {
        if (margin <= 0) return text
        val start = firstBodyStart(text, startsParagraph, heading)
        if (start < 0) return text
        // TXT、EPUB 和在线正文在解析时已清理行首空白。一个段落样式可覆盖整个文本窗口。
        return SpannableString(text).apply {
            setSpan(LeadingMarginSpan.Standard(margin, 0), start, length, Spanned.SPAN_PARAGRAPH)
        }
    }
}
