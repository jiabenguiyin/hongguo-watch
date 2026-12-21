// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.data.redfruit

import kotlinx.coroutines.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class RedfruitSyncRetryPolicyTest {
    @Test
    fun authRejectedAndCancellationAreNeverAutoRetried() {
        assertFalse(RedfruitSyncRetryPolicy.isRetryableError(CancellationException("cancel")))
        assertFalse(RedfruitSyncRetryPolicy.isRetryableError(IllegalArgumentException("bad row")))
        assertFalse(RedfruitSyncRetryPolicy.isRetryableError(IllegalStateException("bad state")))
        assertFalse(
            RedfruitSyncRetryPolicy.isRetryableError(
                RedfruitCloudException("expired", authenticationRejected = true, httpStatus = 401),
            ),
        )
        assertFalse(
            RedfruitSyncRetryPolicy.isRetryableError(
                RedfruitCloudException("unauthorized", authenticationRejected = false, httpStatus = 401),
            ),
        )
        assertTrue(RedfruitSyncRetryPolicy.isRetryableError(IOException("timeout")))
        assertTrue(
            RedfruitSyncRetryPolicy.isRetryableError(
                RedfruitCloudException("rate limited", httpStatus = 429),
            ),
        )
        assertFalse(
            RedfruitSyncRetryPolicy.isFastReadRetryable(
                RedfruitCloudException("rate limited", httpStatus = 429),
            ),
        )
        assertTrue(RedfruitSyncRetryPolicy.isFastReadRetryable(IOException("reset")))
    }

    @Test
    fun backoffDelaysAreBoundedAndRespectRateLimits() {
        assertEquals(4_000L, RedfruitSyncRetryPolicy.nextBackoffDelayMs(0))
        assertEquals(12_000L, RedfruitSyncRetryPolicy.nextBackoffDelayMs(1))
        assertEquals(30_000L, RedfruitSyncRetryPolicy.nextBackoffDelayMs(2))
        assertNull(RedfruitSyncRetryPolicy.nextBackoffDelayMs(3))
        assertEquals(15_000L, RedfruitSyncRetryPolicy.nextBackoffDelayMs(0, httpStatus = 429))
    }

    @Test
    fun foregroundRecoversFailedReadsFailedWritesAndPendingQueuesImmediately() {
        assertEquals(
            RedfruitSyncRetryPolicy.ForegroundAction.REFRESH,
            RedfruitSyncRetryPolicy.foregroundAction(
                loggedIn = true,
                busy = false,
                writeRunning = false,
                needsInitialMergeChoice = false,
                authRejected = false,
                autoSyncEnabled = true,
                avatarMissing = false,
                historyFailed = true,
                favoritesFailed = false,
                writeFailed = false,
                hasPendingWrites = false,
                nowMs = 10_000L,
                lastRefreshAtMs = 9_500L,
                refreshIntervalMs = 45_000L,
            ),
        )
        assertEquals(
            RedfruitSyncRetryPolicy.ForegroundAction.SYNC_LOCAL,
            RedfruitSyncRetryPolicy.foregroundAction(
                loggedIn = true,
                busy = false,
                writeRunning = false,
                needsInitialMergeChoice = false,
                authRejected = false,
                autoSyncEnabled = true,
                avatarMissing = false,
                historyFailed = false,
                favoritesFailed = false,
                writeFailed = true,
                hasPendingWrites = false,
                nowMs = 10_000L,
                lastRefreshAtMs = 9_500L,
                refreshIntervalMs = 45_000L,
            ),
        )
        assertEquals(
            RedfruitSyncRetryPolicy.ForegroundAction.SYNC_LOCAL,
            RedfruitSyncRetryPolicy.foregroundAction(
                loggedIn = true,
                busy = false,
                writeRunning = false,
                needsInitialMergeChoice = false,
                authRejected = false,
                autoSyncEnabled = true,
                avatarMissing = false,
                historyFailed = false,
                favoritesFailed = false,
                writeFailed = false,
                hasPendingWrites = true,
                nowMs = 10_000L,
                lastRefreshAtMs = 9_500L,
                refreshIntervalMs = 45_000L,
            ),
        )
        assertEquals(
            RedfruitSyncRetryPolicy.ForegroundAction.NONE,
            RedfruitSyncRetryPolicy.foregroundAction(
                loggedIn = true,
                busy = false,
                writeRunning = false,
                needsInitialMergeChoice = false,
                authRejected = true,
                autoSyncEnabled = true,
                avatarMissing = false,
                historyFailed = true,
                favoritesFailed = true,
                writeFailed = true,
                hasPendingWrites = true,
                nowMs = 100_000L,
                lastRefreshAtMs = 0L,
                refreshIntervalMs = 45_000L,
            ),
        )
    }

    @Test
    fun networkRecoveryOnlyFiresWhenSyncPreviouslyFailedOrHasPendingChanges() {
        assertEquals(
            RedfruitSyncRetryPolicy.ForegroundAction.NONE,
            RedfruitSyncRetryPolicy.networkRecoveryAction(
                loggedIn = true,
                busy = false,
                writeRunning = false,
                needsInitialMergeChoice = false,
                authRejected = false,
                autoSyncEnabled = true,
                historyFailed = false,
                favoritesFailed = false,
                writeFailed = false,
                hasPendingWrites = false,
            ),
        )
        assertEquals(
            RedfruitSyncRetryPolicy.ForegroundAction.REFRESH,
            RedfruitSyncRetryPolicy.networkRecoveryAction(
                loggedIn = true,
                busy = false,
                writeRunning = false,
                needsInitialMergeChoice = false,
                authRejected = false,
                autoSyncEnabled = true,
                historyFailed = false,
                favoritesFailed = true,
                writeFailed = false,
                hasPendingWrites = false,
            ),
        )
        assertEquals(
            RedfruitSyncRetryPolicy.ForegroundAction.SYNC_LOCAL,
            RedfruitSyncRetryPolicy.networkRecoveryAction(
                loggedIn = true,
                busy = false,
                writeRunning = false,
                needsInitialMergeChoice = false,
                authRejected = false,
                autoSyncEnabled = true,
                historyFailed = false,
                favoritesFailed = false,
                writeFailed = true,
                hasPendingWrites = false,
            ),
        )
    }
}
