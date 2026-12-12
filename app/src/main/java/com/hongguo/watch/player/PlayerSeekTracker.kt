// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.player

import kotlin.math.abs

/**
 * 播放器进度条防回弹跟踪器：
 * 用户拖动/横滑 seek 后，IJK / Media3 异步 seek 尚未落位前仍可能返回旧位置；
 * 在短时间窗内锁定显示目标位置，一旦引擎追上目标或超时即自动放手。
 */
class PlayerSeekTracker(
    private val settleTimeoutMs: Long = DEFAULT_SETTLE_TIMEOUT_MS,
    private val settleToleranceMs: Long = DEFAULT_SETTLE_TOLERANCE_MS,
) {
    private var pendingTargetMs: Long? = null
    private var deadlineElapsedMs: Long = 0L

    fun onSeekRequested(targetMs: Long, durationMs: Long, nowElapsedMs: Long): Long {
        val clamped = clampPosition(targetMs, durationMs)
        pendingTargetMs = clamped
        deadlineElapsedMs = nowElapsedMs + settleTimeoutMs
        return clamped
    }

    fun resolvePosition(rawPositionMs: Long, durationMs: Long, nowElapsedMs: Long): Long {
        val raw = clampPosition(rawPositionMs, durationMs)
        val target = pendingTargetMs ?: return raw
        if (nowElapsedMs >= deadlineElapsedMs || abs(raw - target) <= settleToleranceMs) {
            pendingTargetMs = null
            deadlineElapsedMs = 0L
            return raw
        }
        return clampPosition(target, durationMs)
    }

    fun hasPendingSeek(): Boolean = pendingTargetMs != null

    fun clear() {
        pendingTargetMs = null
        deadlineElapsedMs = 0L
    }

    companion object {
        const val DEFAULT_SETTLE_TIMEOUT_MS = 1_500L
        const val DEFAULT_SETTLE_TOLERANCE_MS = 1_500L

        fun clampPosition(positionMs: Long, durationMs: Long): Long {
            val nonNegative = positionMs.coerceAtLeast(0L)
            return if (durationMs > 0L) nonNegative.coerceAtMost(durationMs) else nonNegative
        }

        fun progressPermille(positionMs: Long, durationMs: Long): Int {
            if (durationMs <= 0L) return 0
            val clamped = positionMs.coerceIn(0L, durationMs)
            return ((clamped * 1000L) / durationMs).toInt().coerceIn(0, 1000)
        }
    }
}
