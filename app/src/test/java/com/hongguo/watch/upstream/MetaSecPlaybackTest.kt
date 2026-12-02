// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.upstream

import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class MetaSecPlaybackTest {
    @Test
    fun experimentalDefaultsOffOnJvm() {
        MetaSecPlayback.setExperimentalEnabled(false)
        assertFalse(MetaSecPlayback.isExperimentalEnabled())
        assertFalse(MetaSecPlayback.isAvailable())
        assertNull(MetaSecPlayback.signerOrNull(VendorConstants.device))
    }
}
