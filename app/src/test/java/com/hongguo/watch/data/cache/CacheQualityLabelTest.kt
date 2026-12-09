// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.data.cache

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CacheQualityLabelTest {
    @Test
    fun stripsSilentCompatSuffix() {
        assertEquals("1080p", CacheQualityLabel.sanitize("1080p（兼容）"))
        assertEquals("1080p", CacheQualityLabel.sanitize("1080p(兼容)"))
        assertEquals("480p", CacheQualityLabel.sanitize("480p"))
        assertEquals("auto", CacheQualityLabel.sanitize("auto"))
    }

    @Test
    fun heightAndExceedsCap() {
        assertEquals(1080, CacheQualityLabel.heightOrZero("1080p（兼容）"))
        assertEquals(480, CacheQualityLabel.heightOrZero("480p"))
        assertTrue(CacheQualityLabel.exceedsCap("1080p（兼容）", 480))
        assertFalse(CacheQualityLabel.exceedsCap("480p", 480))
        assertFalse(CacheQualityLabel.exceedsCap("auto", 480))
    }
}
