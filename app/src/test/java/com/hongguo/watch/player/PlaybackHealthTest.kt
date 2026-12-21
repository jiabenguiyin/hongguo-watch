package com.hongguo.watch.player

import org.junit.Assert.*
import org.junit.Test

class PlaybackHealthTest {
    @Test fun slowSourceAloneDoesNotTriggerFallbackOrContinuousLogs() {
        val h = PlaybackHealth()
        assertTrue(h.due(0, 0))
        assertNull(h.sample(0, 0, 0, 3500))
        assertFalse(h.due(4999, 6))
        assertTrue(h.due(5000, 2))
        val sample = h.sample(5000, 50, 0, 3900)!!
        assertTrue(sample.log)
        assertEquals(6L, sample.uiDelayMs)
        assertFalse(h.busy(5000))
        assertFalse(h.sample(10000, 110, 1, 4500)!!.log)
    }

    @Test fun pressureIsTemporaryAndDoesNotAccumulateAcrossSeeksOrEpisodeSwitch() {
        val h = PlaybackHealth()
        h.sample(50, 15, 2, 890)
        val sample = h.sample(5050, 100, 20, 640)!!
        assertEquals(85, sample.output)
        assertEquals(18, sample.drops)
        assertTrue(sample.busy)
        assertTrue(h.busy(5051))
        assertFalse(h.busy(17050))
        h.interrupt()
        assertNull(h.sample(19000, 12, 0, 3))
        h.due(20000, 270)
        assertTrue(h.sample(24000, 151, 1, 1500)!!.busy)
        h.reset()
        assertFalse(h.busy(24001))
        assertNull(h.sample(24001, 0, 0, 0))
    }

    @Test fun interruptedIntervalsAndDecoderRestartsDoNotCreateFakeDrops() {
        val h = PlaybackHealth()
        h.sample(10, 120, 30, 1500)
        assertNull(h.sample(5010, 5, 0, 5700))
        assertNull(h.sample(29000, 300, 49, 3000))
        assertFalse(h.busy(29001))
        assertFalse(h.sample(34000, 445, 53, 2700)!!.busy)
    }

    @Test fun clockLagUsesPlaybackRateAndExcludesPauseAndSeek() {
        val h = PlaybackHealth()
        h.sample(0, 0, 0, 3500, 0, 0.5f)
        val slowMotion = h.sample(5000, 60, 0, 3500, 2500, 0.5f)!!
        assertEquals(0L, slowMotion.clockLagMs)
        assertFalse(slowMotion.busy)
        h.interrupt()
        assertNull(h.sample(12000, 62, 0, 4000, 35000, 1f))
        val stalled = h.sample(17000, 106, 0, 4100, 37000, 1f)!!
        assertTrue(stalled.busy)
        assertEquals(3000L, stalled.clockLagMs)
        assertEquals(0, stalled.drops)
        assertTrue(stalled.log)
    }
}
