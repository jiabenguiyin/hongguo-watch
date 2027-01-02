package com.hongguo.watch.audio

import androidx.media3.common.C
import androidx.media3.common.Player
import com.hongguo.watch.upstream.MediaRangeFormatException
import com.hongguo.watch.upstream.MediaRangeHttpException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.EOFException
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InterruptedIOException
import java.net.ProtocolException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLHandshakeException

class AudiobookPlaybackPolicyTest {
    private val loading = AudiobookPlaybackState(isLoading = true)
    private val none = Player.PLAYBACK_SUPPRESSION_REASON_NONE
    private val focus = Player.PLAYBACK_SUPPRESSION_REASON_TRANSIENT_AUDIO_FOCUS_LOSS

    @Test
    fun readyAndRebufferNeverExposeAnIntermediatePause() {
        var state = loading
        for (step in listOf(Player.STATE_BUFFERING, Player.STATE_READY, Player.STATE_BUFFERING, Player.STATE_READY)) {
            state = state.withPlayerState(step, true, none)
            assertTrue(state.playbackRequested)
            assertEquals(step == Player.STATE_READY, state.isPlaying)
            assertEquals(step == Player.STATE_BUFFERING, state.isLoading)
            assertFalse(state.waitingForFocus)
        }
    }

    @Test
    fun losingFocusTemporarilyKeepsTheServiceAndTimerWithoutAdvancingTheUi() {
        val playing = loading.copy(sleepMode = AudiobookSleepMode.MIN_15, sleepDeadlineMs = 5678L)
            .withPlayerState(Player.STATE_READY, true, none)
        val waiting = playing.withPlayerState(Player.STATE_READY, true, focus)
        assertTrue(waiting.playbackRequested)
        assertTrue(waiting.waitingForFocus)
        assertFalse(waiting.isPlaying)
        assertFalse(waiting.isLoading)
        assertEquals(5678L, waiting.sleepDeadlineMs)
        assertEquals(playing, waiting.withPlayerState(Player.STATE_READY, true, none))
    }

    @Test
    fun pausingDuringFocusLossOrBufferingWinsOverLaterReadyCallbacks() {
        for (step in listOf(Player.STATE_BUFFERING, Player.STATE_READY)) {
            val pending = loading.withPlayerState(step, true, focus)
            assertTrue(pending.playbackRequested)
            val paused = pending.withPlayerState(step, false, focus)
            assertFalse(paused.playbackRequested)
            assertFalse(paused.withPlayerState(Player.STATE_READY, false, none).playbackRequested)
        }
    }

    @Test
    fun terminalOrUnsupportedOutputStatesAreNotActivePlayback() {
        for (state in listOf(Player.STATE_IDLE, Player.STATE_ENDED)) {
            assertFalse(loading.withPlayerState(state, true, none).playbackRequested)
        }
        assertFalse(loading.withPlayerState(Player.STATE_READY, true, 99).playbackRequested)
    }

    @Test
    fun transientStreamErrorsHaveBoundedBackoff() {
        for (error in listOf(
            UnknownHostException(), SocketTimeoutException(), SocketException(), EOFException(),
            IOException("stream closed", EOFException()), IOException(IOException(SocketException())),
        )) {
            val delays = (1..6).map { AudiobookLoadErrorPolicy.delayFor(error, it, 0L) }
            assertEquals(listOf(1000L, 2000L, 4000L, 8000L, 12000L, C.TIME_UNSET), delays)
            assertEquals(C.TIME_UNSET, AudiobookLoadErrorPolicy.delayFor(error, 1, C.TIME_UNSET))
        }
    }

    @Test
    fun chapterOpeningRetriesUseASharedTimeAndAttemptBudget() {
        val error = IOException("interrupted response", EOFException())
        val retries = (1..5).map { AudiobookLoadErrorPolicy.openingDelayMs(error, it, 0) }
        assertEquals(listOf(1_000L, 2_000L, 4_000L, 8_000L, null), retries)
        assertEquals(null, AudiobookLoadErrorPolicy.openingDelayMs(error, 1, 24_100))
        assertEquals(1_000L, AudiobookLoadErrorPolicy.openingDelayMs(error, 1, 24_000))
    }

    @Test
    fun malformedDataAndHttpResponsesDoNotGetAdditionalRetries() {
        for (error in listOf(
            FileNotFoundException(), MediaRangeFormatException(), MediaRangeHttpException(403),
            ProtocolException().apply { initCause(EOFException()) },
            SSLHandshakeException("test").apply { initCause(SocketException()) },
            InterruptedIOException(), IOException("cancelled"),
            MediaRangeHttpException(404), MediaRangeHttpException(429),
        )) {
            assertEquals(null, AudiobookLoadErrorPolicy.openingDelayMs(error, 1, 0))
            assertEquals(500L, AudiobookLoadErrorPolicy.delayFor(error, 2, 500L))
            assertEquals(C.TIME_UNSET, AudiobookLoadErrorPolicy.delayFor(error, 4, 500L))
        }
    }
}
