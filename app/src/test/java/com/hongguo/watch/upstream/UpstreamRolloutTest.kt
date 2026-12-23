// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.upstream

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class UpstreamRolloutTest {
    @Test
    fun bucketIsStableAndInRange() {
        for (i in 0 until 100) {
            val id = "install-%04d".format(i)
            val first = UpstreamRollout.bucketFor(id)
            val second = UpstreamRollout.bucketFor(id)
            assertTrue(first in 0..99)
            assertEquals(first, second)
        }
        assertEquals(0, UpstreamRollout.bucketFor(""))
        assertEquals(0, UpstreamRollout.bucketFor("   "))
        val buckets = (0 until 100).map { UpstreamRollout.bucketFor("install-$it") }.toSet()
        assertTrue("hash should spread over multiple buckets", buckets.size > 5)
    }

    @Test
    fun clientHashIsStablePseudonym() {
        val first = UpstreamRollout.clientHash("install-1")
        val second = UpstreamRollout.clientHash("install-1")
        assertTrue(Regex("[0-9a-f]{16}").matches(first))
        assertEquals(first, second)
        assertNotEquals(first, UpstreamRollout.clientHash("install-2"))
        assertEquals("", UpstreamRollout.clientHash(""))
    }
}
