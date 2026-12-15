package com.hongguo.watch.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.roundToInt

class RoundListMotionTest {
    @Test
    fun fullHeightDiscussionKeepsHeaderInsideTheCircleAndWidensCards() {
        for (diameter in listOf(320, 360, 384, 410, 454, 480, 512)) {
            for (shortDp in listOf(192, 228, 260, 308)) {
                val density = diameter.toFloat() / shortDp
                val base = WatchDisplayGeometry.preferredInsets(
                    diameter, diameter, density, density, true, true, -1, -1,
                )
                val safe = RoundListMotion.discussionInsets(diameter, base, density, true, true)
                val radius = diameter / 2
                val headerStart = safe.top + (5 * density).roundToInt()
                assertTrue(safe.heading >= WatchDisplayGeometry.cornerSideInset(radius, headerStart))
                assertTrue(safe.card >= WatchDisplayGeometry.cornerSideInset(radius, safe.top + (36 * density).roundToInt()))
                assertTrue(safe.card < base.horizontal)
                assertTrue(safe.end < base.vertical)
                assertTrue(safe.top <= base.top)
            }
        }
    }

    @Test
    fun manualInsetsAffectContentWithoutMaskingTheViewport() {
        val inset = WatchDisplayGeometry.PreferredInsets(72, 60, 1f)
        val actual = RoundListMotion.discussionInsets(454, inset, 2f, false, false)
        assertEquals(RoundListMotion.DiscussionInsets(60, 72, 72, 60), actual)
    }

    @Test
    fun enteringFromBottomGrowsSmoothlyAndLeavesLongTextUnscaled() {
        val h = 350
        var previous = RoundListMotion.scale(0f, h, true, 1f)
        assertTrue(previous in 0.5f..0.65f)
        for (distance in 1..h * 3) {
            val scale = RoundListMotion.scale(distance.toFloat(), h, true, 1f)
            assertTrue(scale >= previous && scale - previous < 0.01f)
            assertTrue(scale <= 1f)
            previous = scale
        }
        assertEquals(1f, previous, 0f)
        assertEquals(1f, RoundListMotion.scale(900f, h, false, 1f), 0f)
        assertEquals(1f, RoundListMotion.scale(0f, h, true, 0f), 0f)
    }

    @Test
    fun topAndBottomAgreeAtTheReadingLineAndRecoverAtRest() {
        for (h in listOf(120, 200, 350, 480)) {
            val reading = h * RoundListMotion.READING_LINE
            assertEquals(1f, RoundListMotion.scale(reading, h, false, 1f), 0.00001f)
            assertEquals(1f, RoundListMotion.scale(h - reading, h, true, 1f), 0.00001f)
            assertEquals(0f, RoundListMotion.edgeStrength(-10, h), 0f)
            assertEquals(0f, RoundListMotion.edgeStrength(0, h), 0f)
            assertEquals(1f, RoundListMotion.edgeStrength(h, h), 0f)
        }
    }

    @Test
    fun arcProgressIncludesPartlyVisibleRowsAndClampsEmptyContent() {
        assertEquals(0f, RoundListMotion.scrollFraction(0f, 0f, 0), 0f)
        assertEquals(0f, RoundListMotion.scrollFraction(0f, 4f, 4), 0f)
        assertEquals(1f, RoundListMotion.scrollFraction(8.25f, 10f, 10), 0f)
        assertEquals(0.5f, RoundListMotion.scrollFraction(4.25f, 5.75f, 10), 0.00001f)
        var last = 0f
        for (step in 0..80) {
            val next = RoundListMotion.scrollFraction(step / 10f, step / 10f + 2f, 10)
            assertTrue(next >= last && abs(next - last) < 0.02f)
            last = next
        }
    }
}
