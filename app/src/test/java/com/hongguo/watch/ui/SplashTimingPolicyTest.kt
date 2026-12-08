// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class SplashTimingPolicyTest {
    @Test
    fun leavesTimeToReadBrandAfterEntrance() {
        assertEquals(320L, SplashTimingPolicy.visibleDurationMs(25L))
    }

    @Test
    fun shortensTheHoldWhenFirstFrameIsSlow() {
        assertEquals(190L, SplashTimingPolicy.visibleDurationMs(410L))
    }

    @Test
    fun addsNoDelayAfterBudgetIsSpent() {
        assertEquals(0L, SplashTimingPolicy.visibleDurationMs(650L))
    }
}
