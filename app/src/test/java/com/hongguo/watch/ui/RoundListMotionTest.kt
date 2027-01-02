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
    fun hxWatchCardsUseTheDialCenterAndKeepReadableWidthsAtTheDock() {
        val inset = RoundListMotion.dialInset(480, 244f / 160f)
        assertEquals(16, inset)
        fun width(y: Int) = (448 * RoundListMotion.arcScale(
            240f - inset, 448, 79, 26f, y - 240f, 140f, 1f,
        )).roundToInt()
        assertTrue(width(240) in 445..448)
        assertTrue(width(266) >= 435)
        assertTrue(width(330) in 390..405)
        assertTrue(width(370) >= 346)
        for (dy in 0..140) assertEquals(width(240 - dy), width(240 + dy))
    }

    @Test
    fun visibleRoundedCornersStayInsideTheDialAcrossSizesAndDensities() {
        for (diameter in listOf(280, 320, 360, 384, 410, 454, 480, 512, 600)) {
            for (dp in listOf(248, 260, 288, 308)) {
                val density = diameter.toFloat() / dp
                val inset = RoundListMotion.dialInset(diameter, density)
                val width = diameter - 2 * inset
                val radius = width / 2f
                val clip = diameter * .31f
                val height = (51 * density).roundToInt()
                assertTrue(inset >= density * (WearScrollIndicatorMath.EDGE_PADDING_DP +
                    WearScrollIndicatorMath.STROKE_WIDTH_LARGE_DP))
                for (corner in listOf(0f, 17 * density, height / 2f)) {
                    var previous = 1f
                    for (y in 0..clip.toInt()) {
                        val s = RoundListMotion.arcScale(radius, width, height, corner, y.toFloat(), clip, 1f)
                        assertTrue(s in .70f..1f)
                        if (y > 0) {
                            assertTrue(s <= previous + .00001f)
                            assertTrue(previous - s < .012f)
                        }
                        previous = s
                        val near = (y - height / 2f).coerceAtLeast(0f)
                        val depth = minOf(height.toFloat(), y + height / 2f)
                        val farCorner = kotlin.math.hypot(
                            (width / 2f - corner) * s, near + (depth - corner) * s,
                        ) + corner * s
                        val clippedEdge = kotlin.math.hypot(width / 2f * s, clip)
                        assertTrue(minOf(farCorner, clippedEdge) <= radius + .001f)
                    }
                }
            }
        }
    }

    @Test
    fun expansionRespectsManualMarginsCameraCutoutsAndScrollIndicator() {
        assertEquals(51, RoundListMotion.cardExpansion(480, 250f / 160, 67, 0, true))
        assertEquals(0, RoundListMotion.cardExpansion(480, 250f / 160, 67, 0, false))
        assertEquals(0, RoundListMotion.cardExpansion(480, 250f / 160, 67, 71, true))
        assertEquals(32, RoundListMotion.cardExpansion(480, 250f / 160, 67, 35, true))
        assertEquals(0, RoundListMotion.cardExpansion(0, 1f, 32, 0, true))
        for (size in listOf(280, 320, 360, 384, 410, 454, 466, 480, 512, 600)) {
            for (dp in listOf(192, 225, 248, 260, 308)) {
                val density = size.toFloat() / dp
                val ring = requireNotNull(WearScrollIndicatorMath.computeGeometry(size, size, density))
                val radius = size * .5f - RoundListMotion.dialInset(size, density)
                assertTrue(radius + 2f * density <= ring.outerRadiusPx - ring.strokeWidthPx + .001f)
                assertEquals(size * .5f, ring.centerY, .001f)
            }
        }
    }

    @Test
    fun settingsWithoutADockFollowTheArcAllTheWayToTheEdge() {
        val radius = 224f
        for (height in listOf(39, 69, 102, 160)) {
            var previous = 1f
            for (y in 0..340) {
                val s = RoundListMotion.arcScale(radius, 448, height, 24f, y.toFloat(), 240f, 1f)
                assertTrue(s in .05f..1f && s <= previous + .00001f)
                previous = s
                val fade = RoundListMotion.cardAlpha(s)
                assertTrue(fade in 0f..1f)
                if (fade <= 0f) continue
                val corner = minOf(height * .5f, 24f)
                val near = (y - height * .5f).coerceAtLeast(0f)
                val depth = minOf(height.toFloat(), y + height * .5f)
                val outer = kotlin.math.hypot((224f - corner) * s, near + (depth - corner) * s) + corner * s
                assertTrue(outer <= radius + .001f)
            }
        }
        assertEquals(1f, RoundListMotion.cardAlpha(1f), 0f)
        assertEquals(0f, RoundListMotion.cardAlpha(.05f), 0f)
    }

    @Test
    fun tallTextKeepsReadingWidthAndShortRecycledRowsGetTheirWidthBack() {
        assertEquals(51, RoundListMotion.readingInset(480, 448, 67, 650, 380))
        assertEquals(0, RoundListMotion.readingInset(480, 448, 67, 100, 380))
        assertEquals(0, RoundListMotion.readingInset(480, 346, 67, 650, 380))
        assertEquals(0, RoundListMotion.readingInset(480, 332, 67, 650, 380))
    }

    @Test
    fun conversationUsesTheVisibleChordInsteadOfTheWholePageInset() {
        val side = RoundListMotion.conversationSide(480, 110, 117, 1.75f)
        assertEquals(30, side)
        assertEquals(48, side + (10 * 1.75f).roundToInt())
        assertEquals(side, RoundListMotion.conversationSide(480, 117, 110, 1.75f))
        assertEquals(21, RoundListMotion.conversationSide(360, 85, 90, 1.38f))
        assertEquals(0, RoundListMotion.conversationSide(0, 0, 0, 1f))
    }

    @Test
    fun conversationClearsTheIndicatorAndBothEndsOfTheVisibleArea() {
        for (size in listOf(192, 240, 320, 360, 390, 412, 454, 466, 480, 502)) {
            for (dpWidth in listOf(240, 260, 280, 310)) {
                val density = size.toFloat() / dpWidth
                fun dp(v: Int) = (density * v).roundToInt()
                for (top in size / 7..size / 3 step 3) {
                    val bottom = size / 4
                    val side = RoundListMotion.conversationSide(size, top, bottom, density)
                    assertTrue(side >= RoundListMotion.dialInset(size, density))
                    assertTrue(size - 2 * side >= size * .69f)
                    for (edge in listOf(top, bottom)) {
                        val radius = size / 2
                        val edgeOfDial = WatchDisplayGeometry.cornerSideInset(radius, edge)
                        assertTrue(side + dp(8) >= edgeOfDial + dp(2))
                        val bubble = WatchDisplayGeometry.cornerSideInset(radius - dp(14), edge)
                        assertTrue(side >= bubble + dp(1))
                    }
                }
            }
        }
    }

    @Test
    fun tallPosterRowClearsBothSidesOfTheCenterWithAnAsymmetricToolbar() {
        val radius = 224f
        val height = 362
        val topClip = 80f
        val bottomClip = 240f
        var previous = 0f
        for (y in -180..180) {
            val scale = RoundListMotion.rowScale(radius, 448, height, 0f, y.toFloat(), topClip, bottomClip, 1f)
            if (previous > 0f) assertTrue(kotlin.math.abs(previous - scale) < .01f)
            val mirrored = RoundListMotion.rowScale(radius, 448, height, 0f, -y.toFloat(), bottomClip, topClip, 1f)
            assertEquals(scale, mirrored, .00001f)
            val upper = minOf(topClip, (height * .5f - y) * scale)
            val lower = minOf(bottomClip, (height * .5f + y) * scale)
            assertTrue(kotlin.math.hypot(224f * scale, maxOf(upper, lower)) <= radius + .001f)
            previous = scale
        }
        assertEquals(1f, RoundListMotion.rowScale(0f, 448, height, 0f, 0f, 0f, 0f, 1f), 0f)
    }

    @Test
    fun narrowListsKeepTheirRestingSizeButWideCardsStillClearTheArc() {
        fun scale(width: Int, strength: Float) =
            RoundListMotion.arcScale(224f, width, 78, 26f, -110f, 140f, strength)
        assertEquals(1f, scale(300, 0f), .00001f)
        assertTrue(scale(300, 1f) in .9f..1f)
        assertTrue(scale(448, 0f) < .90f)
        assertEquals(scale(448, 0f), scale(448, 1f), .00001f)
        for (h in listOf(120, 200, 350, 480)) {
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
