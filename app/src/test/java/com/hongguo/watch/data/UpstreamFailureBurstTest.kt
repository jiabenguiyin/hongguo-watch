// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.data

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UpstreamFailureBurstTest {
    @Test
    fun triggersAfterThreeFailuresInsideWindowAndRespectsCooldown() {
        val gate = UpstreamFailureBurst()
        assertFalse(gate.note(1_000))
        assertFalse(gate.note(2_000))
        assertTrue(gate.note(3_000))
        // 10 分钟冷却内即使再次凑满也不触发。
        assertFalse(gate.note(4_000))
        assertFalse(gate.note(5_000))
        assertFalse(gate.note(6_000))
        // 冷却结束后重新计数。
        assertFalse(gate.note(3_000 + 10 * 60_000L + 1))
        assertFalse(gate.note(3_000 + 10 * 60_000L + 2))
        assertTrue(gate.note(3_000 + 10 * 60_000L + 3))
    }

    @Test
    fun slowFailuresOutsideWindowDoNotTrigger() {
        val gate = UpstreamFailureBurst()
        assertFalse(gate.note(0))
        assertFalse(gate.note(61_000))
        assertFalse(gate.note(122_000))
        assertFalse(gate.note(183_000))
        assertFalse(gate.note(183_001))
        assertTrue(gate.note(183_002))
    }
}
