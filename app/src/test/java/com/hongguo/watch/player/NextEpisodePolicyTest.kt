package com.hongguo.watch.player

import com.hongguo.watch.player.NextEpisodePolicy.Connection
import com.hongguo.watch.player.NextEpisodePolicy.Decision
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NextEpisodePolicyTest {
    @Test fun noPreferenceLoadsOnWifiAndAsksOnData() {
        val initial = NextEpisodePolicy(NextEpisodeMode.fromStorage(null), false)
        assertEquals(Decision.LOAD, initial.decide(Connection.WIFI))
        assertEquals(Decision.ASK, initial.decide(Connection.DATA))
    }

    @Test fun explicitDecisionsSurviveReopenAndNeverAskAgain() {
        for (mode in listOf(NextEpisodeMode.OFF, NextEpisodeMode.WIFI, NextEpisodeMode.ALL)) {
            val stored = NextEpisodePolicy(NextEpisodeMode.fromStorage(mode.name), false)
            assertEquals(if (mode == NextEpisodeMode.ALL) Decision.LOAD else Decision.SKIP, stored.decide(Connection.DATA))
            assertEquals(if (mode == NextEpisodeMode.OFF) Decision.SKIP else Decision.LOAD, stored.decide(Connection.WIFI))
        }
        assertEquals(NextEpisodeMode.WIFI, NextEpisodeMode.fromStorage("bad"))
    }

    @Test fun offlineAndPlaybackWifiOnlyNeverUseDataOrAsk() {
        for (mode in NextEpisodeMode.entries) {
            assertEquals(Decision.SKIP, NextEpisodePolicy(mode, true).decide(Connection.DATA))
            assertEquals(Decision.SKIP, NextEpisodePolicy(mode, false).decide(Connection.OFFLINE))
        }
    }

    @Test fun avoidsStartupAndDoesNotLoadTooEarlyOrAfterCompletion() {
        assertFalse(NextEpisodePolicy.inWindow(0, 0))
        // 短剧未过半不预读，避免快速划剧浪费电与流量
        assertFalse(NextEpisodePolicy.inWindow(3_999, 60_000))
        assertFalse(NextEpisodePolicy.inWindow(29_999, 60_000))
        assertTrue(NextEpisodePolicy.inWindow(30_000, 60_000))
        assertFalse(NextEpisodePolicy.inWindow(2_999, 6_000))
        assertTrue(NextEpisodePolicy.inWindow(3_000, 6_000))
        // 长集只在最后 45 秒内才预读下一集
        assertFalse(NextEpisodePolicy.inWindow(224_999, 270_000))
        assertTrue(NextEpisodePolicy.inWindow(225_000, 270_000))
        assertFalse(NextEpisodePolicy.inWindow(90_000, 90_000))
    }

    @Test fun onlyAnImmediateOnlineNeighbourIsEligible() {
        val rules = NextEpisodePolicy(NextEpisodeMode.ALL, false)
        val ids = listOf("one", "two", "three")
        assertEquals("three", rules.candidate(ids, 1, false, false, false))
        assertNull(rules.candidate(ids, 2, false, false, false))
        assertNull(rules.candidate(ids, -1, false, false, false))
        assertNull(rules.candidate(listOf("one", "", "three"), 0, false, false, false))
        assertNull(rules.candidate(listOf("one", "one"), 0, false, false, false))
        assertNull(rules.candidate(ids, 1, true, false, false))
        assertNull(rules.candidate(ids, 1, false, true, false))
        assertNull(rules.candidate(ids, 1, false, false, true))
        assertNull(rules.copy(mode = NextEpisodeMode.OFF).candidate(ids, 1, false, false, false))
    }
}
