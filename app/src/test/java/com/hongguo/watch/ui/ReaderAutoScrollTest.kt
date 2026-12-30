package com.hongguo.watch.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReaderAutoScrollTest {
    @Test fun stoppingOnChapterFailurePreventsRepeatedNextChapterTriggers() {
        val auto = ReaderAutoScroll()
        auto.start(nowMs = 1_000L, frameNanos = 1_000_000_000L)

        // Hold period right after starting.
        assertEquals(
            ReaderAutoScroll.Step.PAUSED,
            auto.step(2_000L, 2_000_000_000L, canScroll = true, speedPxPerSec = 30f) { true },
        )
        // First frame at end starts the dwell timer.
        assertEquals(
            ReaderAutoScroll.Step.SCROLLED,
            auto.step(2_300L, 2_300_000_000L, canScroll = true, speedPxPerSec = 30f) { true },
        )
        // After 1.2s at chapter end, trigger next chapter once.
        assertEquals(
            ReaderAutoScroll.Step.NEXT_CHAPTER,
            auto.step(3_500L, 3_500_000_000L, canScroll = true, speedPxPerSec = 30f) { true },
        )

        // Next chapter fails (e.g. offline and uncached) -> stopAuto() halts cleanly.
        assertTrue(auto.stop())
        assertFalse(auto.active)
        assertFalse(auto.stop())
        assertEquals(
            ReaderAutoScroll.Step.STOPPED,
            auto.step(5_000L, 5_000_000_000L, canScroll = true, speedPxPerSec = 30f) { true },
        )
    }

    @Test fun losingWindowFocusPausesScrollingAndResetsEndDwell() {
        val auto = ReaderAutoScroll()
        auto.start(nowMs = 0L, frameNanos = 0L)
        var scrolled = 0f

        // Start end-dwell after hold period.
        assertEquals(
            ReaderAutoScroll.Step.SCROLLED,
            auto.step(1_500L, 1_500_000_000L, canScroll = true, speedPxPerSec = 20f) { px ->
                scrolled += px
                true
            },
        )
        assertTrue(scrolled > 0f)
        val beforePause = scrolled

        // Overlay or dialog takes focus -> must pause and clear dwell timer.
        assertEquals(
            ReaderAutoScroll.Step.PAUSED,
            auto.step(2_500L, 2_500_000_000L, canScroll = false, speedPxPerSec = 20f) { px ->
                scrolled += px
                true
            },
        )
        assertEquals(beforePause, scrolled, 0.0001f)

        // Focus returns -> dwell timer restarts instead of immediately flipping chapter.
        assertEquals(
            ReaderAutoScroll.Step.SCROLLED,
            auto.step(2_800L, 2_800_000_000L, canScroll = true, speedPxPerSec = 20f) { true },
        )
        assertEquals(
            ReaderAutoScroll.Step.NEXT_CHAPTER,
            auto.step(4_000L, 4_000_000_000L, canScroll = true, speedPxPerSec = 20f) { true },
        )
    }

    @Test fun touchAndNewChapterHoldPauseUntilGraceWindowElapses() {
        val auto = ReaderAutoScroll()
        auto.start(nowMs = 0L, frameNanos = 0L)

        auto.onTouchDown()
        assertEquals(
            ReaderAutoScroll.Step.PAUSED,
            auto.step(50_000L, 50_000_000_000L, canScroll = true, speedPxPerSec = 20f) { false },
        )

        auto.onTouchUp(50_000L)
        assertEquals(
            ReaderAutoScroll.Step.PAUSED,
            auto.step(51_100L, 51_100_000_000L, canScroll = true, speedPxPerSec = 20f) { false },
        )
        assertEquals(
            ReaderAutoScroll.Step.SCROLLED,
            auto.step(51_250L, 51_250_000_000L, canScroll = true, speedPxPerSec = 20f) { false },
        )

        auto.onChapterShown(60_000L)
        assertEquals(
            ReaderAutoScroll.Step.PAUSED,
            auto.step(61_700L, 61_700_000_000L, canScroll = true, speedPxPerSec = 20f) { false },
        )
        assertEquals(
            ReaderAutoScroll.Step.SCROLLED,
            auto.step(61_850L, 61_850_000_000L, canScroll = true, speedPxPerSec = 20f) { false },
        )
    }
}
