package com.hongguo.watch.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class ReaderScrollPercentTest {
    @Test fun progressFollowsTheCharacterOffsetAcrossReflow() {
        assertEquals(5, readerScrollPercent(119, 2_000, false))
        assertEquals(6, readerScrollPercent(120, 2_000, false))
        assertEquals(50, readerScrollPercent(32_000_000, 64_000_000, false))
        assertEquals(0, readerScrollPercent(-1, 100, false))
        assertEquals(0, readerScrollPercent(0, 0, false))
    }

    @Test fun onlyTheEndOfAChapterShowsOneHundredPercent() {
        assertEquals(99, readerScrollPercent(100, 100, false))
        assertEquals(100, readerScrollPercent(95, 100, true))
        assertEquals(100, readerScrollPercent(0, 12, true))
    }
}
