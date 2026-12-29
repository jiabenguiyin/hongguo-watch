package com.hongguo.watch.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WatchDisplayGeometryTest {
    @Test fun fixedActionsClearLargeCornersWithoutOverridingNavigationClearance() {
        for (size in listOf(240, 280, 320, 360, 384, 410, 454, 480)) {
            val radius = WatchDisplayGeometry.fallbackCornerRadius(size, size, false, true)
            for (button in listOf(36, 46, 54, 64)) for (blocked in listOf(0, 12, 72, 84)) {
                val base = WatchDisplayGeometry.rectangularBar(size, 0, 3, blocked, null, button)
                val fixed = WatchDisplayGeometry.fixedActionInsets(size, radius, button, 3, base)
                val arc = radius - button / 2
                val dx = (arc - fixed.side + 3).coerceAtLeast(0)
                val dy = (arc - fixed.vertical + 3).coerceAtLeast(0)
                if (dy > 0) assertTrue(dx * dx + dy * dy <= arc * arc)
                assertTrue(fixed.vertical >= blocked)
                assertTrue(size - 2 * fixed.side >= size * 0.62)
            }
        }
    }

    @Test fun immersiveCompatibilityIsLimitedToAndroid11WithVirtualButtonInsets() {
        assertTrue(WatchDisplayGeometry.needsThreeButtonFallback(30, 72, 72))
        assertFalse(WatchDisplayGeometry.needsThreeButtonFallback(30, 0, 0))
        assertFalse(WatchDisplayGeometry.needsThreeButtonFallback(30, 72, 0))
        assertFalse(WatchDisplayGeometry.needsThreeButtonFallback(30, 72, 24))
        for (api in listOf(24, 29, 31, 34, 36)) {
            assertFalse(WatchDisplayGeometry.needsThreeButtonFallback(api, 72, 72))
        }
        // A genuine display cutout must still be respected.
        assertTrue(WatchDisplayGeometry.rectangularBar(360, 0, 3, 72, null, dockHeight = 52).vertical >= 72)
    }

    @Test fun gestureWatchUsesTheBottomOfTheDisplayForFixedActions() {
        val bar = WatchDisplayGeometry.rectangularBar(360, 0, 3, 0, null, 52)
        val safe = WatchDisplayGeometry.fixedActionInsets(360, 162, 52, 3, bar)
        assertTrue(safe.vertical in 12..28)
        assertTrue(438 - safe.vertical - 26 > 438 - 72)
    }

    @Test
    fun roundDockProtectsBothPillEndsWithManualMarginsAndStillFitsThreeTabs() {
        for (edge in listOf(240, 320, 384, 410, 454, 480)) {
            for (widthDp in listOf(192, 248, 260, 308)) {
                val height = 33 * edge / widthDp
                val gap = 2 * edge / widthDp
                val minWidth = 132 * edge / widthDp
                for (bottom in listOf(0, edge / 50, edge / 12, edge / 5)) {
                    val dock = WatchDisplayGeometry.roundDock(edge, height, bottom, minWidth, gap)
                    val distance = (edge - height) / 2.0
                    val dx = distance - dock.side
                    val dy = distance - dock.vertical
                    assertTrue(kotlin.math.hypot(dx, dy) + height / 2.0 <= edge / 2.0 - gap + 1)
                    assertTrue(dock.vertical >= bottom)
                    assertTrue(edge - 2 * dock.side >= minOf(minWidth, edge * 2 / 3) - 2)
                }
            }
        }
    }

    @Test
    fun fixedBarsRecognizeRectangularWatchesWithoutChangingRoundScreensOrPhones() {
        for ((width, height) in listOf(320 to 320, 372 to 430, 378 to 496, 410 to 502, 454 to 454)) {
            assertTrue(WatchDisplayGeometry.hasWatchDimensions(width, height))
            assertTrue(WatchDisplayGeometry.hasWatchDimensions(height, width))
            assertTrue(WatchDisplayGeometry.isRectangularWatch(width, height, compact = true, round = false))
            assertFalse(WatchDisplayGeometry.isRectangularWatch(width, height, compact = true, round = true))
        }
        assertFalse(WatchDisplayGeometry.hasWatchDimensions(0, 0))
        assertFalse(WatchDisplayGeometry.hasWatchDimensions(480, 854))
        assertFalse(WatchDisplayGeometry.hasWatchDimensions(1080, 1080))
        assertFalse(WatchDisplayGeometry.isRectangularWatch(400, 800, compact = true, round = false))
        assertFalse(WatchDisplayGeometry.isRectangularWatch(1440, 1440, compact = false, round = false))
    }

    @Test
    fun watch3BarsRecoverSpaceAndDoNotCollapseAtCustomMargins() {
        val header = WatchDisplayGeometry.rectangularBar(372, 0, 3, 0, null)
        val dock = WatchDisplayGeometry.rectangularBar(372, 0, 3, 0, null, dockHeight = 54)
        assertEquals(13, header.vertical)
        assertEquals(13, dock.vertical)
        assertTrue(372 - 2 * header.side >= 246)
        assertTrue(372 - 2 * dock.side >= 280)
        assertTrue(dock.side < header.side)
        // 原先的 45% 回退半径会把 2% 边距下的标题和底栏都挤到中间。
        for (inset in listOf(7, 9, 43)) {
            val custom = WatchDisplayGeometry.rectangularBar(372, 0, 3, 0, inset)
            val nav = WatchDisplayGeometry.rectangularBar(372, 0, 3, 0, inset, dockHeight = 54)
            assertEquals(inset, custom.vertical)
            assertEquals(inset, nav.vertical)
            assertTrue(372 - custom.side * 2 >= 210)
            assertTrue(372 - nav.side * 2 >= 250)
        }
    }

    @Test
    fun squareDockClearsTheEntireArcAndLeavesRoomForThreeTabs() {
        for (edge in listOf(240, 320, 360, 372, 378, 400, 410, 454, 502)) {
            for (radius in listOf(0, edge / 12, edge / 4, edge / 3, edge / 2)) {
                for (height in listOf(0, edge / 9, edge / 7, edge / 5)) {
                    val bar = WatchDisplayGeometry.rectangularBar(edge, radius, 3, 0, null, height)
                    val corner = if (radius == 0) (edge * 3 + 9) / 10 else radius
                    val effectiveRadius = (corner - height / 2).coerceAtLeast(0)
                    val dx = (effectiveRadius - bar.side).coerceAtLeast(0)
                    val dy = (effectiveRadius - bar.vertical).coerceAtLeast(0)
                    assertTrue(dx * dx + dy * dy <= effectiveRadius * effectiveRadius)
                    val minimumPercent = if (height == 0) 66 else 70
                    assertTrue(edge - bar.side * 2 >= edge * minimumPercent / 100)
                }
            }
        }
    }

    @Test
    fun automaticTopAndBottomStayAlignedOnUnreportedWatchCorners() {
        for (edge in listOf(320, 360, 372, 378, 410, 454, 502)) {
            val clearance = (edge + 123) / 124
            val header = WatchDisplayGeometry.rectangularBar(edge, 0, clearance, 0, null)
            val dock = WatchDisplayGeometry.rectangularBar(edge, 0, clearance, 0, null, edge / 7)
            assertTrue(kotlin.math.abs(header.vertical - dock.vertical) <= 1)
        }
    }

    @Test
    fun minimumMarginsStillFitTheTitleAndTheRoundedEndsOfTheDock() {
        for (edge in listOf(320, 360, 372, 378, 410, 454)) {
            for (percent in listOf(0, 1, 2, 5, 10, 20)) {
                for (radius in listOf(edge / 6, edge * 3 / 10, edge * 45 / 100)) {
                    val y = edge * percent / 100
                    for (height in listOf(0, edge / 7)) {
                        val actual = WatchDisplayGeometry.rectangularBar(edge, radius, 3, 0, y, height)
                        assertTrue(actual.vertical >= y)
                        assertTrue(edge - 2 * actual.side >= edge * .56)
                        val usableRadius = radius - height / 2
                        val dx = (usableRadius - actual.side).coerceAtLeast(0)
                        val dy = (usableRadius - actual.vertical).coerceAtLeast(0)
                        assertTrue(dx * dx + dy * dy <= usableRadius * usableRadius)
                    }
                }
            }
        }
    }

    @Test
    fun squareSheetsFitTheBottomCorners() {
        for (screen in listOf(48, 84, 112, 148)) {
            for (panel in listOf(0, 18, 26)) {
                val margin = WatchDisplayGeometry.panelInset(screen, panel, 3)
                val distance = (screen - panel - margin).coerceAtLeast(0)
                assertTrue(2 * distance * distance <= (screen - panel) * (screen - panel))
            }
        }
    }

    @Test
    fun cutoutAndTappableSystemBarsWinWithoutReservingTheWholeSwipeArea() {
        val auto = WatchDisplayGeometry.rectangularBar(410, 82, 3, 0, null, 58)
        assertEquals(14, auto.vertical)
        assertEquals(52, WatchDisplayGeometry.rectangularBar(410, 82, 3, 52, null, 58).vertical)
        assertEquals(30, WatchDisplayGeometry.rectangularBar(410, 82, 3, 30, 4, 58).vertical)
        assertEquals(4, WatchDisplayGeometry.rectangularBar(410, 82, 3, 0, 4, 58).vertical)
        val small = WatchDisplayGeometry.rectangularBar(410, 24, 3, 0, null, 58)
        assertEquals(0, small.side)
    }

    @Test
    fun fallbackKeepsFixedBarsInsideUnreportedWatchCorners() {
        val screen = 450
        val radius = WatchDisplayGeometry.fallbackCornerRadius(screen, screen, round = false, compact = true)
        val vertical = WatchDisplayGeometry.barVerticalInset(23, screen, radius, automatic = true)
        val side = WatchDisplayGeometry.cornerSideInset(radius, vertical)
        val dx = radius - side
        val dy = radius - vertical

        assertTrue(dx * dx + dy * dy <= radius * radius)
        assertTrue(side > 23)
        assertTrue(screen - 2 * side >= 270)
        assertEquals(23, WatchDisplayGeometry.barVerticalInset(23, screen, radius, automatic = false))
        assertEquals(0, WatchDisplayGeometry.fallbackCornerRadius(450, 800, round = false, compact = true))
    }

    @Test
    fun compactRectangleUsesSmallerAutomaticInsetsThanRoundScreen() {
        val rectangle = calculate(round = false, compact = true)
        val round = calculate(round = true, compact = true)

        assertEquals(18, rectangle.horizontal)
        assertEquals(48, round.horizontal)
        assertEquals(17, rectangle.top)
        assertEquals(48, round.top)
    }

    @Test
    fun manualInsetsAreIndependentAndUseFullTopMargin() {
        val insets = calculate(horizontal = 5, vertical = 10)

        assertEquals(20, insets.horizontal)
        assertEquals(40, insets.vertical)
        assertEquals(40, insets.top)
    }

    @Test
    fun manualInsetsLeaveMinimumRoomForContent() {
        val insets = WatchDisplayGeometry.preferredInsets(
            widthPx = 200,
            heightPx = 140,
            platformDensity = 1f,
            layoutDensity = 1f,
            round = false,
            compact = true,
            horizontalPercent = 20,
            verticalPercent = 20,
        )

        assertEquals(12, insets.horizontal)
        assertEquals(10, insets.vertical)
    }

    private fun calculate(
        round: Boolean = false,
        compact: Boolean = true,
        horizontal: Int = -1,
        vertical: Int = -1,
    ) = WatchDisplayGeometry.preferredInsets(
        widthPx = 400,
        heightPx = 400,
        platformDensity = 1f,
        layoutDensity = 1f,
        round = round,
        compact = compact,
        horizontalPercent = horizontal,
        verticalPercent = vertical,
    )
}
