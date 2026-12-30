// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.upstream

import org.junit.After
import org.junit.Assert.*
import org.junit.Test

class ContentProfilesTest {
    @After fun clear() = UpstreamRoutes.reset()

    private fun fixture(name: String) = javaClass.classLoader!!.getResource(name)!!.readText()

    @Test fun signedG9AppliesAllFiveProfilesWithoutChangingRoutesOrAccountIdentity() {
        fun verified(generation: Int): UpstreamManifest {
            val signed = fixture("upstream-envelope-production-g$generation.json")
            val payload = requireNotNull(UpstreamConfigVerifier.verify(signed, UpstreamTrust.keys))
            return requireNotNull(UpstreamManifest.parse(payload))
        }
        val previous = verified(4)
        val full = verified(9)
        val expected = ContentProfile.entries.associate { it.key to UpstreamProfile("75132", "7.5.1.32") }
        assertEquals(9, full.generation)
        assertEquals("20261230.9", full.revision)
        for (version in listOf(86, 87, 88, 89, 90, 91, 999999)) {
            val old = requireNotNull(previous.select(version, previous.issuedAt + 1))
            assertEquals(old.copy(profiles = expected), full.select(version, full.issuedAt + 1))
            assertTrue(UpstreamRoutes.install(full, version, { full.issuedAt + 1 }))
            for (part in ContentProfile.entries) assertEquals(expected.getValue(part.key), part.current())
            assertEquals("74532", VendorConstants.device["version_code"])
        }
        assertNull(full.select(91, full.expiresAt))
    }

    @Test fun actualRollbackAndIsolatedFiveWayUpgradeDoNotChangePublicUsers() {
        val raw = fixture("upstream-envelope-production-g4.json")
        val payload = requireNotNull(UpstreamConfigVerifier.verify(raw, UpstreamTrust.keys))
        val stable = requireNotNull(UpstreamManifest.parse(payload))
        val qa = requireNotNull(UpstreamManifest.parse(fixture("upstream-75132-isolated-five.json")))
        assertEquals(4, stable.generation)
        assertEquals("20261225.4", stable.revision)
        assertTrue(qa.generation > stable.generation)
        val time = stable.issuedAt + 10
        val production = requireNotNull(stable.select(87, time))
        for (code in listOf(0, 85, 87)) {
            assertEquals(production, qa.select(code, time))
        }
        val allNew = ContentProfile.entries.associate { it.key to UpstreamProfile("75132", "7.5.1.32") }
        assertEquals(production.copy(profiles = allNew), qa.select(86, time))
        assertTrue(UpstreamRoutes.install(stable, 86, { time }))
        assertEquals("74932", MobilePlayback.PLAYBACK_VERSION_CODE)
        assertTrue(UpstreamRoutes.install(qa, 86, { time }))
        for (route in ContentProfile.entries) assertEquals(allNew[route.key], route.current())
        assertTrue(UpstreamRoutes.install(qa, 87, { time }))
        for (route in ContentProfile.entries) assertEquals(production.profiles[route.key], route.current())
        assertEquals("74532", VendorConstants.device["version_code"])
    }

    @Test fun signedG4AndG6CannotDowngradeNewClientsOnUpgradeOrRefresh() {
        val expected = UpstreamProfile("75132", "7.5.1.32")
        for (generation in listOf(4, 6)) {
            val signed = fixture("upstream-envelope-production-g$generation.json")
            val manifest = requireNotNull(UpstreamManifest.parse(UpstreamConfigVerifier.verify(signed, UpstreamTrust.keys)!!))
            val time = manifest.issuedAt + 1
            val old = manifest.select(87, time)!!
            assertEquals(if (generation == 4) "74932" else "75132", old.profiles.getValue("playback").versionCode)
            for (client in listOf(88, 89, 90, 999999)) {
                val selected = manifest.select(client, time)!!
                assertEquals(old.copy(profiles = ContentProfile.entries.associate { it.key to expected }), selected)
                assertTrue(UpstreamRoutes.install(manifest, client, { time }))
                for (part in ContentProfile.entries) assertEquals(expected, part.current())
                assertEquals(generation, UpstreamRoutes.generation())
                assertEquals("74532", VendorConstants.device["version_code"])
            }
            assertFalse(UpstreamRoutes.install(manifest, 89, { manifest.expiresAt }))
            for (part in ContentProfile.entries) assertEquals(expected, part.current())
        }
    }

    @Test fun renewedCatchAllPreservesHigherVersionsAndExplicitClientRepairIsPossible() {
        val v = UpstreamProfile("75132", "7.5.1.32")
        val lower = UpstreamProfile("74932", "7.4.9.32")
        val newer = UpstreamProfile("75232", "7.5.2.32")
        val base = UpstreamRouteOverlay(profiles = mapOf("common" to lower, "search" to newer),
            disabled = setOf("video.related"), limits = mapOf("configTtlSec" to 3600L))
        val all = UpstreamManifest(1, 100, "renewed", 10, 50, base, emptyList())
        assertEquals(base.copy(profiles = mapOf("common" to v, "search" to newer)), all.select(89, 20))
        val explicit = UpstreamManifest.Variant(89, 89, 1, UpstreamRouteOverlay(profiles = mapOf("playback" to lower)))
        val fix = all.copy(variants = listOf(explicit))
        assertNull(fix.select(88, 20))
        assertEquals(mapOf("common" to v, "search" to newer, "playback" to lower), fix.select(89, 20)!!.profiles)
    }

    @Test fun buildIncludesExactlyTheRequestedProfiles() {
        val isolated = com.hongguo.watch.BuildConfig.ISOLATED_75132
        if (isolated) {
            assertEquals("com.hongguo.watch.qa75132all", com.hongguo.watch.BuildConfig.APPLICATION_ID)
            assertEquals("", com.hongguo.watch.BuildConfig.UPSTREAM_CONFIG_URL)
            assertEquals("", com.hongguo.watch.BuildConfig.UPSTREAM_EVENTS_URL)
            assertEquals("", com.hongguo.watch.BuildConfig.ANALYTICS_URL)
            assertEquals("", com.hongguo.watch.BuildConfig.NOTICE_ORIGIN)
        } else {
            assertEquals("com.hongguo.watch", com.hongguo.watch.BuildConfig.APPLICATION_ID)
        }
        assertEquals(setOf("common","search","feed","playback","comments"), ContentProfile.entries.map { it.key }.toSet())
        for (group in ContentProfile.entries) {
            val values = VendorConstants.device.toMutableMap()
            group.applyTo(values)
            val expected = UpstreamProfile("75132", "7.5.1.32")
            assertEquals(expected.versionName, values["version_name"])
            for (field in listOf("version_code","manifest_version_code","update_version_code","pv_player")) {
                assertEquals(group.key, expected.versionCode, values[field])
            }
        }
        assertTrue(com.hongguo.watch.BuildConfig.VERSION_CODE >= ContentProfile.FIRST_CLIENT)
        assertEquals("75132", MobilePlayback.PLAYBACK_VERSION_CODE)
        assertEquals("7.5.1.32", MobilePlayback.PLAYBACK_VERSION_NAME)
        assertEquals("75132", RegisteredCommentIdentity("1","2").versionCode)
        val prefix = "/75132 "
        assertTrue(VendorConstants.contentVideoUa.contains(prefix))
        assertTrue(VendorConstants.contentAppUa.contains(prefix))
        assertTrue(VendorConstants.contentPlayerUa.contains(prefix))
        assertEquals("74532", VendorConstants.device["version_code"])
        assertTrue(VendorConstants.APP_UA.contains("/74532 "))
    }
}
