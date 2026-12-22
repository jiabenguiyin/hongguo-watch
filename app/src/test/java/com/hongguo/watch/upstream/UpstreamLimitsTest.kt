// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.upstream

import com.hongguo.watch.data.UpstreamConfigPolicy
import com.hongguo.watch.data.UpstreamTelemetryError
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

class UpstreamLimitsTest {
    private val doc = """{"schema":1,"generation":9,"revision":"qa","issuedAt":10,"expiresAt":10000,
        "limits":{"configTtlSec":900,"playbackTimeoutMs":1200,"hostCooldownSec":10},
        "variants":[{"minVersionCode":87,"maxVersionCode":87,"adapter":1,
        "limits":{"contentTimeoutMs":5000,"playbackTimeoutMs":4000,"commentsTtlSec":30,"danmakuTtlSec":20}}]}"""
    private val hosts = listOf("a", "b")

    @After fun reset() = UpstreamRoutes.reset()

    @Test fun isolatedServerSignatureAndClientContract() {
        // Isolated server self-test key, never trusted by the APK.
        val key = java.security.KeyFactory.getInstance("EC").generatePublic(
            java.security.spec.X509EncodedKeySpec(decode64("MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAEhzIs0WHbSvurAonrBKRudwmuIodG0db9kmOSIOjrfNWl+pHj7bHvMrDDegCu19t0aZ02IvXwbynPBfComSLCFg==")),
        )
        val envelope = """{"schema":1,"keyId":"test-limits","payload":"eyJzY2hlbWEiOjEsImdlbmVyYXRpb24iOjksInJldmlzaW9uIjoicWEtbGltaXRzIiwiaXNzdWVkQXQiOjE3MDAwMDAwMDAsImV4cGlyZXNBdCI6MTcwMDA4NjQwMCwibGltaXRzIjp7ImNvbmZpZ1R0bFNlYyI6OTAwfSwidmFyaWFudHMiOlt7ImFkYXB0ZXIiOjEsIm1pblZlcnNpb25Db2RlIjo4NiwibWF4VmVyc2lvbkNvZGUiOjg3LCJsaW1pdHMiOnsicGxheWJhY2tUaW1lb3V0TXMiOjQwMDAsImhvc3RDb29sZG93blNlYyI6MTAsImRhbm1ha3VUdGxTZWMiOjIwLCJjb21tZW50c1R0bFNlYyI6MzAsImNvbnRlbnRUaW1lb3V0TXMiOjUwMDB9fV19","signature":"MEQCIDEgxICL6W95EWnhrTanfVfIJrpjb4OSseQYq9aYe/Q4AiAcZ4PN5tunvwVEKWzxgqPl7XVzLnAVeDZNv7zIKZBkrQ=="}"""
        val payload = UpstreamConfigVerifier.verify(envelope, mapOf("test-limits" to key))
        val manifest = UpstreamManifest.parse(requireNotNull(payload))!!
        assertTrue(UpstreamRoutes.install(manifest, 87, { manifest.issuedAt + 1 }))
        assertEquals(4000L, UpstreamLimits.playbackMs(2500))
        assertEquals(900L, UpstreamRoutes.limit("configTtlSec", 0L))
        assertNull(manifest.select(85, manifest.issuedAt + 1))
        assertNull(UpstreamConfigVerifier.verify(envelope, UpstreamTrust.keys))
    }

    @Test fun intervalAndVariantRespectExpiry() {
        var time = 99L
        assertTrue(UpstreamRoutes.install(UpstreamManifest.parse(doc), 87, { time }))
        assertEquals(4000L, UpstreamLimits.playbackMs(2500))
        assertEquals(2000L, UpstreamLimits.playbackMs(1250))
        assertEquals(5000L, UpstreamRoutes.limit("contentTimeoutMs", 0))
        assertEquals(30L, UpstreamRoutes.limit("commentsTtlSec", 0))
        assertEquals(20L, UpstreamRoutes.limit("danmakuTtlSec", 0))
        assertFalse(UpstreamConfigPolicy.shouldFetch(900000, 1, true))
        assertTrue(UpstreamConfigPolicy.shouldFetch(900001, 1, true))
        time = 10000
        assertEquals(2500L, UpstreamLimits.playbackMs(2500))
        assertFalse(UpstreamConfigPolicy.shouldFetch(900001, 1, true))
    }

    @Test fun rejectUnknownAndInvalidValues() {
        for (bad in listOf("null", "true", "899", "43201", "1000.5", JSONObject.quote("1200"))) {
            assertNull(UpstreamManifest.parse(doc.replace("900,", bad + ",")))
        }
        assertNull(UpstreamManifest.parse(doc.replace("contentTimeoutMs", "accountTimeoutMs")))
        assertNull(UpstreamManifest.parse(doc.replace("4000", "6001")))
    }

    @Test fun cooldownIsStableBoundedAndResetsOnSuccess() {
        var now = 0L
        val health = ApiHostHealth { now }
        assertTrue(UpstreamRoutes.install(UpstreamManifest.parse(doc), 87, { 20L }))
        health.record("a", "empty")
        health.record("a", "cancelled")
        assertEquals(hosts, health.ordered(hosts))
        health.record("a", "timeout")
        assertEquals(hosts.reversed(), health.ordered(hosts))
        health.record("b", "rate_limit")
        assertEquals(hosts, health.ordered(hosts))
        health.record("b", "none")
        assertEquals(hosts.reversed(), health.ordered(hosts))
        now = 10_000_000_000L
        assertEquals(hosts, health.ordered(hosts))
        health.record("a", "rate_limit")
        assertEquals(hosts.reversed(), health.ordered(hosts))
        UpstreamRoutes.reset()
        assertEquals(hosts, health.ordered(hosts))
    }

    @Test fun isolatedErrorsAndAuthenticationDoNotDegradeHosts() {
        var now = 0L
        val health = ApiHostHealth { now }
        health.record("a", "empty")
        now += 61_000_000_000L
        health.record("a", "empty")
        assertEquals(hosts, health.ordered(hosts))
        repeat(3) { health.record("a", "auth") }
        health.record("a", "rate_limit", requestGeneration = 42)
        assertEquals(hosts, health.ordered(hosts))
    }

    @Test fun distinguishMissingInvalidAndThrottledResponses() {
        fun classify(json: String) = UpstreamTelemetryError.content("search", JSONObject(json))
        assertEquals("none", classify("""{"search_tabs":[]}"""))
        assertEquals("schema_missing", classify("{}"))
        assertEquals("schema_invalid", classify("""{"search_tabs":false}"""))
        assertEquals("rate_limit", classify("""{"code":429}"""))
        assertEquals("rejected", classify("""{"code":121}"""))
        assertEquals("schema_missing", UpstreamTelemetryError.classify(PlaybackSourceException(
            PlaybackSourceException.Reason.NO_PLAYABLE_SOURCE, modelIssue = PlaybackSourceException.ModelIssue.MODEL_MISSING)))
        assertEquals("no_source", UpstreamTelemetryError.classify(PlaybackSourceException(
            PlaybackSourceException.Reason.NO_PLAYABLE_SOURCE)))
    }
}
