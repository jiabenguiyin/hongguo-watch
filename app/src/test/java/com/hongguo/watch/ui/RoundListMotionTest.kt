package com.hongguo.watch.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.roundToInt

class RoundListMotionTest {
    @Test
    fun rectangularRowsGrowAtTheEdgeAndStayFullSizeInTheReadingArea() {
        for (height in listOf(128, 189, 240, 320, 430, 502)) {
            var last = RoundListMotion.rectangularScale(height, height + 90, height, 1f, 1f)
            assertEquals(.76f, last, .001f)
            for (top in height downTo height / 2) {
                val current = RoundListMotion.rectangularScale(top, top + 90, height, 1f, 1f)
                assertTrue(current >= last && current - last < .01f)
                last = current
            }
            assertEquals(1f, last, 0f)
            assertEquals(1f, RoundListMotion.rectangularScale(-50, 2 * height, height, 1f, 1f), 0f)
            assertEquals(.85f, RoundListMotion.rectangularScale(-80, 0, height, 1f, 1f), .001f)
            assertEquals(1f, RoundListMotion.rectangularScale(-80, 0, height, 0f, 1f), 0f)
            assertEquals(1f, RoundListMotion.rectangularScale(height, height + 92, height, 1f, 0f), 0f)
        }
    }

    @Test
    fun rectangularAlphaAndTranslationFollowScaleAndKeepGridRowsAligned() {
        assertEquals(1f, RoundListMotion.rectangularAlpha(1f), 0f)
        assertEquals(0.56f, RoundListMotion.rectangularAlpha(0.76f), 0.001f)
        assertTrue(RoundListMotion.rectangularAlpha(0.5f) >= 0.54f)

        var prevAlpha = RoundListMotion.rectangularAlpha(0.76f)
        for (step in 77..100) {
            val alpha = RoundListMotion.rectangularAlpha(step / 100f)
            assertTrue(alpha >= prevAlpha && alpha <= 1f)
            prevAlpha = alpha
        }

        val height = 440
        assertEquals(0f, RoundListMotion.rectangularTranslationY(120, 220, height, 1f), 0f)
        val enteringShift = RoundListMotion.rectangularTranslationY(380, 480, height, 0.80f)
        val leavingShift = RoundListMotion.rectangularTranslationY(-40, 60, height, 0.88f)
        assertTrue(enteringShift < 0f)
        assertTrue(leavingShift > 0f)

        val leftCardScale = RoundListMotion.rectangularScale(360, 460, height, 1f, 1f)
        val rightCardScale = RoundListMotion.rectangularScale(360, 460, height, 1f, 1f)
        assertEquals(leftCardScale, rightCardScale, 0f)
        assertEquals(
            RoundListMotion.rectangularTranslationY(360, 460, height, leftCardScale),
            RoundListMotion.rectangularTranslationY(360, 460, height, rightCardScale),
            0f,
        )
    }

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
    fun loadedCommentsMoveTheIndicatorAndDoNotCountTheFooter() {
        val count = 20
        val from = RoundListMotion.rowAt(1, 0, -80, 80, count)
        val to = RoundListMotion.rowAt(3, 280, 240, 400, count)
        assertEquals(1.5f, from, .001f)
        assertEquals(3.25f, to, .001f)
        assertTrue(RoundListMotion.scrollFraction(from, to, count) > .08f)
        assertEquals(20f, RoundListMotion.rowAt(20, 290, 250, 310, count), 0f)
        assertEquals(1f, RoundListMotion.scrollFraction(18.2f, 20f, count), .001f)
        assertEquals(0f, RoundListMotion.rowAt(-1, 5, 0, 0, count), 0f)
        assertEquals(0f, RoundListMotion.rowAt(0, 5, 0, 0, 0), 0f)
    }

    @Test
    fun pagingDoesNotSendTheThumbBackwardWhenMoreRowsAreInserted() {
        val ahead = 23
        for (loaded in listOf(20, 40, 120, 680)) {
            val start = loaded - 4.7f
            val end = loaded - 2.85f
            val old = RoundListMotion.scrollFraction(start, end, loaded, ahead)
            val more = RoundListMotion.scrollFraction(start, end, loaded + 20, ahead)
            assertEquals(old, more, .00001f)
            assertTrue(RoundListMotion.scrollFraction(start + 1f, end + 1f, loaded + 20, ahead) > more)
        }
        assertEquals(1f, RoundListMotion.scrollFraction(18.5f, 20f, 20, 0), .00001f)
        assertTrue(RoundListMotion.scrollFraction(1.5f, 3f, 20, ahead) > .06f)
    }

    @Test
    fun variableHeightCommentsRemainContinuousAtRowBoundaries() {
        val bottom = RoundListMotion.rowAt(2, 143, 17, 143, 20)
        val top = RoundListMotion.rowAt(3, 143, 143, 456, 20)
        assertEquals(bottom, top, 0f)
        assertEquals(3f, top, 0f)
        assertTrue(RoundListMotion.rowAt(3, 144, 143, 456, 20) > top)
        assertEquals(3f, RoundListMotion.rowAt(3, 57, 143, 456, 20), 0f)
        assertEquals(4f, RoundListMotion.rowAt(3, 520, 143, 456, 20), 0f)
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
