// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.player

import com.hongguo.watch.data.SettingsStore
import org.junit.Assert.*
import org.junit.Test

class DefaultPlaybackSpeedTest {
    private val speeds = SettingsStore.SPEED_OPTIONS
    private fun at(speed: Float, ms: Long) = LongArray(speeds.size) { if (speeds[it] == speed) ms else 0L }

    @Test fun playerAndDefaultsUseTheSameSixSpeeds() {
        assertEquals(listOf(0.75f, 1f, 1.25f, 1.5f, 2f, 3f), speeds)
        assertEquals(listOf("3.0x", "2.0x", "1.5x", "1.25x", "1.0x", "0.75x"),
            speeds.asReversed().map(SettingsStore.Companion::formatSpeed))
    }

    @Test fun temporaryChangeDoesNotOverwriteAFixedDefaultOnNextOpen() {
        val defaults = VideoSpeedDefaults(DefaultSpeedMode.FIXED, last = 1f, fixed = 1.25f, recommended = null)
        val session = SpeedSession()
        assertEquals(1.25f, session.start(defaults))
        session.selected(1.5f)
        val adjusted = defaults.copy(last = 1.5f)
        assertEquals(1.25f, session.start(adjusted))
        assertEquals(1.25f, SpeedSession().start(adjusted))
        assertEquals(1.5f, session.start(adjusted.copy(mode = DefaultSpeedMode.LAST)))
    }

    @Test fun enablingRecommendationMidSessionOnlyLearnsSubsequentViewing() {
        val pref = VideoSpeedDefaults(DefaultSpeedMode.RECOMMENDED, 1f, 1.25f, null)
        val session = SpeedSession()
        val usage = SpeedUsage()
        session.reset()
        assertEquals(1f, session.start(pref))
        session.selected(1.5f)
        for (i in 0..300) usage.sample(i * 1_000L, i * 1_500L, 1.5f, 1)
        val learned = SpeedHabit.recommend(requireNotNull(usage.drain()))
        assertEquals(1.5f, learned)
        session.selected(2f)
        val updated = pref.copy(last = 2f, recommended = learned)
        assertEquals(2f, session.start(updated))
        assertEquals(1.5f, SpeedSession().start(updated))
    }

    @Test fun oldUsersKeepTheirPreferenceAndFixedDoesNotFollowManualChanges() {
        val old = VideoSpeedDefaults(DefaultSpeedMode.LAST, 1.25f, 1.5f, null)
        val session = SpeedSession()
        assertEquals(1.25f, session.start(old))
        session.selected(2f)
        assertEquals(2f, session.start(old.copy(last = 2f)))
        assertEquals(1.5f, session.start(old.copy(mode = DefaultSpeedMode.FIXED)))
        assertEquals(1f, SettingsStore.normalizeSpeed(Float.NaN))
    }

    @Test fun useRecommendationOnceOnColdStartAndKeepCurrentSessionSpeed() {
        val prefs = VideoSpeedDefaults(DefaultSpeedMode.RECOMMENDED, 1.25f, 1f, null)
        val session = SpeedSession()
        assertEquals(1.25f, session.start(prefs))
        val learned = prefs.copy(recommended = 1.5f)
        assertEquals(1.25f, session.start(learned))
        session.selected(2f)
        assertEquals(2f, session.start(learned))
        assertEquals(1.5f, SpeedSession().start(learned))
        session.reset()
        assertEquals(1.5f, session.start(learned))
    }

    @Test fun requireFiveMinutesAndAStrictMajority() {
        assertNull(SpeedHabit.recommend(at(1.5f, 299999L)))
        for (speed in speeds) assertEquals(speed, SpeedHabit.recommend(at(speed, 300000L)))
        assertNull(SpeedHabit.recommend(SpeedHabit.merge(at(1f, 150000L), at(2f, 150000L))))
        assertEquals(1.25f, SpeedHabit.recommend(SpeedHabit.merge(at(1f, 149999L), at(1.25f, 150001L))))
        assertNull(SpeedHabit.recommend(longArrayOf(300000)))
        assertNull(SpeedHabit.recommend(at(2f, Long.MAX_VALUE)))
    }

    @Test fun earlierSessionsLoseWeightWithoutAccumulatingAHistory() {
        val full = SpeedHabit.merge(at(1.5f, 3540000L), at(1.5f, 60000L))
        assertArrayEquals(at(1.5f, 1800000L), full)
        val balanced = SpeedHabit.merge(full, at(2f, 1800000L))
        assertNull(SpeedHabit.recommend(balanced))
        assertEquals(2f, SpeedHabit.recommend(SpeedHabit.merge(balanced, at(2f, 60000))))
    }

    @Test fun sameElapsedTimeEarnsSameCreditAtEveryRate() {
        for (speed in speeds) {
            val usage = SpeedUsage()
            assertFalse(usage.sample(100L, 0, speed, 1))
            for (n in 1..60) {
                assertEquals(n == 60, usage.sample(100L + n * 1000L, (n * 1000L * speed).toLong(), speed, 1))
            }
            assertArrayEquals(at(speed, 60000L), usage.drain())
            assertNull(usage.drain())
        }
    }

    @Test fun noCreditAcrossPauseBoostSeekEpisodeChangeOrStall() {
        val usage = SpeedUsage()
        usage.sample(0, 0, 1f, 1)
        usage.sample(250, 250, 1f, 1)
        usage.interrupt()
        usage.sample(1000, 1750, 1f, 1)
        usage.sample(1500, 1750, 1f, 1)
        usage.sample(2000, 30000, 1f, 1)
        usage.sample(2500, 10, 1f, 2)
        usage.sample(3000, 1000, 2f, 2)
        usage.sample(9000, 13000, 2f, 2)
        usage.sample(10000, 14000, 2f, 2)
        val expected = at(1f, 250L)
        expected[speeds.indexOf(2f)] = 500
        assertArrayEquals(expected, usage.drain())
    }
}
