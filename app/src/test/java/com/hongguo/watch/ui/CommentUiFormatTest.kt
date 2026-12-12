package com.hongguo.watch.ui

import com.hongguo.watch.upstream.EpisodeComment
import com.hongguo.watch.upstream.EpisodeComments
import com.hongguo.watch.upstream.TimedComments
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CommentUiFormatTest {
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
