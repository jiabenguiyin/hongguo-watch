package com.hongguo.watch.data

import com.hongguo.watch.data.ViewingReminderClock.Notice
import java.util.Calendar
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class ViewingRemindersTest {
    private fun wall(day: Int, hour: Int, minute: Int, second: Int = 0): Long =
        Calendar.getInstance().apply {
            clear()
            set(2026, Calendar.DECEMBER, day, hour, minute, second)
        }.timeInMillis

    private fun clock(settings: ViewingReminders) = ViewingReminderClock().apply { configure(settings) }

    @Test
    fun defaultsAreSilentAndInvalidValuesAreSafe() {
        val defaults = ViewingReminders()
        assertFalse(defaults.enabled)
        assertEquals(30, ViewingReminders.intervalOrDefault(0))
        assertEquals(30, ViewingReminders.intervalOrDefault(999))
        assertEquals("22:30", ViewingReminders.clockLabel(1440))
        assertEquals("00:05", ViewingReminders.clockLabel(5))
        assertEquals("23:59", ViewingReminders.clockLabel(1439))
        val clock = clock(defaults)
        val night = wall(14, 22, 30)
        for (second in 0L..3_601L) assertNull(clock.tick(true, second * 1000, night))
    }

    @Test
    fun countsOnlyRealForegroundTimeAcrossEpisodesAndPauses() {
        val clock = clock(ViewingReminders(restEnabled = true, restMinutes = 1))
        for (tick in 0..150) assertNull(clock.tick(true, tick * 200L, 0))
        clock.pause() // end of one episode
        for (tick in 0..100) assertNull(clock.tick(true, 32_000L + tick * 200L, 0))
        assertNull(clock.tick(false, 52_200, 0))
        assertNull(clock.tick(false, 190_000, 0))
        // 30s + 20s + 10s watched, despite over three minutes on the wall clock.
        for (tick in 0..49) assertNull(clock.tick(true, 200_000L + tick * 200L, 0))
        assertEquals(Notice.REST, clock.tick(true, 210_000, 0))
        assertNull(clock.tick(true, 210_200, 0))
        for (tick in 2..299) assertNull(clock.tick(true, 210_000L + tick * 200L, 0))
        assertEquals(Notice.REST, clock.tick(true, 270_000, 0))
    }

    @Test
    fun gapsSeeksAndChangesDoNotConsumeAnInterval() {
        val settings = ViewingReminders(restEnabled = true, restMinutes = 1)
        val clock = clock(settings)
        for (s in 0L..59L) assertNull(clock.tick(true, s * 1000, s * 85_000))
        assertNull(clock.tick(true, 120_000, 0))
        assertNull(clock.tick(true, 100, 0))
        clock.configure(settings.copy(restMinutes = 5))
        assertNull(clock.tick(true, 1_100, 0))
        clock.configure(settings.copy(restEnabled = false))
        assertNull(clock.tick(true, 2_100, 0))
    }

    @Test
    fun bedtimeMatchesOnlyTheConfiguredLocalMinuteAndSurvivesReopening() {
        val settings = ViewingReminders(bedtimeEnabled = true, bedtime = 23 * 60 + 59)
        val clock = clock(settings)
        assertNull(clock.tick(true, 0, wall(14, 23, 58, 59)))
        assertEquals(Notice.BEDTIME, clock.tick(true, 1_000, wall(14, 23, 59)))
        assertNull(clock.tick(true, 1_500, wall(14, 23, 59, 1)))
        clock.pause()
        assertNull(clock.tick(true, 5_000, wall(14, 23, 59, 5)))
        val restarted = clock(settings.copy(lastBedtimeDay = clock.lastBedtimeDay))
        assertNull(restarted.tick(true, 1, wall(14, 23, 59, 20)))
        assertNull(restarted.tick(true, 2, wall(15, 0, 0)))
        assertEquals(Notice.BEDTIME, restarted.tick(true, 3, wall(15, 23, 59)))
    }

    @Test
    fun backgroundPlaybackMissesTheMinuteWithoutQueuingALateReminder() {
        val clock = clock(ViewingReminders(bedtimeEnabled = true, bedtime = 0))
        assertNull(clock.tick(false, 0, wall(14, 0, 0)))
        assertNull(clock.tick(true, 61_000, wall(14, 0, 1)))
        assertNull(clock.tick(false, 62_000, wall(15, 0, 0, 1)))
        assertEquals(Notice.BEDTIME, clock.tick(true, 63_000, wall(15, 0, 0, 2)))
    }

    @Test
    fun simultaneousRemindersProduceOnlyOneNotice() {
        val clock = clock(ViewingReminders(restEnabled = true, restMinutes = 1, bedtimeEnabled = true))
        val start = wall(14, 22, 29)
        for (s in 0L..59L) assertNull(clock.tick(true, s * 1000, start + s * 1000))
        assertEquals(Notice.BEDTIME, clock.tick(true, 60_000, start + 60_000))
        assertNull(clock.tick(true, 61_000, start + 61_000))
    }
}
