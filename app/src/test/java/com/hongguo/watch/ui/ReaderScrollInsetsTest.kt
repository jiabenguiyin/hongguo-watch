// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ReaderScrollInsetsTest {
    private val rect = PageSpec(
        width = 412, height = 502, top = 4, bottom = 4, minSide = 22,
        radius = WatchDisplayGeometry.rectangularRadius(412, 0), textSize = 25f, gap = 12, color = 0,
    )

    @Test fun onlyActiveFullScreenScrollOnASquareWatchCanIgnoreTheCorners() {
        fun resolve(round: Boolean = false, watch: Boolean = true, simple: Boolean = true,
                    scroll: Boolean = true, chapter: Boolean = true) =
            ReaderLayoutMode.resolve(round, watch, simple, scroll, chapter)
        assertEquals(ReaderLayoutMode.FULL_SCREEN_SCROLL, resolve())
        assertEquals(ReaderLayoutMode.SCROLL, resolve(simple = false))
        assertEquals(ReaderLayoutMode.SCROLL, resolve(watch = false))
        assertEquals(ReaderLayoutMode.SCROLL, resolve(round = true, watch = false))
        assertEquals(ReaderLayoutMode.WATCH_PAGE, resolve(scroll = false))
        assertEquals(ReaderLayoutMode.WATCH_PAGE, resolve(chapter = false)) // 本地 TXT / EPUB
        assertEquals(ReaderLayoutMode.WATCH_PAGE, resolve(round = true, watch = false, scroll = false))
        assertEquals(ReaderLayoutMode.PAGE, resolve(watch = false, chapter = false))
    }

    @Test fun fullScreenSquareOnlyIgnoresTheRadiusInTheScrollingViewport() {
        val full = rect.copy(top = 0, bottom = 0, minSide = 0, mode = ReaderLayoutMode.FULL_SCREEN_SCROLL)
        assertEquals(PageSpec.ScrollInsets(0, 0, 0), full.scrollInsets(6))
        assertEquals(14, full.scrollGap(29))
        assertEquals(502, 12 * 29 + 11 * full.scrollGap(29))
        val page = ReaderPageGeometry(full.copy(mode = ReaderLayoutMode.WATCH_PAGE), 29)
        assertEquals(124, page.left.first())
        assertEquals(0, page.left[page.lines / 2])
        assertEquals(124, page.right.last())
        assertEquals(0, page.top)
        assertEquals(502, page.top + page.offset(page.lines - 1) + 29)
    }

    @Test fun fullScreenPreservesCutoutsWithoutAddingFontOrCornerMargins() {
        val cutout = rect.copy(top = 18, bottom = 2, minSide = 5, mode = ReaderLayoutMode.FULL_SCREEN_SCROLL)
        assertEquals(PageSpec.ScrollInsets(5, 18, 2), cutout.scrollInsets(8))
    }

    @Test fun distributingSparePixelsDoesNotDropALineOrChangeOtherModes() {
        for (height in listOf(192, 240, 280, 320, 360, 412, 454, 502)) {
            for (fontHeight in 11..58) {
                for (gap in listOf(1, 6, 12, 20)) {
                    val normal = rect.copy(height = height, top = 0, bottom = 0, gap = gap)
                    assertEquals(gap, normal.scrollGap(fontHeight))
                    val actual = normal.copy(mode = ReaderLayoutMode.FULL_SCREEN_SCROLL).scrollGap(fontHeight)
                    assertTrue(actual >= gap)
                    assertEquals((height + gap) / (fontHeight + gap), (height + actual) / (fontHeight + actual))
                }
            }
        }
    }

    @Test fun insetModeDoesNotSqueezeAWholeChapterIntoTheFirstRowsWidth() {
        val insets = rect.scrollInsets(6)
        assertEquals(PageSpec.ScrollInsets(31, 46, 46), insets)
        assertEquals(14, (rect.width - 2 * insets.side) / 25)
        // 翻页仍然逐行避开四角，不能把滚动的固定边距套给翻页。
        assertEquals(102, rect.inset(4, 34))
        assertEquals(22, rect.inset(200, 230))
        assertEquals(102, rect.inset(468, 498))
    }

    @Test fun eachOfTheFourCornersOnlyAffectsItsOwnSideOfThePage() {
        val corners = ReaderCorners(topLeft = 104, topRight = 51, bottomLeft = 32, bottomRight = 115)
        val layout = ReaderPageGeometry(rect.copy(
            top = 0, bottom = 0, minSide = 0, mode = ReaderLayoutMode.WATCH_PAGE, corners = corners,
        ), 29)
        assertEquals(104, layout.left.first())
        assertEquals(51, layout.right.first())
        assertEquals(32, layout.left.last())
        assertEquals(115, layout.right.last())
        assertEquals(0, layout.left[layout.lines / 2])
        assertEquals(0, layout.right[layout.lines / 2])
    }

    @Test fun pageRowsReachTheArcWithoutClippingTextOrRoundingAwayTheLastLine() {
        for (size in listOf(192, 240, 320, 360, 390, 412, 454, 466, 502)) {
            for (radius in listOf(0, size / 8, size * 3 / 10, size / 2)) {
                for (height in listOf(size, size * 5 / 4)) {
                    for (fontHeight in listOf(size / 18, size / 12, size / 7)) {
                        for (padding in listOf(0, size / 7)) {
                            val spec = rect.copy(width = size, height = height, radius = radius, minSide = 0,
                                top = padding, bottom = padding, textSize = fontHeight * .83f, gap = fontHeight / 3,
                                mode = ReaderLayoutMode.WATCH_PAGE)
                            val page = ReaderPageGeometry(spec, fontHeight)
                            assertTrue(page.top >= padding && page.bottom >= padding)
                            var y = 0
                            for (i in 0 until page.lines) {
                                assertEquals(page.offset(i), y)
                                val first = page.top + y
                                val last = first + fontHeight
                                val safe = WatchDisplayGeometry.cornerSideInset(radius, minOf(first, height - last))
                                assertEquals(safe, page.left[i])
                                assertEquals(safe, page.right[i])
                                assertTrue(size - 2 * safe >= spec.textSize * 4)
                                y += fontHeight + page.spacingAfter(y)
                            }
                            assertEquals(height - page.bottom, page.top + y)
                        }
                    }
                }
            }
        }
    }

    @Test fun keepsLargerManualMarginsAndCountsExistingHeaderAndFooterOnlyOnce() {
        val manual = rect.copy(minSide = 60, top = 70)
        assertEquals(PageSpec.ScrollInsets(60, 70, 20), manual.scrollInsets(6))
        assertEquals(PageSpec.ScrollInsets(60, 20, 70), manual.copy(top = 4, bottom = 70).scrollInsets(6))
        assertEquals(PageSpec.ScrollInsets(22, 75, 90), rect.copy(top = 75, bottom = 90).scrollInsets(6))
    }

    @Test fun straightEdgesAndSmallReportedCornersKeepTheirFullUsableHeight() {
        assertEquals(PageSpec.ScrollInsets(22, 4, 4), rect.copy(radius = 0).scrollInsets(6))
        assertEquals(PageSpec.ScrollInsets(22, 4, 4), rect.copy(radius = 24).scrollInsets(6))
        val phone = rect.copy(width = 1080, height = 2400, top = 104, bottom = 91, radius = 0, minSide = 57)
        assertEquals(PageSpec.ScrollInsets(57, 104, 91), phone.scrollInsets(12))
    }

    @Test fun roundScreenKeepsThreeQuartersWidthEvenWhenHeaderIsHidden() {
        val round = rect.copy(width = 466, height = 466, top = 21, bottom = 21, minSide = 25,
            radius = 233, textSize = 27f)
        val frame = round.scrollInsets(7)
        assertEquals(PageSpec.ScrollInsets(59, 82, 82), frame)
        assertEquals(frame, round.copy(top = 63, bottom = 63).scrollInsets(7))
        assertEquals(frame, round.copy(textSize = 48f).scrollInsets(7))
        val small = round.copy(width = 360, height = 360, radius = 180, textSize = 21f)
        assertEquals(PageSpec.ScrollInsets(45, 65, 65), small.scrollInsets(6))
    }

    @Test fun cornersClearTheTextAtBothEndsAcrossWatchSizesAndFontScales() {
        for (width in listOf(192, 240, 320, 360, 390, 412, 454, 466, 502)) {
            for (radius in listOf(0, width / 12, width * 3 / 10, width / 2)) {
                for (font in listOf(width * .038f, width * .064f, width * .109f)) {
                    for (margin in listOf(4, width / 20, width / 5)) {
                        val page = rect.copy(width = width, height = width, radius = radius,
                            textSize = font, minSide = margin, top = width / 100, bottom = width / 8)
                        val frame = page.scrollInsets(6)
                        val usableHeight = width - frame.top - frame.bottom
                        assertTrue(frame.side >= maxOf(6, margin))
                        assertTrue(width - 2 * frame.side >= width * .59)
                        assertTrue(usableHeight >= width * .60)
                        assertTrue(frame.top >= page.top && frame.bottom >= page.bottom)
                        for (vertical in listOf(frame.top, frame.bottom)) {
                            val edge = WatchDisplayGeometry.cornerSideInset(radius, vertical)
                            assertTrue(frame.side >= edge + 3)
                        }
                    }
                }
            }
        }
    }
}
