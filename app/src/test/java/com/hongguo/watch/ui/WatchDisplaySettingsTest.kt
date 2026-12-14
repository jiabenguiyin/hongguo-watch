package com.hongguo.watch.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import com.hongguo.watch.ui.WatchDisplaySettings.ScaleMode

class WatchDisplaySettingsTest {
    @Test
    fun freshAndResetUseAutoButOldCustomSizesAndExplicitModesSurvive() {
        assertEquals(ScaleMode.AUTO, WatchDisplaySettings().scaleMode)
        assertEquals(ScaleMode.AUTO, WatchDisplaySettings.restoredScaleMode(null, 100, 100))
        assertEquals(ScaleMode.MANUAL, WatchDisplaySettings.restoredScaleMode(null, 85, 100))
        assertEquals(ScaleMode.MANUAL, WatchDisplaySettings.restoredScaleMode(null, 100, 120))
        assertEquals(ScaleMode.MANUAL, WatchDisplaySettings.restoredScaleMode("MANUAL", 100, 100))
        assertEquals(ScaleMode.SYSTEM, WatchDisplaySettings.restoredScaleMode("SYSTEM", 90, 105))
        assertEquals(ScaleMode.AUTO, WatchDisplaySettings.restoredScaleMode("AUTO", 110, 105))
        assertEquals(ScaleMode.AUTO, WatchDisplaySettings.restoredScaleMode("invalid", 100, 100))
    }

    @Test
    fun autoKeepsModerateDensitiesAndBoundsExtremeOnes() {
        val auto = WatchDisplaySettings()
        assertEquals(210, auto.resolveDensity(210, 410, 502, false, false))
        assertEquals(260, auto.resolveDensity(260, 454, 454, true, true))
        assertEquals(279, auto.resolveDensity(320, 454, 454, true, true))
        assertEquals(236, auto.resolveDensity(120, 454, 454, true, true))
        assertEquals(292, auto.resolveDensity(500, 454, 454, false, false))
        assertEquals(222, auto.resolveDensity(80, 454, 454, false, false))
        for (edge in listOf(240, 320, 368, 390, 410, 454, 502, 600)) {
            for (round in listOf(false, true)) {
                var previous = 0
                for (dpi in 80..640 step 10) {
                    val density = auto.resolveDensity(dpi, edge, edge, round, true)
                    val dp = edge * 160.0 / density
                    assertTrue(if (round) dp in 260.0..308.0 else dp in 248.0..328.0)
                    assertTrue(density >= previous)
                    previous = density
                }
            }
        }
    }

    @Test
    fun autoLeavesPhonesAndInvalidMetricsAlone() {
        val auto = WatchDisplaySettings()
        assertEquals(480, auto.resolveDensity(480, 1080, 2400, false, false))
        assertEquals(420, auto.resolveDensity(420, 480, 854, false, false))
        assertEquals(420, auto.resolveDensity(420, 0, 0, true, true))
    }

    @Test
    fun userCanOverrideBothDensityAndShape() {
        val manual = WatchDisplaySettings(scalePercent = 105, scaleMode = ScaleMode.MANUAL)
        assertEquals(336, manual.resolveDensity(320, 454, 454, true, true))
        assertEquals(320, manual.copy(scaleMode = ScaleMode.SYSTEM).resolveDensity(320, 454, 454, true, true))
        val forcedRound = WatchDisplaySettings(shape = WatchDisplaySettings.Shape.ROUND)
        assertEquals(279, forcedRound.resolveDensity(320, 454, 454, false, false))
        val forcedSquare = WatchDisplaySettings(shape = WatchDisplaySettings.Shape.RECTANGLE)
        assertEquals(292, forcedSquare.resolveDensity(320, 454, 454, true, true))
    }

    @Test
    fun maximumScaleMatchesAvailableWidthOnHighDensityWatch() {
        assertEquals(105, WatchDisplaySettings.maximumScalePercent(320, 408))
        assertEquals(336, WatchDisplaySettings(scalePercent = 105).effectiveDensity(320, 408))
        assertEquals(340, WatchDisplaySettings(scalePercent = 110).effectiveDensity(320, 408))
    }

    @Test
    fun maximumScaleAllowsDefaultOnAlreadyNarrowDeviceAndFullRangeOnWideDevice() {
        assertEquals(100, WatchDisplaySettings.maximumScalePercent(320, 320))
        assertEquals(145, WatchDisplaySettings.maximumScalePercent(160, 400))
        assertEquals(145, WatchDisplaySettings.maximumScalePercent(0, 0))
    }
}
