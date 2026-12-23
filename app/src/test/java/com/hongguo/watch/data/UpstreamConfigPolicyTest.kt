// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.data

import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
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

    @Test
    fun generationMustNotGoBackwards() {
        assertTrue(UpstreamConfigPolicy.generationAccepted(generation = 1, maxGeneration = 0))
        assertTrue(UpstreamConfigPolicy.generationAccepted(generation = 12, maxGeneration = 12))
        assertTrue(UpstreamConfigPolicy.generationAccepted(generation = 13, maxGeneration = 12))
        assertFalse(UpstreamConfigPolicy.generationAccepted(generation = 11, maxGeneration = 12))
        assertFalse(UpstreamConfigPolicy.generationAccepted(generation = 0, maxGeneration = 0))
    }

    @Test
    fun payloadDigestIsDeterministicAndContentSensitive() {
        val a = UpstreamConfigPolicy.payloadDigest("{\"generation\":1}")
        assertEquals(64, a.length)
        assertEquals(a, UpstreamConfigPolicy.payloadDigest("{\"generation\":1}"))
        assertFalse(a == UpstreamConfigPolicy.payloadDigest("{\"generation\":2}"))
    }
}
