package com.hongguo.watch.data

import java.util.Calendar
import java.util.TimeZone
import org.junit.Assert.assertEquals
import org.junit.Test

class ReadingStatsPolicyTest {
    private val utc = TimeZone.getTimeZone("UTC")
    private fun at(year: Int, month: Int, day: Int, hour: Int = 12): Long =
        Calendar.getInstance(utc).apply {
            set(year, month - 1, day, hour, 0, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis

    @Test
    fun dayKeyUsesLocalCalendarDate() {
        assertEquals("2026-12-22", ReadingStatsPolicy.dayKey(at(2026, 12, 22), utc))
        assertEquals("2026-01-01", ReadingStatsPolicy.dayKey(at(2026, 1, 1), utc))
    }

    @Test
    fun addIsAdditiveAndIgnoresInvalidInput() {
        val days = ReadingStatsPolicy.add(emptyMap(), "2026-12-22", 60)
        assertEquals(mapOf("2026-12-22" to 60L), days)
        val more = ReadingStatsPolicy.add(days, "2026-12-22", 30)
        assertEquals(90L, more["2026-12-22"])
        assertEquals(more, ReadingStatsPolicy.add(more, "not-a-day", 100))
        assertEquals(more, ReadingStatsPolicy.add(more, "2026-12-23", 0))
    }

    @Test
    fun snapshotCalculatesTodayWeekTotalAndStreak() {
        val days = mapOf(
            "2026-12-22" to 120L,
            "2026-12-21" to 300L,
            "2026-12-20" to 60L,
            "2026-12-18" to 30L,
            "2026-12-01" to 600L,
        )
        val snapshot = ReadingStatsPolicy.snapshot(days, at(2026, 12, 22), utc)
        assertEquals(120L, snapshot.todaySeconds)
        assertEquals(510L, snapshot.weekSeconds) // 12-16..12-22
        assertEquals(1110L, snapshot.totalSeconds)
        assertEquals(3, snapshot.streakDays)
    }

    @Test
    fun streakSurvivesUntilTodayEndsAndBreaksOnGap() {
        val yesterdayOnly = mapOf("2026-12-21" to 300L, "2026-12-20" to 60L)
        assertEquals(2, ReadingStatsPolicy.snapshot(yesterdayOnly, at(2026, 12, 22), utc).streakDays)
        val gap = mapOf("2026-12-19" to 300L, "2026-12-20" to 60L)
        assertEquals(0, ReadingStatsPolicy.snapshot(gap, at(2026, 12, 22), utc).streakDays)
    }

    @Test
    fun encodeDecodeRoundTripAndInvalidDataIsIgnored() {
        val days = mapOf("2026-12-22" to 90L, "2026-12-21" to 30L)
        assertEquals(days, ReadingStatsPolicy.decode(ReadingStatsPolicy.encode(days)))
        assertEquals(emptyMap<String, Long>(), ReadingStatsPolicy.decode("broken"))
        assertEquals(emptyMap<String, Long>(), ReadingStatsPolicy.decode(null))
        assertEquals(
            emptyMap<String, Long>(),
            ReadingStatsPolicy.decode("""{"bad":12,"2026-12-20":0,"2026-12-19":-4}"""),
        )
    }
}
