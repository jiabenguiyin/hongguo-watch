// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PlayerTopChromeFitTest {
    @Test
    fun wideRowKeepsNormalSizes() {
        val spec = PlayerTopChromeFit.fit(availablePx = 480, density = 2f)
        assertEquals(64, spec.actionSizePx) // 32dp
        assertEquals(68, spec.backSizePx) // 34dp
        assertTrue(spec.titleMinWidthPx > 0)
    }

    @Test
    fun scaledNarrowRowCollapsesTitleAndShrinksActions() {
        val spec = PlayerTopChromeFit.fit(availablePx = 280, density = 2.5f)
        assertEquals(0, spec.titleMinWidthPx)
        assertTrue(spec.actionSizePx <= (28 * 2.5f + 0.5f).toInt())
    }

    @Test
    fun noRotateReserveInTopBar() {
        // 横屏已离顶栏；任意宽度都不应再要求右上预留
        for (width in listOf(160, 220, 280, 360, 480)) {
            val spec = PlayerTopChromeFit.fit(availablePx = width, density = 2f)
            assertTrue(spec.backSizePx > 0)
            assertTrue(spec.actionSizePx > 0)
        }
    }
}
