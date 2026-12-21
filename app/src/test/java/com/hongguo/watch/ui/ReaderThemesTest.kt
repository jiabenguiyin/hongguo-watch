package com.hongguo.watch.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.pow

class ReaderThemesTest {
    @Test
    fun indexLookupClampsOutOfRangeValuesAndExposesThreeDistinctThemes() {
        assertEquals(3, ReaderThemes.ALL.size)
        assertEquals(listOf("夜黑", "暖墨", "米白"), ReaderThemes.ALL.map { it.name })
        assertEquals(ReaderThemes.NIGHT, ReaderThemes.of(-5))
        assertEquals(ReaderThemes.NIGHT, ReaderThemes.of(0))
        assertEquals(ReaderThemes.WARM_INK, ReaderThemes.of(1))
        assertEquals(ReaderThemes.CREAM_PAPER, ReaderThemes.of(2))
        assertEquals(ReaderThemes.CREAM_PAPER, ReaderThemes.of(99))
    }

    @Test
    fun allThreeThemesMeetWcagContrastHierarchyAndMatchOverlayTone() {
        for (theme in ReaderThemes.ALL) {
            assertTrue("${theme.name} summary blank", theme.summary.isNotBlank())
            assertEquals("${theme.name} background must be opaque", 0xFF, (theme.background ushr 24) and 0xFF)
            assertEquals(
                "${theme.name} statusOverlay RGB should match background to avoid black flash",
                theme.background and 0x00FFFFFF,
                theme.statusOverlay and 0x00FFFFFF,
            )

            val bodyContrast = contrastRatio(theme.bodyText, theme.background)
            val metaContrast = contrastRatio(theme.metaText, theme.background)
            val accentContrast = contrastRatio(theme.accentText, theme.background)
            val statusContrast = contrastRatio(theme.statusText, theme.background)
            val exitBtnContrast = contrastRatio(theme.bodyText, theme.statusButtonBg)

            assertTrue("${theme.name} body contrast=$bodyContrast too low", bodyContrast >= 11.5)
            assertTrue("${theme.name} meta contrast=$metaContrast below AA", metaContrast >= 4.5)
            assertTrue("${theme.name} meta ($metaContrast) should stay calmer than body ($bodyContrast)", metaContrast < bodyContrast - 3.0)
            assertTrue("${theme.name} accent contrast=$accentContrast below AA", accentContrast >= 4.5)
            assertTrue("${theme.name} status contrast=$statusContrast below AA", statusContrast >= 4.5)
            assertTrue("${theme.name} exit button contrast=$exitBtnContrast too low", exitBtnContrast >= 7.0)
        }
        assertFalse(ReaderThemes.NIGHT.lightBars)
        assertFalse(ReaderThemes.WARM_INK.lightBars)
        assertTrue(ReaderThemes.CREAM_PAPER.lightBars)
    }

    private fun contrastRatio(fg: Int, bg: Int): Double {
        val l1 = relativeLuminance(fg)
        val l2 = relativeLuminance(bg)
        val bright = maxOf(l1, l2)
        val dark = minOf(l1, l2)
        return (bright + 0.05) / (dark + 0.05)
    }

    private fun relativeLuminance(argb: Int): Double {
        fun channel(shift: Int): Double {
            val s = ((argb ushr shift) and 0xFF) / 255.0
            return if (s <= 0.03928) s / 12.92 else ((s + 0.055) / 1.055).pow(2.4)
        }
        return 0.2126 * channel(16) + 0.7152 * channel(8) + 0.0722 * channel(0)
    }
}
