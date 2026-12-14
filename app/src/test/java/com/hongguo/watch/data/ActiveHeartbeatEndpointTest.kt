// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ActiveHeartbeatEndpointTest {
    @Test
    fun resolvesOriginWithCustomPortAndIdempotentPath() {
        assertEquals(
            "https://121.4.26.60:18768/terminal/heartbeat",
            ActiveHeartbeatEndpoint.resolve("https://121.4.26.60:18768"),
        )
        assertEquals(
            "https://stats.example.com/custom/terminal/heartbeat",
            ActiveHeartbeatEndpoint.resolve("https://stats.example.com/custom/"),
        )
        assertEquals(
            "https://stats.example.com:8443/terminal/heartbeat",
            ActiveHeartbeatEndpoint.resolve("https://stats.example.com:8443/terminal/heartbeat"),
        )
    }

    @Test
    fun neverSendsIdentityOverPlaintextOrToMalformedEndpoints() {
        for (url in listOf("http://121.4.26.60:18766", "http://example.com", "://",
            "https://", "https://user@example.com", "https://example.org/?query=1", "https://example.org/#fragment")) {
            assertNull(url, ActiveHeartbeatEndpoint.resolve(url))
        }
    }

    @Test
    fun blankUrlDisablesHeartbeat() {
        assertNull(ActiveHeartbeatEndpoint.resolve(""))
        assertNull(ActiveHeartbeatEndpoint.resolve("   "))
    }

    @Test
    fun formatsDeviceModelWithoutDuplicateBrand() {
        assertEquals(
            "CD_Watch_A",
            ActiveHeartbeatEndpoint.formatDeviceModel("CD_Watch_A", "CD_Watch_A"),
        )
        assertEquals(
            "Xiaomi Watch S3",
            ActiveHeartbeatEndpoint.formatDeviceModel("Xiaomi", "Watch S3"),
        )
        assertEquals(
            "Xiaomi M2102K1C",
            ActiveHeartbeatEndpoint.formatDeviceModel("xiaomi", "Xiaomi M2102K1C"),
        )
        assertEquals(
            "sdk_gwear_x86_64",
            ActiveHeartbeatEndpoint.formatDeviceModel("generic", "sdk_gwear_x86_64"),
        )
    }
}
