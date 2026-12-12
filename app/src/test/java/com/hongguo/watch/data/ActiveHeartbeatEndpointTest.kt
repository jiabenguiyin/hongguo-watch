// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ActiveHeartbeatEndpointTest {
    @Test
    fun resolvesOriginWithCustomPortAndIdempotentPath() {
        assertEquals(
            "http://121.4.26.60:18769/terminal/heartbeat",
            ActiveHeartbeatEndpoint.resolve("http://121.4.26.60:18769"),
        )
        assertEquals(
            "http://121.4.26.60:18769/terminal/heartbeat",
            ActiveHeartbeatEndpoint.resolve("http://121.4.26.60:18769/"),
        )
        assertEquals(
            "https://stats.example.com:8443/terminal/heartbeat",
            ActiveHeartbeatEndpoint.resolve("https://stats.example.com:8443/terminal/heartbeat"),
        )
    }

    @Test
    fun blankUrlDisablesHeartbeat() {
        assertNull(ActiveHeartbeatEndpoint.resolve(""))
        assertNull(ActiveHeartbeatEndpoint.resolve("   "))
    }
}
