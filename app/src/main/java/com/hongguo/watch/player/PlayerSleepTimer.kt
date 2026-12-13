// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.player

import android.os.SystemClock
import kotlin.math.ceil

/** 长按临时倍速策略：低于 2.0x 升到 2.0x；2.0x 时长按升到 3.0x；已在 3.0x 保持 3.0x 不降速。 */
object PlayerSpeedBoostPolicy {
    fun boostTarget(currentSpeed: Float): Float =
        if (currentSpeed >= 2.0f) 3.0f else 2.0f
}

/**
 * 播放器睡眠定时（定时关闭）：
 * 支持关闭 / 播完本集暂停 / 15 分钟 / 30 分钟后自动暂停。
 */
class PlayerSleepTimer(
    private val nowMs: () -> Long = SystemClock::elapsedRealtime,
) {
    enum class Mode {
        OFF,
        AFTER_EPISODE,
        MINUTES_15,
        MINUTES_30,
    }

    private var currentMode: Mode = Mode.OFF
    private var deadlineElapsedMs: Long = 0L

    fun setMode(mode: Mode) {
        currentMode = mode
        deadlineElapsedMs = when (mode) {
            Mode.MINUTES_15 -> nowMs() + 15L * 60_000L
            Mode.MINUTES_30 -> nowMs() + 30L * 60_000L
            Mode.OFF, Mode.AFTER_EPISODE -> 0L
        }
    }

    fun mode(): Mode = currentMode

    fun remainingMinutes(): Int {
        if (currentMode != Mode.MINUTES_15 && currentMode != Mode.MINUTES_30) return 0
        val remaining = (deadlineElapsedMs - nowMs()).coerceAtLeast(0L)
        return ceil(remaining / 60_000.0).toInt().coerceAtLeast(1)
    }

    fun isTimeExpired(): Boolean {
        if (currentMode != Mode.MINUTES_15 && currentMode != Mode.MINUTES_30) return false
        return deadlineElapsedMs > 0L && nowMs() >= deadlineElapsedMs
    }

    fun consumeEpisodeCompletionStop(): Boolean {
        if (currentMode != Mode.AFTER_EPISODE) return false
        clear()
        return true
    }

    fun clear() {
        currentMode = Mode.OFF
        deadlineElapsedMs = 0L
    }
}
