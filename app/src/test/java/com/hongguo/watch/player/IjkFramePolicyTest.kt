package com.hongguo.watch.player

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class IjkFramePolicyTest {
    @Test
    fun lowAndStandardQualityKeepFullFrames() {
        assertFalse(IjkPlayerEngine.shouldDiscardNonRefFrames(true, true, "360p"))
        assertFalse(IjkPlayerEngine.shouldDiscardNonRefFrames(true, true, "480p"))
        assertFalse(IjkPlayerEngine.shouldDiscardNonRefFrames(true, true, "540p"))
        assertFalse(IjkPlayerEngine.shouldDiscardNonRefFrames(true, true, ""))
    }

    @Test
    fun highQualitySoftDecodeOnFragileSocDiscardsNonRef() {
        assertTrue(IjkPlayerEngine.shouldDiscardNonRefFrames(true, true, "720p"))
        assertTrue(IjkPlayerEngine.shouldDiscardNonRefFrames(true, true, "1080p"))
        assertFalse(IjkPlayerEngine.shouldDiscardNonRefFrames(false, true, "1080p"))
        assertFalse(IjkPlayerEngine.shouldDiscardNonRefFrames(true, false, "1080p"))
    }
}
