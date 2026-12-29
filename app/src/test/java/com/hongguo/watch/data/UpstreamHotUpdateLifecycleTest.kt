// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.data

import com.hongguo.watch.upstream.MobilePlayback
import com.hongguo.watch.upstream.ContentProfile
import com.hongguo.watch.upstream.UpstreamConfigVerifier
import com.hongguo.watch.upstream.UpstreamManifest
import com.hongguo.watch.upstream.UpstreamRoutes
import com.hongguo.watch.upstream.UpstreamTrust
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.util.Base64
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

/** Use the real public-fetch client and the current shipped route policy. No upstream traffic. */
class UpstreamHotUpdateLifecycleTest {
    @After fun reset() = UpstreamRoutes.reset()

    @Test fun versionedManifestAppliesToExistingClientAndRollsBackWithoutAnApkUpdate() {
        val json = javaClass.classLoader!!.getResource("upstream-g3-playback-only-history.json")!!.readText()
        exercise(2, json, false)
    }

    @Test fun fiveProfilesMoveTogetherThroughSignedRefreshAndRollback() {
        val json = javaClass.classLoader!!.getResource("upstream-75132-isolated-five.json")!!.readText()
        exercise(4, json, true)
    }

    private fun exercise(stableGeneration: Int, candidatePayload: String, allFive: Boolean) {
        val real = javaClass.classLoader!!.getResource("upstream-envelope-production-g$stableGeneration.json")!!.readText()
        val stablePayload = UpstreamConfigVerifier.verify(real, UpstreamTrust.keys)!!
        val stable = UpstreamManifest.parse(stablePayload)!!
        val candidate = UpstreamManifest.parse(candidatePayload)!!
        assertEquals(stableGeneration, stable.generation)
        assertEquals(stableGeneration + 1, candidate.generation)
        val stableTag = "g$stableGeneration"
        val candidateTag = "g${candidate.generation}"
        var now = stable.issuedAt + 300
        assertEquals(stable.select(87, now), candidate.select(87, now))
        assertEquals("75132", candidate.select(86, now)!!.profiles.getValue("playback").versionCode)
        assertEquals("74932", candidate.select(87, now)!!.profiles.getValue("playback").versionCode)

        val testKey = KeyPairGenerator.getInstance("EC").apply {
            initialize(ECGenParameterSpec("secp256r1"))
        }.generateKeyPair()
        val keys = mapOf("qa" to testKey.public)
        fun envelope(payload: String): String {
            val bytes = payload.toByteArray(Charsets.UTF_8)
            val sign = Signature.getInstance("SHA256withECDSA").apply {
                initSign(testKey.private); update(bytes)
            }.sign()
            return JSONObject().put("schema", 1).put("keyId", "qa")
                .put("payload", Base64.getEncoder().encodeToString(bytes))
                .put("signature", Base64.getEncoder().encodeToString(sign)).toString()
        }

        MockWebServer().use { server ->
            val url = server.url("/terminal/upstream-config").toString()
            var maxGeneration = 0
            var digest: String? = null
            var etag: String? = null
            fun enqueue(payload: String, tag: String) {
                server.enqueue(MockResponse().setResponseCode(200)
                    .setHeader("Content-Type","application/json").setHeader("ETag",tag)
                    .setBody(envelope(payload)))
            }
            // Same signature, manifest, generation and digest gates as UpstreamConfigStore.
            fun fetchAndApply(): Boolean {
                val result = UpstreamConfigClient.fetch(url, 86, 0, etag)
                if (result == UpstreamFetchResult.NotModified) return false
                result as UpstreamFetchResult.Body
                val payload = UpstreamConfigVerifier.verify(result.raw, keys) ?: return false
                val manifest = UpstreamManifest.parse(payload) ?: return false
                if (!UpstreamConfigPolicy.generationAccepted(manifest.generation, maxGeneration)) return false
                val nextDigest = UpstreamConfigPolicy.payloadDigest(payload)
                if (manifest.generation == maxGeneration && digest != null && digest != nextDigest) return false
                if (!UpstreamRoutes.install(manifest, 86, clock = { now }, retainOnMiss = true)) return false
                maxGeneration = manifest.generation
                digest = nextDigest
                etag = result.etag
                return true
            }
            fun expectProfiles(doc: UpstreamManifest) {
                val expected = requireNotNull(doc.select(86, now)).profiles
                assertEquals(ContentProfile.entries.map { it.key }.toSet(), expected.keys)
                for (part in ContentProfile.entries) assertEquals(expected.getValue(part.key), part.current())
            }
            enqueue(stablePayload, stableTag)
            assertTrue(fetchAndApply())
            assertEquals("74932", MobilePlayback.PLAYBACK_VERSION_CODE)
            assertEquals("/terminal/upstream-config?app=86&b=0", server.takeRequest().path)

            expectProfiles(stable)
            enqueue(candidatePayload, candidateTag)
            assertTrue(fetchAndApply())
            assertEquals("75132", MobilePlayback.PLAYBACK_VERSION_CODE)
            assertEquals(stableTag, server.takeRequest().getHeader("If-None-Match"))
            expectProfiles(candidate)
            if (allFive) assertTrue(ContentProfile.entries.all { it.current().versionCode == "75132" })
            server.enqueue(MockResponse().setResponseCode(304))
            assertFalse(fetchAndApply())
            assertEquals(candidateTag, server.takeRequest().getHeader("If-None-Match"))
            expectProfiles(candidate)

            // Validly signed older generation must not force old content.
            enqueue(stablePayload, "replay-$stableTag")
            assertFalse(fetchAndApply())
            server.takeRequest()
            assertEquals("75132", MobilePlayback.PLAYBACK_VERSION_CODE)

            val sameGenerationDifferentContent = JSONObject(stablePayload).put("generation",candidate.generation).toString()
            enqueue(sameGenerationDifferentContent, "mutated-$candidateTag")
            assertFalse(fetchAndApply())
            server.takeRequest()
            assertEquals("75132", MobilePlayback.PLAYBACK_VERSION_CODE)

            val rollback = JSONObject(stablePayload).put("generation",candidate.generation+1)
                .put("revision","qa-rollback").toString()
            expectProfiles(candidate)
            enqueue(rollback,"g${candidate.generation + 1}")
            assertTrue(fetchAndApply())
            server.takeRequest()
            assertEquals("74932", MobilePlayback.PLAYBACK_VERSION_CODE)
            assertEquals(candidate.generation+1, UpstreamRoutes.generation())
            expectProfiles(stable)
            now = stable.expiresAt
            assertEquals(0, UpstreamRoutes.generation())
            for (part in ContentProfile.entries) assertEquals(ContentProfile.baseline, part.current())
            assertEquals("75132", MobilePlayback.PLAYBACK_VERSION_CODE)
        }
    }
}
