// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.cast

import org.junit.Assert.assertEquals
import org.junit.Test

class CastEndTrackerTest {
    private val duration = 96_000L

    private fun CastEndTracker.step(
        state: String, position: Long?, now: Long, wasPlaying: Boolean = true, seeking: Boolean = false,
        stateAt: Long? = null,
    ) = observe(TvPosition(state, position, duration, stateAt), wasPlaying, duration, now, seeking)

    @Test fun confirmedNaturalStopAtEndAdvancesEvenWithOrdinaryEarlierPoll() {
        val end = CastEndTracker()
        end.step("PLAYING", 91_000L, 100L)
        assertEquals(CastEndObservation.VERIFY_STOP, end.step("STOPPED", 96_000L, 5_400L))
        assertEquals(CastEndObservation.EPISODE_FINISHED, end.step("STOPPED", 96_000L, 5_800L))
    }

    @Test fun backgroundTailSampleMakesTimedResetCountWithoutWideningNearEndWindow() {
        val end = CastEndTracker()
        end.step("PLAYING", 91_000L, 100L)
        val active = CastState(CastProgress(0, 91_000L, duration), playing = true)
        assertEquals(350L, active.pollDelayMs(visible = false, elapsedSinceQueryStarted = 1550L))
        end.step("PLAYING", 93_000L, 2250L)
        assertEquals(CastEndObservation.VERIFY_STOP, end.step("STOPPED", 0L, 5450L))
        assertEquals(CastEndObservation.EPISODE_FINISHED, end.step("NO_MEDIA_PRESENT", null, 5900L))
    }

    @Test fun oneTransientStoppedOrMixedZeroDoesNotCloseTheCast() {
        val end = CastEndTracker()
        end.step("PLAYING", 93_000L, 100L)
        assertEquals(CastEndObservation.VERIFY_STOP, end.step("STOPPED", 0L, 900L))
        assertEquals(CastEndObservation.ACTIVE, end.step("PLAYING", 94_000L, 1250L))
        assertEquals(CastEndObservation.ACTIVE, end.step("PLAYING", 0L, 3150L))
        assertEquals(CastEndObservation.VERIFY_STOP, end.step("STOPPED", 0L, 3350L))
        assertEquals(CastEndObservation.EPISODE_FINISHED, end.step("STOPPED", 0L, 3750L))
    }

    @Test fun userStopMidwayOrNearTailDoesNotAdvance() {
        for (position in listOf(27_000L, 94_000L)) {
            val end = CastEndTracker()
            end.step("PLAYING", position - 500L, 100L)
            assertEquals(CastEndObservation.VERIFY_STOP, end.step("STOPPED", position, 550L))
            assertEquals(CastEndObservation.EXTERNAL_STOP, end.step("STOPPED", position, 900L))
        }
    }

    @Test fun earlyZeroCanNotBecomeNaturalJustBecauseConfirmationIsLate() {
        val end = CastEndTracker()
        end.step("PLAYING", 93_000L, 100L)
        // The follow-up GetPositionInfo finished after the predicted end, but actual
        // transport STOPPED was received early. Its first timestamp must win.
        assertEquals(CastEndObservation.VERIFY_STOP, end.step("STOPPED", 0L, 3400L, stateAt = 1200L))
        assertEquals(CastEndObservation.EXTERNAL_STOP, end.step("STOPPED", 0L, 3950L))
    }

    @Test fun pausedOrNewSeekCannotReusePriorCompletionEvidence() {
        val paused = CastEndTracker()
        paused.step("PLAYING", 94_000L, 100L)
        paused.step("PAUSED_PLAYBACK", 94_000L, 700L)
        assertEquals(CastEndObservation.VERIFY_STOP, paused.step("STOPPED", 0L, 2450L, wasPlaying = false))
        assertEquals(CastEndObservation.EXTERNAL_STOP, paused.step("STOPPED", 0L, 3000L, wasPlaying = false))
        val seek = CastEndTracker()
        seek.step("PLAYING", 94_000L, 100L)
        assertEquals(CastEndObservation.ACTIVE, seek.step("STOPPED", 0L, 2600L, seeking = true))
        assertEquals(CastEndObservation.VERIFY_STOP, seek.step("STOPPED", 0L, 3400L))
        assertEquals(CastEndObservation.EXTERNAL_STOP, seek.step("STOPPED", 0L, 3800L))
    }

    @Test fun confirmedNoEvidenceStillClosesAndDoesNotInventAnotherItem() {
        val end = CastEndTracker()
        end.step("PLAYING", 88_000L, 100L)
        assertEquals(CastEndObservation.VERIFY_STOP, end.step("STOPPED", 0L, 8200L))
        assertEquals(CastEndObservation.EXTERNAL_STOP, end.step("STOPPED", 0L, 8600L))
        assertEquals(CastCompletion.END, afterCastEpisode(false, false, false, false))
        assertEquals(CastCompletion.END, afterCastEpisode(true, true, false, false))
    }
}
