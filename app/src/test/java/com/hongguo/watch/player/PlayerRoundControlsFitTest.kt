// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PlayerRoundControlsFitTest {
    @Test
    fun wideRowKeepsNormalSquares() {
        val spec = PlayerRoundControlsFit.fit(availablePx = 480, density = 2f)
        assertEquals(104, spec.playSizePx) // 52dp
        assertEquals(72, spec.pillSizePx) // 36dp
    }

    @Test
    fun highScaleShrinksAllSquaresProportionally() {
        val density = 2.5f
        val width = 280
        val spec = PlayerRoundControlsFit.fit(availablePx = width, density = density)
        assertTrue(spec.playSizePx < (52 * density).toInt())
        assertTrue(spec.pillSizePx < spec.playSizePx)
        assertTrue(spec.prevNextMinPx > 0)
        val gap = (4 * density + 0.5f).toInt()
        assertTrue(spec.rowMinWidthPx(gap) <= width + 2)
    }

    @Test
    fun playAndPillStayPositiveSquaresAcrossDensities() {
        for (density in listOf(1.5f, 2f, 2.5f, 3f)) {
            for (width in listOf(200, 240, 280, 320, 400, 480)) {
                val spec = PlayerRoundControlsFit.fit(width, density)
                assertTrue(spec.playSizePx > 0)
                assertTrue(spec.pillSizePx > 0)
                assertTrue(spec.playSizePx >= spec.pillSizePx)
            }
        }
    }
}
