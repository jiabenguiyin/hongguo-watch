package com.hongguo.watch.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class ReaderBrightnessTest {
    @Test fun thumbStartsAtTheWindowValueOrSystemLevelWithoutWritingSystemSettings() {
        assertEquals(33, ReaderBrightness.sliderValue(33, 255))
        assertEquals(100, ReaderBrightness.sliderValue(-1, 255))
        assertEquals(50, ReaderBrightness.sliderValue(-1, 128))
        assertEquals(50, ReaderBrightness.sliderValue(-1, -1))
        assertEquals(3, ReaderBrightness.sliderValue(-1, 0))
    }

    @Test fun systemRestoresWindowAndManualValueCannotBlackOutTheWatch() {
        assertEquals("跟随系统", ReaderBrightness.label(-1))
        assertEquals(-1f, ReaderBrightness.windowValue(-1))
        assertEquals(0.03f, ReaderBrightness.windowValue(0))
        assertEquals(0.25f, ReaderBrightness.windowValue(25))
        assertEquals("25%", ReaderBrightness.label(25))
        assertEquals(1f, ReaderBrightness.windowValue(200))
    }
}
