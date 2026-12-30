package com.hongguo.watch.ui

import org.junit.Assert.*
import org.junit.Test

class WatchPageInputTest {
    @Test fun singleDeliveryAndAxisFallback() {
        assertEquals(-1, WatchPageInput.step(1f, -1f))
        assertEquals(1, WatchPageInput.step(0f, -1f))
        assertEquals(-1, WatchPageInput.step(Float.NaN, 1f))
        assertNull(WatchPageInput.step(0f, Float.POSITIVE_INFINITY))
        assertNull(WatchPageInput.step(0f, 0f))
    }
    @Test fun protectCenterAndRejectSmallDrags() {
        fun action(x:Float,dx:Float=0f,dy:Float=0f) = WatchPageInput.action(400,460,x,dx,dy,10)
        assertEquals(0,action(128f))
        assertEquals(0,action(272f))
        assertEquals(1,action(300f))
        assertEquals(-1,action(115f))
        assertEquals(1,action(115f,-60f))
        assertEquals(-1,action(300f,0f,90f))
        assertNull(action(300f,24f))
        assertNull(action(0f,Float.NaN))
    }

    @Test fun fullScreenTapTurnsForwardAnywhereWhileSwipesStillNavigateBack() {
        fun tapOrSwipe(x: Float, dx: Float = 0f, dy: Float = 0f) =
            WatchPageInput.action(400, 460, x, dx, dy, 10, fullScreenTap = true)
        assertEquals(1, tapOrSwipe(40f))
        assertEquals(1, tapOrSwipe(200f))
        assertEquals(1, tapOrSwipe(360f))
        assertEquals(-1, tapOrSwipe(120f, dx = 70f))
        assertEquals(-1, tapOrSwipe(200f, dy = 90f))
        assertEquals(1, tapOrSwipe(200f, dx = -70f))
        assertNull(tapOrSwipe(200f, dx = 22f))
    }
    @Test fun coversEveryChapterWithoutOverlap() {
        for (n in listOf(1,49,50,51,60,61,1000,1001,12000)) {
            val groups=ChapterGroups(n)
            assertEquals((0 until n).toList(),(0 until groups.count).flatMap { groups.range(it) })
            assertTrue(n-1 in groups.range(groups.groupOf(n-1)))
        }
        assertEquals("51",ChapterGroups(51).label(1))
    }

    @Test fun filteredDirectoryReportsTheActualChapterRange() {
        val saved = (1..80).filterNot { it in listOf(1, 3, 17, 49, 50) }
        val groups = ChapterGroups(saved.size)
        assertEquals("2 - 55", groups.label(0) { saved[it] })
        assertEquals("56 - 80", groups.label(1) { saved[it] })
        assertEquals("第 1 组", groups.label(0) { null })
    }
}
