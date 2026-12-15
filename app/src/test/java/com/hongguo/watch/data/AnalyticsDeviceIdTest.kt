// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AnalyticsDeviceIdTest {
    private val appId = "com.hongguo.watch"

    @Test
    fun stableAcrossReinstallAndIndependentOfReleaseAndInstallId() {
        // Synthetic vector also locks the v1 namespace, separator and encoding.
        val expected = "v1:3b73e8e53210a6b673c78c791174d596784f37d7eff2c9188ba732f773f7736d"
        assertEquals(expected, AnalyticsDeviceId.derive(appId) { "fedcba9876543210" })
        assertEquals(expected, AnalyticsDeviceId.derive(appId) { " FEDCBA9876543210 " })
        assertEquals(AnalyticsDeviceId.derive(appId) { "0abcdef098765432" },
            AnalyticsDeviceId.derive(appId) { "abcdef098765432" })
    }

    @Test
    fun separatesAppsAndDevices() {
        val value = AnalyticsDeviceId.derive(appId) { "fedcba9876543210" }
        assertNotEquals(value, AnalyticsDeviceId.derive("example.other") { "fedcba9876543210" })
        assertNotEquals(value, AnalyticsDeviceId.derive(appId) { "fedcba9876543211" })
    }

    @Test
    fun unavailableMalformedAndKnownBrokenValuesFallBackToInstallOnly() {
        for (id in listOf(null, "", " ", "0", "null", "invalid!", "1234567890abcdef0",
            "0000000000000000", "FFFFFFFFFFFFFFFF", "9774d56d682e549c")) {
            assertNull(AnalyticsDeviceId.derive(appId) { id })
        }
        assertNull(AnalyticsDeviceId.derive(appId) { throw SecurityException("restricted") })
    }
}
