package com.hongguo.watch.data

import java.util.Calendar
import java.util.Locale

/** 两种提醒与时间锁独立。时间采用手表本地的 24 小时制。 */
internal data class ViewingReminders(
    val restEnabled: Boolean = false,
    val restMinutes: Int = DEFAULT_REST,
    val bedtimeEnabled: Boolean = false,
    val bedtime: Int = DEFAULT_BEDTIME,
    val lastBedtimeDay: Int = 0,
) {
    val enabled: Boolean get() = restEnabled || bedtimeEnabled

    companion object {
        const val DEFAULT_REST = 30
        const val DEFAULT_BEDTIME = 22 * 60 + 30
        val intervals = listOf(1, 5, 10, 15, 20, 30, 45, 60)

        fun intervalOrDefault(value: Int) = if (value in intervals) value else DEFAULT_REST
        fun bedtimeOrDefault(value: Int) = if (value in 0 until 24 * 60) value else DEFAULT_BEDTIME
        fun clockLabel(minute: Int): String {
            val value = bedtimeOrDefault(minute)
            return String.format(Locale.ROOT, "%02d:%02d", value / 60, value % 60)
        }
    }
}

/** 只在现有的播放进度循环里采样。实际观看时长与视频位置、倍速无关。 */
internal class ViewingReminderClock {
    enum class Notice { REST, BEDTIME }

    private var options = ViewingReminders()
    val enabled get() = options.enabled
    private var lastTickMs: Long? = null
    private var watchedMs = 0L
    private var checkedMinute = Long.MIN_VALUE
    var lastBedtimeDay = 0
        private set

    fun configure(next: ViewingReminders) {
        if (next.restMinutes != options.restMinutes || next.restEnabled != options.restEnabled) {
            watchedMs = 0L
            lastTickMs = null
        }
        if (options.bedtime != next.bedtime || options.bedtimeEnabled != next.bedtimeEnabled) {
            checkedMinute = Long.MIN_VALUE
        }
        if (next.lastBedtimeDay > 0) lastBedtimeDay = next.lastBedtimeDay
        options = next
    }

    /** 暂停、失去焦点、切集时中断采样，保留之前累计的观看时间。 */
    fun pause() {
        lastTickMs = null
        checkedMinute = Long.MIN_VALUE
    }

    fun tick(visiblePlayback: Boolean, elapsedMs: Long, wallMs: Long): Notice? {
        if (!visiblePlayback || !enabled) {
            pause()
            return null
        }
        val previous = lastTickMs
        lastTickMs = elapsedMs
        if (options.restEnabled && previous != null) {
            val delta = elapsedMs - previous
            // 不把休眠或长时间停绘算入观看时长。
            if (delta in 1..2_000L) watchedMs += delta
        }
        val restDue = options.restEnabled && watchedMs >= options.restMinutes * 60_000L
        if (restDue) watchedMs = 0L

        // 每个本地日只在设定的那一分钟提示一次。与休息提醒同时到达时只提示睡眠。
        val minute = wallMs / 60_000L
        if (options.bedtimeEnabled && minute != checkedMinute) {
            checkedMinute = minute
            val local = Calendar.getInstance().apply { timeInMillis = wallMs }
            val day = local.get(Calendar.YEAR) * 1_000 + local.get(Calendar.DAY_OF_YEAR)
            val time = local.get(Calendar.HOUR_OF_DAY) * 60 + local.get(Calendar.MINUTE)
            if (time == options.bedtime && day != lastBedtimeDay) {
                lastBedtimeDay = day
                return Notice.BEDTIME
            }
        }
        return if (restDue) Notice.REST else null
    }
}
