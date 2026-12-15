package com.hongguo.watch.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WatchPresentationTest {
    @Test
    fun progressRepresentsOneEpisodeAndNeverOverflows() {
        assertEquals("00:00", WatchPresentation.episodeTime(-1))
        assertEquals("01:08", WatchPresentation.episodeTime(68_999))
        assertEquals(34, WatchPresentation.episodeProgress(68_000, 200_000))
        assertNull(WatchPresentation.episodeProgress(500, 0))
        assertEquals(0, WatchPresentation.episodeProgress(-300, 600))
        assertEquals(100, WatchPresentation.episodeProgress(Long.MAX_VALUE, 1_000))
    }

    @Test
    fun labelsGetPriorityOnRoundAndNarrowScreens() {
        assertFalse(WatchPresentation.showDockIcons(true, 110, 44f, 54))
        assertFalse(WatchPresentation.showDockIcons(false, 95, 42f, 54))
        assertTrue(WatchPresentation.showDockIcons(false, 96, 42f, 54))
        assertEquals(2, WatchPresentation.posterColumns(true, 230))
        assertEquals(2, WatchPresentation.posterColumns(false, 176))
        assertEquals(3, WatchPresentation.posterColumns(false, 280))
    }

    @Test
    fun roundClockFitsTheTopArcAtSmallAndLargeFontScales() {
        for (edge in listOf(240, 320, 384, 396, 454, 480, 512)) {
            val normal = edge * 11f / 260
            val clock = WatchPresentation.roundClock(edge, normal, 0)
            assertEquals(normal, clock.textPx, .01f)
            // 常用字号的行高按 1.2 em 留足，不额外挤压原有首页页签。
            assertTrue(clock.top + (clock.textPx * 1.2f).toInt() + clock.gap <= edge * 9 / 100 + 1)
            for (size in listOf(1f, normal, 100f)) {
                val header = WatchPresentation.roundClock(edge, size, 0)
                val available = edge - 2 * WatchDisplayGeometry.cornerSideInset(edge / 2, header.top)
                assertTrue(header.textPx * 5 <= available)
                assertTrue(header.textPx >= edge * .039f)
                assertTrue(header.gap > 0)
            }
        }
    }

    @Test
    fun roundClockClearsTopCutout() {
        assertEquals(38, WatchPresentation.roundClock(384, 16f, 38).top)
        assertTrue(WatchPresentation.roundClock(384, 16f, 0).top > 0)
    }

    @Test
    fun roundPlaybackMenuFitsThreeRowsAtAutomaticAndLargeSizes() {
        // 454px 表盘，扣除弧边、标题、内边距后的实际空间。
        for ((height, dpi) in listOf(255 to 279, 232 to 368)) {
            val row = WatchPresentation.roundMenuRow(height, dpi / 160f)
            assertTrue(3 * (row.height + row.gap) <= height)
            assertTrue(row.height >= 70)
            assertTrue(row.icon <= row.height / 2)
        }
    }

    @Test
    fun roundPlaybackMenuKeepsReadableRowsWhenScrollingIsRequired() {
        val tiny = WatchPresentation.roundMenuRow(120, 2f)
        assertEquals(60, tiny.height)
        assertTrue(3 * (tiny.height + tiny.gap) > 120)
        assertEquals(96, WatchPresentation.roundMenuRow(900, 2f).height)
    }

    @Test
    fun squareBannerLeavesRoomBelowWhileTallScreensKeepFullSize() {
        assertEquals(125, WatchPresentation.bannerHeight(167, 104, 182))
        assertEquals(117, WatchPresentation.bannerHeight(146, 117, 204))
        assertEquals(147, WatchPresentation.bannerHeight(245, 84, 147))
    }

    @Test
    fun compactNavigationPreservesTheRequiredChordOrFallsBackToTheNormalGutter() {
        val inset = WatchPresentation.roundNavInset(454, 248, 64)
        assertTrue(inset in 37..46)
        assertTrue(454 - WatchDisplayGeometry.cornerSideInset(227, inset) * 2 >= 248)
        assertEquals(64, WatchPresentation.roundNavInset(454, 350, 64))
    }

    @Test
    fun contentBetweenTwoBarsCanWidenWithoutCrossingTheCircle() {
        for (diameter in listOf(320, 360, 390, 410, 454, 480)) {
            val radius = diameter / 2
            val inset = (diameter * 0.14).toInt()
            assertEquals(0, WatchPresentation.middleExpansion(radius, inset, inset, 8))
            for (distance in inset..radius) {
                val extra = WatchPresentation.middleExpansion(radius, distance, inset, 8)
                assertTrue(extra in 0..(inset / 2))
                if (extra > 0) {
                    val x = radius - inset + extra + 8
                    val y = radius - distance
                    assertTrue(x * x + y * y <= radius * radius)
                }
            }
        }
        assertTrue(WatchPresentation.middleExpansion(227, 132, 64, 10) > 0)
    }
}
