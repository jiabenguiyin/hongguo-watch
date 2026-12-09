package com.hongguo.watch.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdateMirrorProbeTest {
    @Test
    fun rankOrdersBySpeedThenLatencyAndDropsUnreachable() {
        val ranked = UpdateMirrorProbe.rank(
            listOf(
                UpdateMirrorProbe.Result("slow", reachable = true, latencyMs = 40, speedMbps = 1.0),
                UpdateMirrorProbe.Result("fast", reachable = true, latencyMs = 80, speedMbps = 5.0),
                UpdateMirrorProbe.Result("dead", reachable = false),
                UpdateMirrorProbe.Result("lat-only-a", reachable = true, latencyMs = 30, speedMbps = null),
                UpdateMirrorProbe.Result("lat-only-b", reachable = true, latencyMs = 10, speedMbps = null),
            ),
        )
        assertEquals(listOf("fast", "slow", "lat-only-b", "lat-only-a"), ranked)
    }

    @Test
    fun rankEmptyWhenNothingReachable() {
        assertTrue(
            UpdateMirrorProbe.rank(
                listOf(
                    UpdateMirrorProbe.Result("a", reachable = false),
                    UpdateMirrorProbe.Result("b", reachable = false),
                ),
            ).isEmpty(),
        )
    }

    @Test
    fun sanitizeRankedKeysKeepsCatalogOnly() {
        assertEquals(
            listOf("tvv.tw", "fastgit.cc"),
            UpdateMirrorPolicy.sanitizeRankedKeys(
                listOf("tvv.tw", "gh.meali.top", "ghfast.top", "fastgit.cc", "tvv.tw", "evil.example"),
            ),
        )
    }
}
