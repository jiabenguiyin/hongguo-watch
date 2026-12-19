// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.player

import com.hongguo.watch.audio.AudiobookPlaybackController
import com.hongguo.watch.data.SharedHttpClients
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class PlayerPowerPolicyTest {
    @Test
    fun progressTickScalesDownWhenControlsHiddenPausedOrScreenOff() {
        assertEquals(
            PlayerPowerPolicy.FOREGROUND_CONTROLS_TICK_MS,
            PlayerPowerPolicy.progressTickDelayMs(
                foreground = true,
                controlsVisible = true,
                locked = false,
                activelyPlaying = true,
            ),
        )
        assertEquals(
            PlayerPowerPolicy.FOREGROUND_IDLE_TICK_MS,
            PlayerPowerPolicy.progressTickDelayMs(
                foreground = true,
                controlsVisible = false,
                locked = false,
                activelyPlaying = true,
            ),
        )
        assertEquals(
            PlayerPowerPolicy.FOREGROUND_IDLE_TICK_MS,
            PlayerPowerPolicy.progressTickDelayMs(
                foreground = true,
                controlsVisible = true,
                locked = true,
                activelyPlaying = true,
            ),
        )
        assertEquals(
            PlayerPowerPolicy.FOREGROUND_IDLE_TICK_MS,
            PlayerPowerPolicy.progressTickDelayMs(
                foreground = true,
                controlsVisible = true,
                locked = false,
                activelyPlaying = false,
            ),
        )
        assertEquals(
            PlayerPowerPolicy.SCREEN_OFF_CONTINUE_TICK_MS,
            PlayerPowerPolicy.progressTickDelayMs(
                foreground = false,
                controlsVisible = false,
                locked = false,
                activelyPlaying = true,
            ),
        )
    }

    @Test
    fun backgroundWithoutScreenOffContinueStopsProgressLoop() {
        assertFalse(PlayerPowerPolicy.shouldRunProgressLoopInStop(continueScreenOff = false))
        assertTrue(PlayerPowerPolicy.shouldRunProgressLoopInStop(continueScreenOff = true))
    }

    @Test
    fun seekWidgetsUpdateOnlyWhenVisibleAndUnlocked() {
        assertTrue(PlayerPowerPolicy.shouldUpdateFullSeekWidgets(foreground = true, controlsVisible = true, locked = false))
        assertFalse(PlayerPowerPolicy.shouldUpdateFullSeekWidgets(foreground = true, controlsVisible = false, locked = false))
        assertFalse(PlayerPowerPolicy.shouldUpdateFullSeekWidgets(foreground = false, controlsVisible = true, locked = false))

        assertTrue(PlayerPowerPolicy.shouldUpdateMiniProgress(foreground = true, controlsVisible = false, locked = false))
        assertFalse(PlayerPowerPolicy.shouldUpdateMiniProgress(foreground = true, controlsVisible = false, locked = true))
        assertFalse(PlayerPowerPolicy.shouldUpdateMiniProgress(foreground = true, controlsVisible = true, locked = false))
        assertFalse(PlayerPowerPolicy.shouldUpdateMiniProgress(foreground = false, controlsVisible = false, locked = false))
    }

    @Test
    fun danmakuWakeDelayRespectsPlaybackSpeedAndBounds() {
        assertEquals(16L, PlayerPowerPolicy.danmakuWakeDelayMs(0L, 1.0f))
        assertEquals(1_000L, PlayerPowerPolicy.danmakuWakeDelayMs(1_000L, 1.0f))
        assertEquals(500L, PlayerPowerPolicy.danmakuWakeDelayMs(1_000L, 2.0f))
        assertEquals(PlayerPowerPolicy.DANMAKU_MAX_WAKE_DELAY_MS, PlayerPowerPolicy.danmakuWakeDelayMs(10_000L, 1.0f))
    }

    @Test
    fun audiobookTickerStopsWhenPausedAndSlowsDownWithoutVisibleUi() {
        assertNull(AudiobookPlaybackController.tickerIntervalMs(isPlaying = false, hasVisibleUiObserver = true))
        assertNull(AudiobookPlaybackController.tickerIntervalMs(isPlaying = false, hasVisibleUiObserver = false))
        assertEquals(
            AudiobookPlaybackController.UI_TICK_INTERVAL_MS,
            AudiobookPlaybackController.tickerIntervalMs(isPlaying = true, hasVisibleUiObserver = true),
        )
        assertEquals(
            AudiobookPlaybackController.HISTORY_SAVE_INTERVAL_MS,
            AudiobookPlaybackController.tickerIntervalMs(isPlaying = true, hasVisibleUiObserver = false),
        )
    }

    @Test
    fun sharedHttpClientsReuseDispatcherAndConnectionPool() {
        val c1 = SharedHttpClients.newBuilder().build()
        val c2 = SharedHttpClients.newBuilder().build()
        assertSame(SharedHttpClients.base.dispatcher, c1.dispatcher)
        assertSame(c1.dispatcher, c2.dispatcher)
        assertSame(SharedHttpClients.base.connectionPool, c1.connectionPool)
        assertSame(c1.connectionPool, c2.connectionPool)
    }
}
