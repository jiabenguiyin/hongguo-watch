package com.hongguo.watch.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BatteryIconMetricsTest {
    @Test
    fun fillWidthPx_zeroAndNegativeAreEmpty() {
        assertEquals(0f, BatteryIconDrawable.fillWidthPx(0, 12f), 0.001f)
        assertEquals(0f, BatteryIconDrawable.fillWidthPx(-10, 12f), 0.001f)
        assertEquals(0f, BatteryIconDrawable.fillWidthPx(50, 0f), 0.001f)
    }

    @Test
    fun fillWidthPx_scalesMonotonicallyAcrossLevels() {
        val w19 = BatteryIconDrawable.fillWidthPx(19, 12f)
        val w50 = BatteryIconDrawable.fillWidthPx(50, 12f)
        val w90 = BatteryIconDrawable.fillWidthPx(90, 12f)
        val w100 = BatteryIconDrawable.fillWidthPx(100, 12f)

        assertEquals(2.28f, w19, 0.01f)
        assertEquals(6.0f, w50, 0.01f)
        assertEquals(10.8f, w90, 0.01f)
        assertEquals(12.0f, w100, 0.01f)
        assertTrue(w19 < w50 && w50 < w90 && w90 < w100)
    }

    @Test
    fun fillWidthPx_lowNonZeroPercentKeepsVisibleSliver() {
        val w1 = BatteryIconDrawable.fillWidthPx(1, 12f)
        assertEquals(1.5f, w1, 0.01f)
    }

    @Test
    fun fillWidthPx_clampsAboveFullAndSmallInnerWidth() {
        assertEquals(12f, BatteryIconDrawable.fillWidthPx(150, 12f), 0.001f)
        assertEquals(1f, BatteryIconDrawable.fillWidthPx(5, 1f), 0.001f)
    }
}
