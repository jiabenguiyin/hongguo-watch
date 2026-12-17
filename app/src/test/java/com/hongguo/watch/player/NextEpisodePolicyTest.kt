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
        assertFalse(NextEpisodePolicy.inWindow(3_999, 60_000))
        assertTrue(NextEpisodePolicy.inWindow(4_000, 60_000))
        assertTrue(NextEpisodePolicy.inWindow(1_500, 6_000))
        assertFalse(NextEpisodePolicy.inWindow(140_000, 270_000))
        assertTrue(NextEpisodePolicy.inWindow(150_000, 270_000))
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
