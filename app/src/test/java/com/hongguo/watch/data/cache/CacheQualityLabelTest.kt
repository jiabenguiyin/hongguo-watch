// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.data.cache

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CacheQualityLabelTest {
    @Test
    fun stripsSilentCompatSuffixKeepsHardCarry() {
        assertEquals("1080p", CacheQualityLabel.sanitize("1080p（兼容）"))
        assertEquals("1080p", CacheQualityLabel.sanitize("1080p(兼容)"))
        assertEquals("1080p（硬扛）", CacheQualityLabel.sanitize("1080p（硬扛）"))
        assertEquals("480p", CacheQualityLabel.sanitize("480p"))
    }

    @Test
    fun withHardCarryAddsParenthesesNote() {
        assertEquals("1080p（硬扛）", CacheQualityLabel.withHardCarry("1080p"))
        assertEquals("1080p（硬扛）", CacheQualityLabel.withHardCarry("1080p（兼容）"))
        assertEquals("1080p（硬扛）", CacheQualityLabel.withHardCarry("1080p（硬扛）"))
        assertEquals("1080p（硬扛）", CacheQualityLabel.formatHeight(1080, hardCarry = true))
        assertEquals("480p", CacheQualityLabel.formatHeight(480, hardCarry = false))
        assertTrue(CacheQualityLabel.isHardCarry("1080p（硬扛）"))
        assertFalse(CacheQualityLabel.isHardCarry("1080p"))
    }

    @Test
    fun heightAndExceedsCap() {
        assertEquals(1080, CacheQualityLabel.heightOrZero("1080p（硬扛）"))
        assertEquals(1080, CacheQualityLabel.heightOrZero("1080p（兼容）"))
        assertEquals(480, CacheQualityLabel.heightOrZero("480p"))
        assertTrue(CacheQualityLabel.exceedsCap("1080p（硬扛）", 480))
        assertFalse(CacheQualityLabel.exceedsCap("480p", 480))
    }
}
