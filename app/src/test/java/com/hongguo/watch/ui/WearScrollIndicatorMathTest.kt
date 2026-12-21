package com.hongguo.watch.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WearScrollIndicatorMathTest {
    @Test
    fun geometryFollowsWearM3StrokeWidthAndAdaptiveChordSweep() {
        assertNull(WearScrollIndicatorMath.computeGeometry(0, 454, 2f))
        assertNull(WearScrollIndicatorMath.computeGeometry(454, 454, 0f))

        val small = WearScrollIndicatorMath.computeGeometry(384, 384, 2f)!! // 192dp
        assertEquals(10f, small.strokeWidthPx, 0.001f) // 5dp * 2
        assertEquals(188f, small.outerRadiusPx, 0.001f) // 192 - 2dp*2
        assertEquals(183f, small.drawRadiusPx, 0.001f)
        assertTrue(small.totalSweepDeg in 34f..37f)

        val large = WearScrollIndicatorMath.computeGeometry(454, 454, 2f)!! // 227dp >= 225dp
        assertEquals(12f, large.strokeWidthPx, 0.001f) // 6dp * 2
        assertEquals(223f, large.outerRadiusPx, 0.001f) // 227 - 2dp*2
        assertEquals(217f, large.drawRadiusPx, 0.001f)
        assertTrue(large.totalSweepDeg in 29f..32f)
        assertTrue(large.totalSweepDeg < small.totalSweepDeg)
    }

    @Test
    fun topAndBottomEndpointsLeaveZeroFloatingDots() {
        val geo = WearScrollIndicatorMath.computeGeometry(454, 454, 2f)!!

        val atTop = WearScrollIndicatorMath.computeLayout(geo, position = 0f, sizeFraction = 0.45f)
        assertEquals(WearScrollIndicatorMath.Segment.None, atTop.topTrack)
        assertTrue(atTop.thumb is WearScrollIndicatorMath.Segment.Arc)
        assertTrue(atTop.bottomTrack is WearScrollIndicatorMath.Segment.Arc)

        val atBottom = WearScrollIndicatorMath.computeLayout(geo, position = 1f, sizeFraction = 0.45f)
        assertTrue(atBottom.topTrack is WearScrollIndicatorMath.Segment.Arc)
        assertTrue(atBottom.thumb is WearScrollIndicatorMath.Segment.Arc)
        assertEquals(WearScrollIndicatorMath.Segment.None, atBottom.bottomTrack)
    }

    @Test
    fun tinyTrackSweepRendersSmoothlyShrinkingAndFadingDotBeforeBecomingArc() {
        val geo = WearScrollIndicatorMath.computeGeometry(454, 454, 2f)!!
        val size = 0.50f
        var prevRadius = 0f
        var sawDot = false
        var sawArc = false
        for (step in 1..40) {
            val pos = step / 100f
            val top = WearScrollIndicatorMath.computeLayout(geo, position = pos, sizeFraction = size).topTrack
            when (top) {
                is WearScrollIndicatorMath.Segment.Dot -> {
                    sawDot = true
                    assertTrue(top.radiusFactor in 0f..1f)
                    assertEquals(top.radiusFactor, top.alphaFactor, 0.0001f)
                    assertTrue(top.radiusFactor >= prevRadius)
                    prevRadius = top.radiusFactor
                }
                is WearScrollIndicatorMath.Segment.Arc -> {
                    sawArc = true
                    assertTrue(top.sweepAngleDeg >= 0f)
                }
                WearScrollIndicatorMath.Segment.None -> Unit
            }
        }
        assertTrue("Expected Dot phase when top sweep <= gapSweep", sawDot)
        assertTrue("Expected Arc phase once top sweep > gapSweep", sawArc)
    }

    @Test
    fun middlePositionDrawsThreeSeparatedArcsWithExactGap() {
        val geo = WearScrollIndicatorMath.computeGeometry(454, 454, 2f)!!
        val layout = WearScrollIndicatorMath.computeLayout(geo, position = 0.5f, sizeFraction = 0.35f)
        val top = layout.topTrack as WearScrollIndicatorMath.Segment.Arc
        val thumb = layout.thumb as WearScrollIndicatorMath.Segment.Arc
        val bottom = layout.bottomTrack as WearScrollIndicatorMath.Segment.Arc

        val gapTopToThumb = thumb.startAngleDeg - (top.startAngleDeg + top.sweepAngleDeg)
        val gapThumbToBottom = bottom.startAngleDeg - (thumb.startAngleDeg + thumb.sweepAngleDeg)
        assertEquals(geo.gapSweepDeg, gapTopToThumb, 0.01f)
        assertEquals(geo.gapSweepDeg, gapThumbToBottom, 0.01f)
    }

    @Test
    fun rtlMirrorsCenterToLeftBezelAndInvertsScrollDirection() {
        val geo = WearScrollIndicatorMath.computeGeometry(454, 454, 2f)!!
        val rtlAtTop = WearScrollIndicatorMath.computeLayout(geo, position = 0f, sizeFraction = 0.4f, isRtl = true)
        assertEquals(WearScrollIndicatorMath.Segment.None, rtlAtTop.bottomTrack)
        val thumb = rtlAtTop.thumb as WearScrollIndicatorMath.Segment.Arc
        assertTrue(thumb.startAngleDeg > 150f && thumb.startAngleDeg < 210f)
    }

    @Test
    fun sizeFractionClampsToNative30To70RangeAndCompressesOnOverscroll() {
        assertEquals(0.30f, WearScrollIndicatorMath.clampSizeFraction(0.05f), 0.0001f)
        assertEquals(0.30f, WearScrollIndicatorMath.clampSizeFraction(Float.NaN), 0.0001f)
        assertEquals(0.52f, WearScrollIndicatorMath.clampSizeFraction(0.52f), 0.0001f)
        assertEquals(0.70f, WearScrollIndicatorMath.clampSizeFraction(0.95f), 0.0001f)

        val rest = WearScrollIndicatorMath.compressForOverscroll(0.50f, 0f)
        val pulled = WearScrollIndicatorMath.compressForOverscroll(0.50f, 1f)
        assertEquals(0.50f, rest, 0.0001f)
        assertEquals(0.40f, pulled, 0.001f)
    }

    @Test
    fun quantizePositionPreservesExactEndpointsAndIsMonotonic() {
        assertEquals(0f, WearScrollIndicatorMath.quantizePosition(0f, 120f), 0f)
        assertEquals(0f, WearScrollIndicatorMath.quantizePosition(-0.2f, 120f), 0f)
        assertEquals(1f, WearScrollIndicatorMath.quantizePosition(1f, 120f), 0f)
        assertEquals(1f, WearScrollIndicatorMath.quantizePosition(1.3f, 120f), 0f)
        var last = 0f
        for (i in 0..200) {
            val q = WearScrollIndicatorMath.quantizePosition(i / 200f, 120f)
            assertNotNull(q)
            assertTrue(q >= last)
            last = q
        }
        assertEquals(1f, last, 0f)
    }

    @Test
    fun linearGeometryAdaptsStrokeWidthCapsHeightAndMirrorsForRtl() {
        assertNull(WearScrollIndicatorMath.computeLinearGeometry(0, 440, 2f))
        assertNull(WearScrollIndicatorMath.computeLinearGeometry(360, 440, 0f))

        val small = WearScrollIndicatorMath.computeLinearGeometry(360, 440, 2f)!! // 180dp < 225dp
        assertEquals(9f, small.strokeWidthPx, 0.001f) // 4.5dp * 2
        assertEquals(15f, small.gapSpanPx, 0.001f) // (4.5 + 3)dp * 2
        assertEquals(351.5f, small.centerX, 0.001f) // 360 - 2dp*2 - 4.5
        assertEquals(115f, small.trackHeightPx, 0.001f) // 50dp*2 + 15
        assertEquals(162.5f, small.topY, 0.001f)

        val large = WearScrollIndicatorMath.computeLinearGeometry(450, 502, 2f)!! // 225dp >= 225dp
        assertEquals(10f, large.strokeWidthPx, 0.001f) // 5dp * 2
        assertEquals(441f, large.centerX, 0.001f) // 450 - 2dp*2 - 5

        val rtl = WearScrollIndicatorMath.computeLinearGeometry(450, 502, 2f, isRtl = true)!!
        assertEquals(9f, rtl.centerX, 0.001f) // 2dp*2 + 5

        val shortScreen = WearScrollIndicatorMath.computeLinearGeometry(360, 180, 2f)!!
        assertTrue(shortScreen.trackHeightPx <= 180f * 0.48f + 0.001f)
    }

    @Test
    fun linearEndpointsLeaveZeroFloatingDotsAndShrinkDotSmoothlyToLine() {
        val geo = WearScrollIndicatorMath.computeLinearGeometry(368, 448, 2f)!!

        val atTop = WearScrollIndicatorMath.computeLinearLayout(geo, position = 0f, sizeFraction = 0.45f)
        assertEquals(WearScrollIndicatorMath.LinearSegment.None, atTop.topTrack)
        assertTrue(atTop.thumb is WearScrollIndicatorMath.LinearSegment.Line)
        assertTrue(atTop.bottomTrack is WearScrollIndicatorMath.LinearSegment.Line)

        val atBottom = WearScrollIndicatorMath.computeLinearLayout(geo, position = 1f, sizeFraction = 0.45f)
        assertTrue(atBottom.topTrack is WearScrollIndicatorMath.LinearSegment.Line)
        assertTrue(atBottom.thumb is WearScrollIndicatorMath.LinearSegment.Line)
        assertEquals(WearScrollIndicatorMath.LinearSegment.None, atBottom.bottomTrack)

        var prevRadius = 0f
        var sawDot = false
        var sawLine = false
        for (step in 1..40) {
            val pos = step / 100f
            val top = WearScrollIndicatorMath.computeLinearLayout(geo, position = pos, sizeFraction = 0.50f).topTrack
            when (top) {
                is WearScrollIndicatorMath.LinearSegment.Dot -> {
                    sawDot = true
                    assertTrue(top.radiusFactor in 0f..1f)
                    assertEquals(top.radiusFactor, top.alphaFactor, 0.0001f)
                    assertTrue(top.radiusFactor >= prevRadius)
                    prevRadius = top.radiusFactor
                }
                is WearScrollIndicatorMath.LinearSegment.Line -> {
                    sawLine = true
                    assertTrue(top.endY >= top.startY)
                }
                WearScrollIndicatorMath.LinearSegment.None -> Unit
            }
        }
        assertTrue("Expected Dot phase when top span <= gapSpanPx", sawDot)
        assertTrue("Expected Line phase once top span > gapSpanPx", sawLine)
    }

    @Test
    fun linearMiddlePositionSeparatesThreeSegmentsByExactGap() {
        val geo = WearScrollIndicatorMath.computeLinearGeometry(368, 448, 2f)!!
        val layout = WearScrollIndicatorMath.computeLinearLayout(geo, position = 0.5f, sizeFraction = 0.35f)
        val top = layout.topTrack as WearScrollIndicatorMath.LinearSegment.Line
        val thumb = layout.thumb as WearScrollIndicatorMath.LinearSegment.Line
        val bottom = layout.bottomTrack as WearScrollIndicatorMath.LinearSegment.Line

        assertEquals(geo.gapSpanPx, thumb.startY - top.endY, 0.01f)
        assertEquals(geo.gapSpanPx, bottom.startY - thumb.endY, 0.01f)
    }
}
