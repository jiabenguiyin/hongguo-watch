// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SplashTimingPolicyTest {
    @Test
    fun waitsUntilEnterFinishesEvenIfHomeReady() {
        assertFalse(
            SplashTimingPolicy.shouldDismiss(
                visibleElapsedMs = 80L,
                artificialElapsedMs = 100L,
                homeReady = true,
                enterFinished = false,
            ),
        )
    }

    @Test
    fun earlyDismissWhenHomeReadyAndEnterDone() {
        assertTrue(
            SplashTimingPolicy.shouldDismiss(
                visibleElapsedMs = 160L,
                artificialElapsedMs = 200L,
                homeReady = true,
                enterFinished = true,
            ),
        )
    }

    @Test
    fun maxVisibleForcesDismiss() {
        assertTrue(
            SplashTimingPolicy.shouldDismiss(
                visibleElapsedMs = SplashTimingPolicy.MAX_VISIBLE_MS,
                artificialElapsedMs = 300L,
                homeReady = false,
                enterFinished = false,
            ),
        )
    }

    @Test
    fun maxArtificialForcesDismiss() {
        assertTrue(
            SplashTimingPolicy.shouldDismiss(
                visibleElapsedMs = 100L,
                artificialElapsedMs = SplashTimingPolicy.MAX_ARTIFICIAL_MS,
                homeReady = false,
                enterFinished = false,
            ),
        )
    }

    @Test
    fun noMinVisibleForced() {
        assertTrue(
            SplashTimingPolicy.shouldDismiss(
                visibleElapsedMs = 1L,
                artificialElapsedMs = 1L,
                homeReady = true,
                enterFinished = true,
            ),
        )
    }

    @Test
    fun fadeBudgetFitsArtificialCap() {
        val latest = SplashTimingPolicy.latestFadeStartVisibleMs()
        assertTrue(latest + SplashTimingPolicy.FADE_OUT_MS <= SplashTimingPolicy.MAX_ARTIFICIAL_MS)
        assertTrue(latest <= SplashTimingPolicy.MAX_VISIBLE_MS)
    }
}
