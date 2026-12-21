// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.data.redfruit

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.io.InterruptedIOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

internal enum class SyncIssue {
    TIMEOUT, DNS, CONNECTION, RATE_LIMIT, SESSION, HISTORY, FAVORITES, BOTH, STORAGE, SERVICE;

    val reconnectable get() = this == TIMEOUT || this == DNS || this == CONNECTION

    companion object {
        fun classify(error: Throwable): SyncIssue = when (error) {
            is TimeoutCancellationException, is InterruptedIOException -> TIMEOUT
            is UnknownHostException -> DNS
            is RedfruitCloudException -> when {
                error.authenticationRejected || error.httpStatus == 401 -> SESSION
                error.httpStatus == 429 -> RATE_LIMIT
                error.httpStatus == 408 || error.httpStatus == 504 -> TIMEOUT
                else -> error.issue ?: SERVICE
            }
            is IOException -> CONNECTION
            else -> SERVICE
        }

        fun unconfirmed(history: Boolean, favorites: Boolean): SyncIssue = when {
            history && favorites -> BOTH
            history -> HISTORY
            favorites -> FAVORITES
            else -> SERVICE
        }
    }
}

/** 注册监听会立即回报现有默认网络，只有断开重连或切换网络才触发恢复。 */
internal class SyncNetworkTransitions<T : Any>(private var last: T?) {
    fun lost(network: T) { if (last == network) last = null }
    fun available(network: T): Boolean {
        if (last == network) return false
        last = network
        return true
    }
}

internal suspend fun <T : Any> boundedLibraryRead(timeoutMs: Long = 24_000L, block: suspend () -> T): T =
    withTimeoutOrNull(timeoutMs) { block() } ?: throw SocketTimeoutException("cloud read timeout")


/**
 * 红果云端自动同步的容错与自愈策略（纯函数，无 Android 依赖，便于单测）。
 *
 * 解决手表弱网 / 休眠断连 / 字节上游读副本短暂最终一致性延迟导致的偶发同步失败：
 * - 幂等读（history / favorites）：遇到非鉴权瞬时错误快速补读 1 次；
 * - 写后回读确认（uploadProgress / setFavorite / deleteHistory）：若首次回读未追平，
 *   只做只读补查（绝不重复写），等待副本收敛；
 * - 拉取失败有界退避，写入失败保留本机待确认记录。
 */
internal object RedfruitSyncRetryPolicy {
    val BACKOFF_DELAYS_MS: List<Long> = listOf(4_000L, 12_000L, 30_000L)
    val CONFIRM_READBACK_DELAYS_MS: List<Long> = listOf(900L, 1_800L)
    const val READ_TRANSIENT_RETRY_DELAY_MS: Long = 800L
    const val NETWORK_RECOVERY_SETTLE_DELAY_MS: Long = 1_200L
    private const val RATE_LIMIT_MIN_DELAY_MS: Long = 15_000L

    fun isRetryableError(error: Throwable): Boolean {
        if (error is CancellationException) return false
        if (error is IllegalArgumentException || error is IllegalStateException) return false
        if (error is RedfruitCloudException) {
            if (error.authenticationRejected) return false
            val code = error.httpStatus
            return SyncIssue.classify(error).reconnectable || code == 429 || (code != null && code in 500..599)
        }
        return error is IOException
    }

    // 写入可能已经生效。自动恢复只在真实网络变化时进行，不因返回账号页重放。
    fun recoverWrite(auto: Boolean, failed: Boolean, issue: SyncIssue?, networkChanged: Boolean): Boolean =
        auto && (!failed || (networkChanged && issue?.reconnectable == true))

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
