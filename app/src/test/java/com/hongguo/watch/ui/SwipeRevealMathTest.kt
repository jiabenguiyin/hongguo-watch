package com.hongguo.watch.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SwipeRevealMathTest {
    @Test
    fun leftEdgeGuardProtects15PercentForSystemSwipeBack() {
        assertTrue(SwipeRevealMath.isInLeftEdgeGuard(0f, 400))
        assertTrue(SwipeRevealMath.isInLeftEdgeGuard(60f, 400))
        assertFalse(SwipeRevealMath.isInLeftEdgeGuard(61f, 400))
        assertFalse(SwipeRevealMath.isInLeftEdgeGuard(200f, 400))
        assertFalse(SwipeRevealMath.isInLeftEdgeGuard(10f, 0))
    }

    @Test
    fun actionAlphaFadesLinearlyBetweenSixAndTwelvePercentWidth() {
        assertEquals(0f, SwipeRevealMath.actionAlpha(0f, 400), 0.0001f)
        assertEquals(0f, SwipeRevealMath.actionAlpha(24f, 400), 0.0001f) // 6%
        assertEquals(0.5f, SwipeRevealMath.actionAlpha(36f, 400), 0.001f) // 9%
        assertEquals(1f, SwipeRevealMath.actionAlpha(48f, 400), 0.0001f) // 12%
        assertEquals(1f, SwipeRevealMath.actionAlpha(200f, 400), 0.0001f)
    }

    @Test
    fun fullSwipeArmedUsesHysteresisBandToPreventHapticChatter() {
        val width = 400 // enter >= 224, exit < 208
        assertFalse(SwipeRevealMath.isFullSwipeArmed(223f, width, currentlyArmed = false, fullSwipeEnabled = true))
        assertTrue(SwipeRevealMath.isFullSwipeArmed(224f, width, currentlyArmed = false, fullSwipeEnabled = true))
        // Staying in hysteresis zone keeps armed true without toggling
        assertTrue(SwipeRevealMath.isFullSwipeArmed(212f, width, currentlyArmed = true, fullSwipeEnabled = true))
        assertFalse(SwipeRevealMath.isFullSwipeArmed(207f, width, currentlyArmed = true, fullSwipeEnabled = true))
        // Disabled full swipe never arms
        assertFalse(SwipeRevealMath.isFullSwipeArmed(350f, width, currentlyArmed = false, fullSwipeEnabled = false))
    }

    @Test
    fun actionPillWidthExpandsBeyondBaseWidthWhileKeepingGap() {
        val base = 104f
        val gap = 8f
        assertEquals(104, SwipeRevealMath.actionPillWidthPx(40f, base, gap, 400))
        assertEquals(104, SwipeRevealMath.actionPillWidthPx(112f, base, gap, 400))
        assertEquals(232, SwipeRevealMath.actionPillWidthPx(240f, base, gap, 400))
        assertEquals(400, SwipeRevealMath.actionPillWidthPx(500f, base, gap, 400))
    }

    @Test
    fun settleTargetDistinguishesCoveredRevealedFlingAndFullSwipeDelete() {
        val width = 400
        val revealDist = 112f
        val fling = 560f

        // Small drag snaps back closed
        assertEquals(
            SwipeRevealMath.SettleTarget.COVERED,
            SwipeRevealMath.settleTarget(30f, width, revealDist, 0f, fling, fullSwipeEnabled = true),
        )
        // Past half revealDistance settles to REVEALED pill
        assertEquals(
            SwipeRevealMath.SettleTarget.REVEALED,
            SwipeRevealMath.settleTarget(70f, width, revealDist, 0f, fling, fullSwipeEnabled = true),
        )
        // Fast left flick opens pill safely without accidental full-swipe delete
        assertEquals(
            SwipeRevealMath.SettleTarget.REVEALED,
            SwipeRevealMath.settleTarget(40f, width, revealDist, -900f, fling, fullSwipeEnabled = true),
        )
        // Fast right flick closes pill
        assertEquals(
            SwipeRevealMath.SettleTarget.COVERED,
            SwipeRevealMath.settleTarget(100f, width, revealDist, 900f, fling, fullSwipeEnabled = true),
        )
        // Past 56% threshold releases directly into FULL_SWIPE_DELETE
        assertEquals(
            SwipeRevealMath.SettleTarget.FULL_SWIPE_DELETE,
            SwipeRevealMath.settleTarget(230f, width, revealDist, 0f, fling, fullSwipeEnabled = true),
        )
        // Strong rightward fling cancels full-swipe delete even if still past threshold
        assertEquals(
            SwipeRevealMath.SettleTarget.COVERED,
            SwipeRevealMath.settleTarget(230f, width, revealDist, 900f, fling, fullSwipeEnabled = true),
        )
    }
}
