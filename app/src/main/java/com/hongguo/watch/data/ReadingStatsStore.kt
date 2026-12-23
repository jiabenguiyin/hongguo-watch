// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.data

import android.content.Context
import org.json.JSONObject
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone

/** 本机阅读统计；只保存每天的前台阅读秒数，不上传、不参与账号同步。 */
class ReadingStatsStore(context: Context) {
    private val prefs = context.applicationContext
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun snapshot(nowMs: Long = System.currentTimeMillis()): ReadingStatsSnapshot =
        ReadingStatsPolicy.snapshot(ReadingStatsPolicy.decode(prefs.getString(KEY_DAYS, null)), nowMs)

    fun addSeconds(seconds: Long, nowMs: Long = System.currentTimeMillis()) {
        if (seconds <= 0L) return
        val days = ReadingStatsPolicy.add(
            ReadingStatsPolicy.decode(prefs.getString(KEY_DAYS, null)),
            ReadingStatsPolicy.dayKey(nowMs),
            seconds,
        )
        prefs.edit().putString(KEY_DAYS, ReadingStatsPolicy.encode(days)).apply()
    }

    fun clear() {
        if (prefs.contains(KEY_DAYS)) prefs.edit().remove(KEY_DAYS).apply()
    }

    private companion object {
        const val PREFS_NAME = "reading_stats"
        const val KEY_DAYS = "days_v1"
    }
}

data class ReadingStatsSnapshot(
    val todaySeconds: Long,
    val weekSeconds: Long,
    val totalSeconds: Long,
    val streakDays: Int,
)

/** 阅读统计纯逻辑（可按固定时区单测）。 */
internal object ReadingStatsPolicy {
    private const val DAY_KEY = "%04d-%02d-%02d"
    private val DAY_KEY_PATTERN = Regex("\\d{4}-\\d{2}-\\d{2}")

    fun dayKey(epochMs: Long, timeZone: TimeZone = TimeZone.getDefault()): String {
        val cal = Calendar.getInstance(timeZone).apply { timeInMillis = epochMs }
        return String.format(
            Locale.US,
            DAY_KEY,
            cal.get(Calendar.YEAR),
            cal.get(Calendar.MONTH) + 1,
            cal.get(Calendar.DAY_OF_MONTH),
        )
    }

    fun add(days: Map<String, Long>, day: String, seconds: Long): Map<String, Long> {
        if (seconds <= 0L || !DAY_KEY_PATTERN.matches(day)) return days
        val out = LinkedHashMap(days)
        out[day] = ((out[day] ?: 0L) + seconds).coerceAtLeast(0L)
        return out
    }

    fun snapshot(
        days: Map<String, Long>,
        nowMs: Long,
        timeZone: TimeZone = TimeZone.getDefault(),
    ): ReadingStatsSnapshot {
        val today = Calendar.getInstance(timeZone).apply {
            timeInMillis = nowMs
            set(Calendar.HOUR_OF_DAY, 0)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
        var todaySeconds = 0L
        var weekSeconds = 0L
        for (offset in 0..6) {
            val cal = (today.clone() as Calendar).apply { add(Calendar.DAY_OF_YEAR, -offset) }
            val value = (days[dayKey(cal.timeInMillis, timeZone)] ?: 0L).coerceAtLeast(0L)
            if (offset == 0) todaySeconds = value
            weekSeconds += value
        }
        val total = days.values.sumOf { it.coerceAtLeast(0L) }
        val cursor = (today.clone() as Calendar).apply {
            if (todaySeconds <= 0L) add(Calendar.DAY_OF_YEAR, -1)
        }
        var streak = 0
        while (streak < days.size) {
            val key = dayKey(cursor.timeInMillis, timeZone)
            if ((days[key] ?: 0L) <= 0L) break
            streak++
            cursor.add(Calendar.DAY_OF_YEAR, -1)
        }
        return ReadingStatsSnapshot(todaySeconds, weekSeconds, total, streak)
    }

    fun encode(days: Map<String, Long>): String = JSONObject().apply {
        days.forEach { (day, seconds) ->
            if (DAY_KEY_PATTERN.matches(day) && seconds > 0L) put(day, seconds)
        }
    }.toString()

    fun decode(raw: String?): Map<String, Long> {
        if (raw.isNullOrBlank()) return emptyMap()
        return runCatching {
            val obj = JSONObject(raw)
            val out = LinkedHashMap<String, Long>()
            for (key in obj.keys()) {
                if (!DAY_KEY_PATTERN.matches(key)) continue
                val seconds = obj.optLong(key, 0L)
                if (seconds > 0L) out[key] = seconds
            }
            out
        }.getOrDefault(emptyMap())
    }
}
