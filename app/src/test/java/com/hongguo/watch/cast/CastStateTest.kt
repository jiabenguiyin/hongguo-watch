// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.cast

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CastStateTest {
    private val playing = CastState(CastProgress(0, 15_000, 80_000), playing = true)

    @Test fun pressingHomeOrSleepingKeepsTheEpisodeAndTheQueue() {
        assertTrue(playing.needsWake(visible = false))
        assertFalse(playing.needsWake(visible = true))
        assertEquals(CastCompletion.NEXT, afterCastEpisode(true, false, false, false))
        assertEquals(CastCompletion.NEXT, afterCastEpisode(true, false, false, true))
        assertEquals(CastCompletion.NEXT, afterCastEpisode(true, false, true, false))
    }

    @Test fun pausedAndClosingCastsDoNotHoldTheCpu() {
        val paused = playing.copy(playing = false)
        assertTrue(paused.canControl)
        assertFalse(paused.needsWake(false))
        assertFalse(playing.copy(closing = true).needsWake(false))
        assertFalse(paused.copy(completed = true).needsWake(false))
        assertTrue(CastState(loadingIndex = 0).needsWake(false))
        assertFalse(CastState(loadingIndex = 0).canControl)
        assertFalse(playing.copy(sending = true).canControl)
        assertFalse(playing.copy(closing = true).canControl)
    }

    @Test fun backgroundObeysTimerAndEndOfSeriesWithoutLeavingAnIdleService() {
        assertEquals(CastCompletion.END, afterCastEpisode(true, true, false, false))
        assertEquals(CastCompletion.END, afterCastEpisode(false, false, false, false))
        assertEquals(CastCompletion.HOLD, afterCastEpisode(true, true, true, false))
        assertEquals(CastCompletion.HOLD, afterCastEpisode(true, false, true, true))
        assertEquals(CastCompletion.HOLD, afterCastEpisode(false, false, true, false))
    }

    @Test fun foregroundSyncIsFasterAndBackgroundCadenceStaysUnchanged() {
        assertEquals(1000L, playing.pollDelayMs(true))
        assertEquals(1250L, playing.copy(playing = false).pollDelayMs(true))
        assertEquals(8000L, playing.copy(playing = false).pollDelayMs(false))
        assertEquals(4000L, playing.pollDelayMs(false))
        assertTrue(playing.copy(playing = false, switchingQuality = true).needsWake(false))
        val tail = playing.copy(progress = CastProgress(0, 79_000, 80_000))
        assertEquals(800L, tail.pollDelayMs(false))
        val beforeReset = playing.copy(progress = CastProgress(0, 76_000, 80_000))
        assertEquals(1000L, beforeReset.pollDelayMs(false))
        assertEquals(350L, beforeReset.pollDelayMs(false, elapsedSinceQueryStarted = 1600L))
        val unknown = playing.copy(progress = CastProgress(0, 0, 0))
        assertEquals(4000L, unknown.pollDelayMs(false))
    }

    @Test fun switchingToBackgroundDuringHistoryWriteKeepsWakeUntilNextDecision() {
        val tail = playing.copy(playing = false, completed = true, decidingNext = true)
        assertFalse(tail.canControl)
        assertTrue(tail.needsWake(visible = false))
        assertTrue(tail.copy(loadingIndex = 1, completed = false, decidingNext = false).needsWake(false))
        assertFalse(tail.copy(decidingNext = false).needsWake(false))
        assertFalse(tail.copy(closing = true).needsWake(false))
    }
}
