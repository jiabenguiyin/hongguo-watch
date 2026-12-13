// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.data

import okio.ByteString.Companion.encodeUtf8

/** Only for anonymous activity counts. Never use for login, permissions or diagnostics. */
internal object AnalyticsDeviceId {
    private val hexId = Regex("[0-9a-f]{8,16}")

    fun derive(applicationId: String, readAndroidId: () -> String?): String? {
        val raw = try {
            readAndroidId()?.trim()?.lowercase() ?: return null
        } catch (_: Exception) {
            // Some watches restrict access to Settings.Secure. Do not log provider exceptions.
            return null
        }
        if (!hexId.matches(raw)) return null
        val normalized = raw.padStart(16, '0')
        when (normalized) {
            "0000000000000000", "ffffffffffffffff", "9774d56d682e549c" -> return null
        }
        // Stable across releases and installs. Domain separation is public, not an authentication secret.
        val input = "hongguo-watch/analytics-device/v1\u0000$applicationId\u0000$normalized"
        return "v1:" + input.encodeUtf8().sha256().hex()
    }
}
