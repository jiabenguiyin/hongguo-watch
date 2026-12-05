// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.upstream

import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MetaSecPlaybackTest {
    @Test
    fun experimentalDefaultsOffOnJvm() {
        MetaSecPlayback.setExperimentalEnabled(false)
        // 重复关闭应保持幂等（冷启动默认关时不应强行 reset 引擎）。
        MetaSecPlayback.setExperimentalEnabled(false)
        assertFalse(MetaSecPlayback.isExperimentalEnabled())
        assertFalse(MetaSecPlayback.isAvailable())
        assertNull(MetaSecPlayback.signerOrNull(VendorConstants.device))
    }

    @Test
    fun emptyLadderWithMetaSecFallsBackToV5() {
        val empty = EmptyPlaybackResponseException(
            "stage=mobile-model empty_hosts=a,b",
            allCompatibilityModelsEmpty = true,
        )
        assertTrue(MetaSecPlayback.shouldFallbackToV5OnEmpty(usedMetaSecSigner = true, empty = empty))
        assertFalse(MetaSecPlayback.shouldFallbackToV5OnEmpty(usedMetaSecSigner = false, empty = empty))
        assertFalse(
            MetaSecPlayback.shouldFallbackToV5OnEmpty(
                usedMetaSecSigner = true,
                empty = EmptyPlaybackResponseException("partial", allCompatibilityModelsEmpty = false),
            ),
        )
    }
}
