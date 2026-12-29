package com.hongguo.watch.ui

import com.hongguo.watch.upstream.EpisodeComment
import com.hongguo.watch.upstream.EpisodeComments
import com.hongguo.watch.upstream.TimedComments
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.roundToInt

class CommentUiFormatTest {
    @Test fun classifyCommentFailuresWithoutTreatingCancellationAsAWriteFailure() {
        val cancelled = kotlinx.coroutines.CancellationException("left")
        org.junit.Assert.assertSame(cancelled, runCatching { CommentUiFormat.writeFailure(cancelled) }.exceptionOrNull())
        val expired = com.hongguo.watch.data.redfruit.RedfruitCloudException("expired", httpStatus = 401)
        val limited = com.hongguo.watch.data.redfruit.RedfruitCloudException("limited", httpStatus = 429)
        assertEquals(CommentUiFormat.WriteFailure.SESSION, CommentUiFormat.writeFailure(expired))
        assertEquals(CommentUiFormat.WriteFailure.LIMITED, CommentUiFormat.writeFailure(limited))
        assertEquals(CommentUiFormat.WriteFailure.NETWORK,
            CommentUiFormat.writeFailure(java.net.UnknownHostException()))
        assertEquals(CommentUiFormat.WriteFailure.SERVICE,
            CommentUiFormat.writeFailure(IllegalStateException("rejected")))
    }

    @Test
    fun watchDiscussionKeepsTheListAndHeaderInsideRoundedCorners() {
        for ((width, height) in listOf(320 to 320, 372 to 430, 378 to 496, 502 to 408, 454 to 454)) {
            val edge = minOf(width, height)
            val density = edge / 248f
            for (radius in listOf(0, edge / 10, edge / 3, edge / 2)) {
                for (custom in listOf(-1, 0, 2, 10, 20)) {
                    val inset = WatchDisplayGeometry.preferredInsets(
                        width, height, density, density, false, true, custom, custom,
                    )
                    val sheet = CommentUiFormat.watchSheet(
                        width, height, density, inset, radius, radius, 0,
                        automaticEnds = custom < 0, toolbarHeight = (38 * density).roundToInt(),
                    )
                    val actualRadius = WatchDisplayGeometry.rectangularRadius(edge, radius)
                    val top = height - sheet.height
                    assertTrue(top >= inset.top && top > 0)
                    assertTrue(sheet.heading >= WatchDisplayGeometry.cornerSideInset(actualRadius, top))
                    assertTrue(sheet.side >= inset.horizontal)
                    assertTrue(sheet.end >= inset.vertical)
                    val card = (actualRadius - (15 * density).roundToInt()).coerceAtLeast(0)
                    assertTrue(sheet.end >= WatchDisplayGeometry.cornerSideInset(card, sheet.side))
                    assertTrue(sheet.height - sheet.end > 100 * density)
                }
            }
        }
    }

    @Test
    fun squarePanelKeepsTappableInsetInsideTheList() {
        val inset = WatchDisplayGeometry.PreferredInsets(19, 19, .95f)
        val panel = CommentUiFormat.watchSheet(372, 430, 1.5f, inset, 0, 0, 0, true, 57)
        val withNavBar = CommentUiFormat.watchSheet(372, 430, 1.5f, inset, 0, 0, 64, true, 57)
        assertEquals(19, panel.side)
        assertTrue(panel.end in 32..44)
        assertEquals(64, withNavBar.end)
        assertEquals(70, 430 - panel.height)
        assertEquals(panel.height, withNavBar.height)
    }

    @Test
    fun formatCountCompactsLargeNumbers() {
        assertEquals("", CommentUiFormat.formatCount(0))
        assertEquals("", CommentUiFormat.formatCount(-5))
        assertEquals("42", CommentUiFormat.formatCount(42))
        assertEquals("9999", CommentUiFormat.formatCount(9_999))
        assertEquals("1.2万", CommentUiFormat.formatCount(12_345))
        assertEquals("10万", CommentUiFormat.formatCount(100_000))
    }

    @Test
    fun sheetListHeightFitsWatchLandscapeAndPortrait() {
        // CD_Watch_A 横屏：502x408 @ 1.5x（总高 272dp），留够顶栏和边距不超屏
        val landscapeH = CommentUiFormat.sheetListHeightPx(
            viewportHeightPx = 408,
            isLandscape = true,
            density = 1.5f,
        )
        assertTrue("landscape height $landscapeH should stay well under 408px", landscapeH in 180..300)
        assertTrue(landscapeH + (72 * 1.5f).toInt() <= 408)

        // CD_Watch_A 竖屏：408x502 @ 1.5x（总高 334dp）
        val portraitH = CommentUiFormat.sheetListHeightPx(
            viewportHeightPx = 502,
            isLandscape = false,
            density = 1.5f,
        )
        assertTrue("portrait height $portraitH should be comfortable", portraitH in 270..370)
        assertTrue(portraitH + (88 * 1.5f).toInt() <= 502)
    }

    @Test
    fun computeDiggTransitionHandlesLikeUnlikeAndDislike() {
        val base = EpisodeComment(
            id = "c1",
            author = "观众",
            content = "好看",
            createdEpochSec = 1_700_000_000L,
            diggCount = 10,
            userDigged = false,
            userDisliked = false,
        )

        val liked = CommentUiFormat.computeDiggTransition(base, like = true)
        assertEquals(true, liked.remoteAgree)
        assertTrue(liked.optimisticRow.userDigged)
        assertFalse(liked.optimisticRow.userDisliked)
        assertEquals(11L, liked.optimisticRow.diggCount)

        val unliked = CommentUiFormat.computeDiggTransition(liked.optimisticRow, like = false)
        assertEquals(false, unliked.remoteAgree)
        assertFalse(unliked.optimisticRow.userDigged)
        assertTrue(unliked.optimisticRow.userDisliked)
        assertEquals(10L, unliked.optimisticRow.diggCount)

        val localDislikeOff = CommentUiFormat.computeDiggTransition(unliked.optimisticRow, like = false)
        assertNull(localDislikeOff.remoteAgree)
        assertFalse(localDislikeOff.optimisticRow.userDisliked)
        assertEquals(10L, localDislikeOff.optimisticRow.diggCount)

        val relikeFromDislike = CommentUiFormat.computeDiggTransition(unliked.optimisticRow, like = true)
        assertEquals(true, relikeFromDislike.remoteAgree)
        assertTrue(relikeFromDislike.optimisticRow.userDigged)
        assertFalse(relikeFromDislike.optimisticRow.userDisliked)
        assertEquals(11L, relikeFromDislike.optimisticRow.diggCount)
    }

    @Test
    fun sanitizeTextStripsObjectReplacementChar() {
        assertEquals("@小果 好看", EpisodeComments.sanitizeText("@小果\uFFFC 好看"))
        assertEquals("@小果 好看", TimedComments.sanitizeText("@小果\uFFFC\uFFFC好看"))
    }
}
