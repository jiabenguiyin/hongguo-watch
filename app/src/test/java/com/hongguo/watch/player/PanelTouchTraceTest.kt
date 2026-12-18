package com.hongguo.watch.player

import com.hongguo.watch.player.PanelTouchTrace.Button
import com.hongguo.watch.player.PanelTouchTrace.Entry
import com.hongguo.watch.player.PanelTouchTrace.Event
import com.hongguo.watch.player.PanelTouchTrace.Panel
import com.hongguo.watch.player.PanelTouchTrace.Region
import org.junit.Assert.assertEquals
import org.junit.Test

class PanelTouchTraceTest {
    @Test fun boundedAndExpires() {
        val b = PanelTouchTrace.Buffer(capacity = 2, ttlMs = 10)
        val a = Entry(1, Panel.DOWNLOAD_TASK, Event.DOWN, true, null, Region.TOP)
        val z = a.copy(time = 2, event = Event.UP)
        val c = a.copy(time = 3, event = Event.CLICK, button = Button.PAUSE, region = null)
        b.add(1, a)
        b.add(2, z)
        b.add(3, c)
        assertEquals(listOf(z, c), b.snapshot(10))
        assertEquals(listOf(c), b.snapshot(12))
        assertEquals(emptyList<Entry>(), b.snapshot(13))
    }

    @Test fun convertsMotionIntoOnlyCoarseRegions() {
        assertEquals(Region.TOP, PanelTouchTrace.region(0f, 99))
        assertEquals(Region.MIDDLE, PanelTouchTrace.region(33f, 99))
        assertEquals(Region.BOTTOM, PanelTouchTrace.region(66f, 99))
        assertEquals(Region.OUTSIDE, PanelTouchTrace.region(99f, 99))
        assertEquals(Region.OUTSIDE, PanelTouchTrace.region(Float.NaN, 99))
        assertEquals(Region.OUTSIDE, PanelTouchTrace.region(0f, 0))
    }
}
