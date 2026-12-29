// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class ReaderParagraphsTest {
    @Test fun firstLineAndContinuationsKeepTheirOriginalOffsets() {
        val text = "续接上一页的段落。\n这是新的一段。"
        assertEquals(0, ReaderParagraphs.firstBodyStart(text, true))
        assertEquals(text.indexOf("这"), ReaderParagraphs.firstBodyStart(text, false))
        assertEquals(-1, ReaderParagraphs.firstBodyStart("接上页", false))
        assertEquals(-1, ReaderParagraphs.firstBodyStart("接上页\n", false))
        assertEquals(1, ReaderParagraphs.firstBodyStart("\n段首", false))
        assertSame(text, ReaderParagraphs.style(text, 0))
        assertEquals(4, ReaderParagraphs.firstBodyStart("🌲。\n新段", false))
    }

    @Test fun importedHeadingDoesNotGetTheParagraphIndent() {
        assertEquals(4, ReaderParagraphs.firstBodyStart("第一章\n正文", true, "第一章"))
        assertEquals(-1, ReaderParagraphs.firstBodyStart("第一章", true, "第一章"))
        assertEquals(0, ReaderParagraphs.firstBodyStart("第一章的风景", true, "第一章"))
    }

    @Test fun indentScalesWithFontAndReservesSpaceForText() {
        assertEquals(54, ReaderParagraphs.marginPx(2, 27f, 290))
        assertEquals(27, ReaderParagraphs.marginPx(1, 27f, 290))
        assertEquals(0, ReaderParagraphs.marginPx(0, 27f, 290))
        assertEquals(10, ReaderParagraphs.marginPx(2, 30f, 70))
        assertEquals(0, ReaderParagraphs.marginPx(2, 30f, 22))
    }
}
