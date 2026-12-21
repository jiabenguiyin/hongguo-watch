package com.hongguo.watch.player

import org.junit.Assert.assertEquals
import org.junit.Test

class PlaybackContinuityTest {
    @Test
    fun bufferingAndTextureGapsAreNotDoubleCounted() {
        val monitor = PlaybackContinuity()
        assertEquals(0L, monitor.frame(50))
        assertEquals(0L, monitor.buffering(true, 100))
        monitor.buffering(true, 300)
        assertEquals(0L, monitor.frame(850))
        assertEquals(1_000L, monitor.buffering(false, 1_100))
        assertEquals(0L, monitor.frame(1_150))
        assertEquals(900L, monitor.frame(2_050))
        assertEquals(0L, monitor.frame(3_100))
        assertEquals(0L, monitor.frame(12_000))
        assertEquals(600L, monitor.frame(12_600))
    }

    @Test
    fun pauseSeekOrSurfaceChangeDoesNotLookLikeStutter() {
        val monitor = PlaybackContinuity()
        repeat(40) { assertEquals(0L, monitor.frame(it * 42L)) }
        monitor.reset()
        assertEquals(0L, monitor.frame(50_000))
        monitor.buffering(true, 50_100)
        monitor.reset()
        assertEquals(0L, monitor.buffering(false, 99_000))
        assertEquals(0L, monitor.frame(99_010))
        assertEquals(0L, monitor.frame(99_045))
    }
}
