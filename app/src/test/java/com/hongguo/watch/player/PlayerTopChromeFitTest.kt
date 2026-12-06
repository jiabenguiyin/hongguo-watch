// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PlayerTopChromeFitTest {
    @Test
    fun wideRowKeepsNormalSizes() {
        // 约 240dp 宽内容区 @2x：回退/清晰度/弹/评论/画面 + 横屏预留仍够
        val spec = PlayerTopChromeFit.fit(availablePx = 480, density = 2f)
        assertEquals(64, spec.actionSizePx) // 32dp
        assertEquals(68, spec.backSizePx) // 34dp
        assertTrue(spec.titleMinWidthPx > 0)
        assertEquals(64, spec.rotateSizePx)
    }

    @Test
    fun scaledNarrowRowCollapsesTitleAndShrinksActions() {
        // 高界面缩放：物理像素不变、density 升高 → 可用 dp 变窄
        val spec = PlayerTopChromeFit.fit(availablePx = 280, density = 2.5f)
        assertEquals(0, spec.titleMinWidthPx)
        assertTrue(spec.actionSizePx <= (28 * 2.5f + 0.5f).toInt())
        assertTrue(spec.rotateSizePx >= (26 * 2.5f).toInt())
        assertTrue(spec.rotateHitExtraPx >= (12 * 2.5f).toInt())
    }

    @Test
    fun rotateReserveAlwaysPositive() {
        for (width in listOf(160, 220, 280, 360, 480)) {
            val spec = PlayerTopChromeFit.fit(availablePx = width, density = 2f)
            assertTrue(spec.rotateReservePx > 0)
            assertTrue(spec.rotateSizePx > 0)
        }
    }
}
