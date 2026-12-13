// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlayerSleepTimerTest {
    @Test
    fun speedBoostStepsUpFor2xAndNeverSlowsDown3x() {
        assertEquals(2.0f, PlayerSpeedBoostPolicy.boostTarget(0.75f))
        assertEquals(2.0f, PlayerSpeedBoostPolicy.boostTarget(1.0f))
        assertEquals(2.0f, PlayerSpeedBoostPolicy.boostTarget(1.5f))
        assertEquals(3.0f, PlayerSpeedBoostPolicy.boostTarget(2.0f))
        assertEquals(3.0f, PlayerSpeedBoostPolicy.boostTarget(3.0f))
    }

    @Test
    fun minuteTimerTracksRemainingAndExpires() {
        var now = 10_000L
        val timer = PlayerSleepTimer(nowMs = { now })
        assertEquals(PlayerSleepTimer.Mode.OFF, timer.mode())
        assertFalse(timer.isTimeExpired())

        timer.setMode(PlayerSleepTimer.Mode.MINUTES_15)
        assertEquals(15, timer.remainingMinutes())
        now += 14L * 60_000L + 1_000L
        assertEquals(1, timer.remainingMinutes())
        assertFalse(timer.isTimeExpired())

        now += 60_000L
        assertTrue(timer.isTimeExpired())
        timer.clear()
        assertEquals(PlayerSleepTimer.Mode.OFF, timer.mode())
        assertFalse(timer.isTimeExpired())
    }

    @Test
    fun afterEpisodeConsumesOnceAndResets() {
        val timer = PlayerSleepTimer(nowMs = { 0L })
        timer.setMode(PlayerSleepTimer.Mode.AFTER_EPISODE)
        assertFalse(timer.isTimeExpired())
        assertTrue(timer.consumeEpisodeCompletionStop())
        assertEquals(PlayerSleepTimer.Mode.OFF, timer.mode())
        assertFalse(timer.consumeEpisodeCompletionStop())
    }
}
