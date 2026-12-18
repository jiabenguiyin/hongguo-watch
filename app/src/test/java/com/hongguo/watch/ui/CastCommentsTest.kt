package com.hongguo.watch.ui

import com.hongguo.watch.cast.CastExit
import com.hongguo.watch.cast.CastProgress
import com.hongguo.watch.cast.CastState
import com.hongguo.watch.data.model.Episode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CastCommentsTest {
    private val queue = listOf(
        Episode("e0", 9, seriesId = "s", seriesTitle = "series"),
        Episode("e1", 10, seriesId = "s", seriesTitle = "series"),
    )

    @Test fun selectsConfirmedTvEpisodeRatherThanPositionOrLocalPlayer() {
        val first = CastState(progress = CastProgress(0, 1, 100))
        val a = CastCommentEpisode("s", "e0", 9)
        assertEquals(a, castCommentEpisode(first, queue))
        assertEquals(a, castCommentEpisode(first.copy(progress = CastProgress(0, 50, 100)), queue))
        assertNull(castCommentEpisode(first.copy(loadingIndex = 1), queue))
        assertEquals(CastCommentEpisode("s", "e1", 10),
            castCommentEpisode(first.copy(progress = CastProgress(1, 0, 100)), queue))
    }

    @Test fun normalEpisodeEndKeepsSheetAcrossAutomaticPlaybackChange() {
        val first = CastState(progress = CastProgress(0, 100, 100), completed = true, decidingNext = true)
        assertFalse(castCommentSessionDone(first))
        assertNull(castCommentEpisode(first, queue))
        val loading = first.copy(completed = false, decidingNext = false, loadingIndex = 1)
        assertFalse(castCommentSessionDone(loading))
        assertNull(castCommentEpisode(loading, queue))
        assertEquals("e1", castCommentEpisode(loading.copy(loadingIndex = null,
            progress = CastProgress(1, 0, 100)), queue)?.episodeId)
        assertTrue(castCommentSessionDone(first.copy(decidingNext = false)))
    }

    @Test fun latePageForOldEpisodeOrPreviouslyDismissedSheetCannotWin() {
        val gate = CastCommentPageGate()
        val a = CastCommentEpisode("s", "e0", 9)
        val b = CastCommentEpisode("s", "e1", 10)
        val old = gate.ticket()
        assertTrue(gate.accepts(old, a, a, a, true))
        assertFalse(gate.accepts(old, a, a, b, true))
        gate.invalidate()
        val next = gate.ticket()
        assertFalse(gate.accepts(old, a, b, b, true))
        assertTrue(gate.accepts(next, b, b, b, true))
        assertFalse(gate.accepts(next, b, b, b, false))
        gate.invalidate()
        assertFalse(gate.accepts(next, b, b, b, true))
    }

    @Test fun sessionEndOrBadIdentityDoesNotExposeStaleComments() {
        val s = CastState(progress = CastProgress(0, 2, 100))
        assertNull(castCommentEpisode(s.copy(completed = true), queue))
        assertNull(castCommentEpisode(s.copy(closing = true), queue))
        assertNull(castCommentEpisode(s.copy(exit = CastExit(false, true, null)), queue))
        assertNull(castCommentEpisode(s.copy(progress = CastProgress(5, 0, 0)), queue))
        assertNull(castCommentEpisode(s, listOf(queue[0].copy(id = ""))))
    }
}
