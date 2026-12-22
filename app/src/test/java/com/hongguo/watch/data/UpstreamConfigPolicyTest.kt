// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.data

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UpstreamConfigPolicyTest {
    @Test
    fun fetchesWhenNoActiveConfigOrForced() {
        assertTrue(UpstreamConfigPolicy.shouldFetch(nowMs = 1_000_000, fetchedAtMs = 999_000, hasActiveConfig = false))
        assertTrue(UpstreamConfigPolicy.shouldFetch(nowMs = 1_000_000, fetchedAtMs = 1_000_000, hasActiveConfig = true, force = true))
        assertTrue(UpstreamConfigPolicy.shouldFetch(nowMs = 1_000_000, fetchedAtMs = 0, hasActiveConfig = true))
    }

    @Test
    fun respectsTtlAndClockGoingBackwards() {
        val now = 10_000_000_000L
        assertFalse(
            UpstreamConfigPolicy.shouldFetch(
                nowMs = now,
                fetchedAtMs = now - UpstreamConfigPolicy.TTL_MS + 1,
                hasActiveConfig = true,
            ),
        )
        assertTrue(
            UpstreamConfigPolicy.shouldFetch(
                nowMs = now,
                fetchedAtMs = now - UpstreamConfigPolicy.TTL_MS,
                hasActiveConfig = true,
            ),
        )
        assertTrue(
            UpstreamConfigPolicy.shouldFetch(
                nowMs = now,
                fetchedAtMs = now + 5_000,
                hasActiveConfig = true,
            ),
        )
    }
}
