// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.data.redfruit

import kotlinx.coroutines.CancellationException

/**
 * 红果云端自动同步的容错与自愈策略（纯函数，无 Android 依赖，便于单测）。
 *
 * 解决手表弱网 / 休眠断连 / 字节上游读副本短暂最终一致性延迟导致的偶发同步失败：
 * - 幂等读（history / favorites）：遇到非鉴权瞬时错误快速补读 1 次；
 * - 写后回读确认（uploadProgress / setFavorite / deleteHistory）：若首次回读未追平，
 *   只做只读补查（绝不重复写），等待副本收敛；
 * - 同步失败后自动按退避节拍重试，且回前台或网络恢复时自动自愈，无需用户手动点同步。
 */
internal object RedfruitSyncRetryPolicy {
    val BACKOFF_DELAYS_MS: List<Long> = listOf(4_000L, 12_000L, 30_000L)
    val CONFIRM_READBACK_DELAYS_MS: List<Long> = listOf(900L, 1_800L)
    const val READ_TRANSIENT_RETRY_DELAY_MS: Long = 800L
    const val NETWORK_RECOVERY_SETTLE_DELAY_MS: Long = 1_200L
    private const val RATE_LIMIT_MIN_DELAY_MS: Long = 15_000L

    fun isRetryableError(error: Throwable): Boolean {
        if (error is CancellationException) return false
        if (error is RedfruitCloudException && error.authenticationRejected) return false
        if (error is RedfruitCloudException && error.httpStatus == 401) return false
        return true
    }

    fun isFastReadRetryable(error: Throwable): Boolean {
        if (!isRetryableError(error)) return false
        if (error is RedfruitCloudException && error.httpStatus == 429) return false
        return true
    }

    /**
     * 返回下一次自动重试的等待毫秒数；超过上限返回 null（等待下次前台/网络恢复再试）。
     */
    fun nextBackoffDelayMs(attempt: Int, httpStatus: Int? = null): Long? {
        if (attempt !in BACKOFF_DELAYS_MS.indices) return null
        val base = BACKOFF_DELAYS_MS[attempt]
        return if (httpStatus == 429) maxOf(base, RATE_LIMIT_MIN_DELAY_MS) else base
    }

    enum class ForegroundAction {
        NONE,
        REFRESH,
        SYNC_LOCAL,
    }

    fun foregroundAction(
        loggedIn: Boolean,
        busy: Boolean,
        writeRunning: Boolean,
        needsInitialMergeChoice: Boolean,
        authRejected: Boolean,
        autoSyncEnabled: Boolean,
        avatarMissing: Boolean,
        historyFailed: Boolean,
        favoritesFailed: Boolean,
        writeFailed: Boolean,
        hasPendingWrites: Boolean,
        nowMs: Long,
        lastRefreshAtMs: Long,
        refreshIntervalMs: Long,
    ): ForegroundAction {
        if (!loggedIn || busy || writeRunning || authRejected) return ForegroundAction.NONE
        if (historyFailed || favoritesFailed || avatarMissing) return ForegroundAction.REFRESH
        if (!needsInitialMergeChoice && (writeFailed || (autoSyncEnabled && hasPendingWrites))) {
            return ForegroundAction.SYNC_LOCAL
        }
        if (nowMs - lastRefreshAtMs >= refreshIntervalMs) return ForegroundAction.REFRESH
        return ForegroundAction.NONE
    }

    fun networkRecoveryAction(
        loggedIn: Boolean,
        busy: Boolean,
        writeRunning: Boolean,
        needsInitialMergeChoice: Boolean,
        authRejected: Boolean,
        autoSyncEnabled: Boolean,
        historyFailed: Boolean,
        favoritesFailed: Boolean,
        writeFailed: Boolean,
        hasPendingWrites: Boolean,
    ): ForegroundAction {
        if (!loggedIn || busy || writeRunning || authRejected) return ForegroundAction.NONE
        if (historyFailed || favoritesFailed) return ForegroundAction.REFRESH
        if (!needsInitialMergeChoice && (writeFailed || (autoSyncEnabled && hasPendingWrites))) {
            return ForegroundAction.SYNC_LOCAL
        }
        return ForegroundAction.NONE
    }
}
