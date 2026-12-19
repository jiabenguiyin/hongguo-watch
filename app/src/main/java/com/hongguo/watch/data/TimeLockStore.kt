package com.hongguo.watch.data

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.security.MessageDigest
import java.util.Calendar

private val Context.timeLockStore by preferencesDataStore("time_lock")

/**
 * 时间锁：每日观看时长上限 + 4 位 PIN。
 * 密码只存 SHA-256(salt|pin)，明文不落盘。
 */
class TimeLockStore(context: Context) {
    private val appContext = context.applicationContext
    private val usageMutex = Mutex()
    @Volatile
    private var cachedEnabled: Boolean? = null
    private var snapshotLoaded = false
    private var cachedDay: String = ""
    private var cachedLimitMinutes: Int = DEFAULT_LIMIT_MINUTES
    private var cachedUnlockedToday: Boolean = false
    private var cachedPersistedUsedMs: Long = 0L
    private var pendingUsedMs: Long = 0L

    private val enabledKey = booleanPreferencesKey("enabled")
    private val pinHashKey = stringPreferencesKey("pin_hash")
    private val pinSaltKey = stringPreferencesKey("pin_salt")
    private val dailyLimitMinutesKey = intPreferencesKey("daily_limit_minutes")
    private val usedMsKey = longPreferencesKey("used_ms_today")
    private val dayKey = stringPreferencesKey("day_key")
    private val unlockedTodayKey = booleanPreferencesKey("unlocked_today")
    private val restReminderKey = booleanPreferencesKey("rest_reminder")
    private val sleepReminderKey = booleanPreferencesKey("sleep_reminder")
    private val restMinutesKey = intPreferencesKey("rest_reminder_minutes")
    private val sleepMinuteKey = intPreferencesKey("sleep_reminder_minute_of_day")
    private val lastSleepDayKey = intPreferencesKey("sleep_reminder_last_day")

    val enabled: Flow<Boolean> = appContext.timeLockStore.data.map { it[enabledKey] ?: false }
    val dailyLimitMinutes: Flow<Int> = appContext.timeLockStore.data.map {
        normalizeLimit(it[dailyLimitMinutesKey] ?: DEFAULT_LIMIT_MINUTES)
    }
    internal val reminders: Flow<ViewingReminders> = appContext.timeLockStore.data.map { prefs ->
        ViewingReminders(
            restEnabled = prefs[restReminderKey] ?: false,
            restMinutes = ViewingReminders.intervalOrDefault(prefs[restMinutesKey] ?: ViewingReminders.DEFAULT_REST),
            bedtimeEnabled = prefs[sleepReminderKey] ?: false,
            bedtime = ViewingReminders.bedtimeOrDefault(prefs[sleepMinuteKey] ?: ViewingReminders.DEFAULT_BEDTIME),
            lastBedtimeDay = prefs[lastSleepDayKey] ?: 0,
        )
    }.distinctUntilChanged()

    suspend fun enabledNow(): Boolean {
        cachedEnabled?.let { return it }
        val value = enabled.first()
        cachedEnabled = value
        return value
    }
    suspend fun dailyLimitMinutesNow(): Int = dailyLimitMinutes.first()
    suspend fun hasPin(): Boolean = appContext.timeLockStore.data.first()[pinHashKey].orEmpty().isNotBlank()

    suspend fun setRestReminder(enabled: Boolean) {
        appContext.timeLockStore.edit { it[restReminderKey] = enabled }
    }

    suspend fun setSleepReminder(enabled: Boolean) {
        appContext.timeLockStore.edit { it[sleepReminderKey] = enabled }
    }

    suspend fun setRestMinutes(minutes: Int) {
        appContext.timeLockStore.edit { it[restMinutesKey] = ViewingReminders.intervalOrDefault(minutes) }
    }

    suspend fun setSleepMinute(minuteOfDay: Int) {
        appContext.timeLockStore.edit { it[sleepMinuteKey] = ViewingReminders.bedtimeOrDefault(minuteOfDay) }
    }

    suspend fun markSleepReminderShown(day: Int) {
        appContext.timeLockStore.edit { it[lastSleepDayKey] = day }
    }

    suspend fun setDailyLimitMinutes(minutes: Int) {
        val normalized = normalizeLimit(minutes)
        usageMutex.withLock {
            appContext.timeLockStore.edit { it[dailyLimitMinutesKey] = normalized }
            cachedLimitMinutes = normalized
        }
    }

    /** 开启：写入 PIN 并打开开关。 */
    suspend fun enableWithPin(pin: String) {
        require(isValidPin(pin)) { "pin must be 4 digits" }
        val salt = randomSalt()
        usageMutex.withLock {
            appContext.timeLockStore.edit {
                it[pinSaltKey] = salt
                it[pinHashKey] = hashPin(salt, pin)
                it[enabledKey] = true
                it[unlockedTodayKey] = false
            }
            cachedEnabled = true
            cachedUnlockedToday = false
        }
    }

    suspend fun disable(pin: String): Boolean {
        if (!verifyPin(pin)) return false
        usageMutex.withLock {
            appContext.timeLockStore.edit {
                it[enabledKey] = false
                it[unlockedTodayKey] = false
            }
            cachedEnabled = false
            cachedUnlockedToday = false
            pendingUsedMs = 0L
        }
        return true
    }

    suspend fun verifyPin(pin: String): Boolean {
        if (!isValidPin(pin)) return false
        val prefs = appContext.timeLockStore.data.first()
        val salt = prefs[pinSaltKey].orEmpty()
        val expected = prefs[pinHashKey].orEmpty()
        if (salt.isBlank() || expected.isBlank()) return false
        return hashPin(salt, pin) == expected
    }

    /** 今日超时后凭 PIN 临时放行到次日。 */
    suspend fun unlockToday(pin: String): Boolean {
        if (!verifyPin(pin)) return false
        usageMutex.withLock {
            ensureTodayLoadedLocked()
            flushPendingLocked(force = true)
            appContext.timeLockStore.edit { it[unlockedTodayKey] = true }
            cachedUnlockedToday = true
        }
        return true
    }

    suspend fun isBlocked(): Boolean {
        if (!enabledNow()) return false
        return usageMutex.withLock {
            ensureTodayLoadedLocked()
            if (cachedUnlockedToday) return@withLock false
            val used = cachedPersistedUsedMs + pendingUsedMs
            val limitMs = cachedLimitMinutes * 60_000L
            used >= limitMs
        }
    }

    suspend fun usedMsToday(): Long = usageMutex.withLock {
        ensureTodayLoadedLocked()
        flushPendingLocked(force = true)
        cachedPersistedUsedMs
    }

    /**
     * 累加观看时长：在内存中合并累计，默认满 [USAGE_FLUSH_THRESHOLD_MS] 或达到今日上限时才落盘，
     * 避免播放循环高频触发 DataStore 磁盘事务导致手表耗电与闪存磨损。
     */
    suspend fun addUsage(deltaMs: Long) {
        if (deltaMs <= 0L) return
        if (!enabledNow()) return
        usageMutex.withLock {
            ensureTodayLoadedLocked()
            pendingUsedMs += deltaMs
            val limitMs = cachedLimitMinutes * 60_000L
            val effectiveUsed = cachedPersistedUsedMs + pendingUsedMs
            if (shouldFlushUsage(pendingUsedMs, effectiveUsed, limitMs)) {
                flushPendingLocked(force = true)
            }
        }
    }

    /** 暂停 / 退后台 / 释放播放器时调用，把内存里未落盘的时长一次性刷盘。 */
    suspend fun flushUsage() {
        if (cachedEnabled == false) return
        usageMutex.withLock {
            if (pendingUsedMs <= 0L) return
            ensureTodayLoadedLocked()
            flushPendingLocked(force = true)
        }
    }

    private suspend fun ensureTodayLoadedLocked() {
        val today = todayKey()
        if (!snapshotLoaded) {
            val prefs = appContext.timeLockStore.data.first()
            cachedEnabled = prefs[enabledKey] ?: false
            cachedLimitMinutes = normalizeLimit(prefs[dailyLimitMinutesKey] ?: DEFAULT_LIMIT_MINUTES)
            val storedDay = prefs[dayKey].orEmpty()
            if (storedDay == today) {
                cachedDay = today
                cachedPersistedUsedMs = prefs[usedMsKey] ?: 0L
                cachedUnlockedToday = prefs[unlockedTodayKey] ?: false
            } else {
                appContext.timeLockStore.edit {
                    it[dayKey] = today
                    it[usedMsKey] = 0L
                    it[unlockedTodayKey] = false
                }
                cachedDay = today
                cachedPersistedUsedMs = 0L
                cachedUnlockedToday = false
                pendingUsedMs = 0L
            }
            snapshotLoaded = true
            return
        }
        if (cachedDay != today) {
            appContext.timeLockStore.edit {
                it[dayKey] = today
                it[usedMsKey] = 0L
                it[unlockedTodayKey] = false
            }
            cachedDay = today
            cachedPersistedUsedMs = 0L
            cachedUnlockedToday = false
            pendingUsedMs = 0L
        }
    }

    private suspend fun flushPendingLocked(force: Boolean) {
        val delta = pendingUsedMs
        if (delta <= 0L || !force) return
        val today = todayKey()
        var updatedTotal = cachedPersistedUsedMs
        appContext.timeLockStore.edit {
            if (it[dayKey] != today) {
                it[dayKey] = today
                it[usedMsKey] = delta
                it[unlockedTodayKey] = false
                updatedTotal = delta
                cachedUnlockedToday = false
            } else {
                val current = it[usedMsKey] ?: 0L
                updatedTotal = current + delta
                it[usedMsKey] = updatedTotal
            }
        }
        cachedDay = today
        cachedPersistedUsedMs = updatedTotal
        pendingUsedMs = 0L
    }

    companion object {
        const val DEFAULT_LIMIT_MINUTES = 60
        const val USAGE_FLUSH_THRESHOLD_MS = 15_000L
        val LIMIT_OPTIONS_MINUTES = listOf(30, 60, 120, 180, 240)

        internal fun shouldFlushUsage(
            pendingMs: Long,
            effectiveUsedMs: Long,
            limitMs: Long,
        ): Boolean = pendingMs >= USAGE_FLUSH_THRESHOLD_MS ||
            (pendingMs > 0L && limitMs > 0L && effectiveUsedMs >= limitMs)

        fun isValidPin(pin: String): Boolean = pin.length == 4 && pin.all { it.isDigit() }

        fun normalizeLimit(minutes: Int): Int =
            LIMIT_OPTIONS_MINUTES.minByOrNull { kotlin.math.abs(it - minutes) } ?: DEFAULT_LIMIT_MINUTES

        fun formatLimitLabel(minutes: Int): String = when (normalizeLimit(minutes)) {
            30 -> "30 分钟"
            60 -> "1 小时"
            120 -> "2 小时"
            180 -> "3 小时"
            240 -> "4 小时"
            else -> "${normalizeLimit(minutes)} 分钟"
        }

        private fun todayKey(): String {
            val cal = Calendar.getInstance()
            return "%04d-%02d-%02d".format(
                cal.get(Calendar.YEAR),
                cal.get(Calendar.MONTH) + 1,
                cal.get(Calendar.DAY_OF_MONTH),
            )
        }

        private fun randomSalt(): String {
            val bytes = ByteArray(16)
            java.security.SecureRandom().nextBytes(bytes)
            return bytes.joinToString("") { "%02x".format(it) }
        }

        private fun hashPin(salt: String, pin: String): String {
            val digest = MessageDigest.getInstance("SHA-256")
            val bytes = digest.digest("$salt|$pin".toByteArray(Charsets.UTF_8))
            return bytes.joinToString("") { "%02x".format(it) }
        }
    }
}
