// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.cast

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CastVolumeReadFenceTest {
    @Test fun onlyTheCurrentForegroundGenerationCanPublish() {
        val fence = CastVolumeReadFence()
        assertFalse(fence.accepts(fence.generation, 13, 0))
        assertTrue(fence.setVisible(true))
        val original = fence.generation
        assertTrue(fence.accepts(original, 13, 10))
        assertFalse(fence.setVisible(true))
        assertEquals(original, fence.generation)
        assertTrue(fence.setVisible(false))
        assertFalse(fence.accepts(original, 14, 20))
        assertFalse(fence.accepts(fence.generation, 14, 30))
        assertTrue(fence.setVisible(true))
        assertFalse(fence.accepts(original, 14, 40))
        assertTrue(fence.accepts(fence.generation, 14, 40))
    }

    @Test fun delayedOldReadDoesNotOverwriteWriteButExternalChangeWinsAfterGrace() {
        val fence = CastVolumeReadFence(settleMillis = 1_800L)
        fence.setVisible(true)
        val preWrite = fence.generation
        fence.writeStarted()
        fence.writeAccepted(23, 500)
        val afterWrite = fence.generation
        assertFalse(fence.accepts(preWrite, 13, 2_500))
        assertFalse(fence.accepts(afterWrite, 13, 2_299))
        assertTrue(fence.accepts(afterWrite, 23, 1_000))
        assertTrue(fence.accepts(afterWrite, 17, 2_300))
        assertTrue(fence.accepts(afterWrite, 13, 2_301))
    }

    @Test fun aFastSecondWriteReplacesTheFirstAndResumeStillConverges() {
        val fence = CastVolumeReadFence(settleMillis = 1_800L)
        fence.setVisible(true)
        fence.writeStarted()
        fence.writeAccepted(23, 100)
        val firstRead = fence.generation
        fence.writeStarted()
        fence.writeAccepted(33, 700)
        assertFalse(fence.accepts(firstRead, 23, 3_000))
        assertFalse(fence.accepts(fence.generation, 23, 2_450))
        assertTrue(fence.accepts(fence.generation, 33, 2_450))
        fence.setVisible(false)
        assertFalse(fence.accepts(fence.generation, 42, 3_000))
        fence.setVisible(true)
        assertTrue(fence.accepts(fence.generation, 42, 3_000))
    }

    @Test fun aFailedWriteInvalidatesOlderQueriesWithoutCreatingASuppressionWindow() {
        val fence = CastVolumeReadFence()
        fence.setVisible(true)
        val old = fence.generation
        fence.writeStarted()
        assertFalse(fence.accepts(old, 17, 0))
        assertTrue(fence.accepts(fence.generation, 17, 0))
    }

    @Test fun fastIndependentPressesRemainOrderedAndQueueIsBoundedAndClearable() {
        val queue = CastVolumePressQueue(capacity = 2)
        assertTrue(queue.offer(1, CastVolumeInput.PHONE_KEY))
        assertTrue(queue.offer(-1, CastVolumeInput.PANEL))
        assertFalse(queue.offer(1, CastVolumeInput.PHONE_KEY))
        assertEquals(CastVolumePress(1, CastVolumeInput.PHONE_KEY), queue.poll())
        assertTrue(queue.hasPending)
        assertEquals(CastVolumePress(-1, CastVolumeInput.PANEL), queue.poll())
        assertNull(queue.poll())
        assertTrue(queue.offer(1, CastVolumeInput.PANEL))
        queue.clear()
        assertFalse(queue.hasPending)
    }
}
