// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.upstream

import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

class UpstreamManifestTest {
    private val valid = """
        {
          "schema": 1,
          "revision": "2026-12-22.1",
          "variants": [
            {
              "minVersionCode": 80,
              "maxVersionCode": 86,
              "hosts": {"feed": ["api5-normal-old.fqnovel.com"]},
              "paths": {"reading/bookapi/search/tab/v": "reading/bookapi/v2/search/tab/v"}
            },
            {
              "minVersionCode": 87,
              "maxVersionCode": 999999,
              "hosts": {"feed": ["api5-normal-new.fqnovel.com", "api5-normal-new2.fqnovel.com"]},
              "paths": {"reading/bookapi/search/tab/v": "reading/bookapi/search/tab/v"},
              "disabled": ["novel.related"]
            }
          ]
        }
    """.trimIndent()

    @After
    fun resetRoutes() {
        UpstreamRoutes.reset()
    }

    @Test
    fun selectsVariantByVersionCode() {
        val manifest = UpstreamManifest.parse(valid)!!
        val old = manifest.select(versionCode = 85, nowSec = 1_800_000_000L)!!
        assertEquals(listOf("api5-normal-old.fqnovel.com"), old.hosts["feed"])
        assertEquals("reading/bookapi/v2/search/tab/v", old.paths["reading/bookapi/search/tab/v"])
        assertTrue(old.disabled.isEmpty())

        val current = manifest.select(versionCode = 87, nowSec = 1_800_000_000L)!!
        assertEquals(listOf("api5-normal-new.fqnovel.com", "api5-normal-new2.fqnovel.com"), current.hosts["feed"])
        assertTrue("novel.related" in current.disabled)
        assertNull(manifest.select(versionCode = 79, nowSec = 1_800_000_000L))
        assertNull(manifest.select(versionCode = 1_000_000, nowSec = 1_800_000_000L))
    }

    @Test
    fun baseOverlayMergesWithSelectedVariant() {
        val manifest = UpstreamManifest.parse(
            """
            {
              "schema": 1,
              "revision": "merge-test",
              "hosts": {"search": ["api5-normal-base.fqnovel.com"]},
              "paths": {"reading/reader/full/v": "reading/reader/v2/full/v"},
              "disabled": ["novel.comments"],
              "variants": [
                {
                  "minVersionCode": 87,
                  "maxVersionCode": 87,
                  "hosts": {"comment": ["api5-normal-comment.fqnovel.com"]}
                }
              ]
            }
            """.trimIndent(),
        )!!
        val overlay = manifest.select(87, nowSec = 1_800_000_000L)!!
        assertEquals(listOf("api5-normal-base.fqnovel.com"), overlay.hosts["search"])
        assertEquals(listOf("api5-normal-comment.fqnovel.com"), overlay.hosts["comment"])
        assertEquals("reading/reader/v2/full/v", overlay.paths["reading/reader/full/v"])
        assertEquals(setOf("novel.comments"), overlay.disabled)
        // 有 variants 但没匹配版本时，整份清单不生效。
        assertNull(manifest.select(86, nowSec = 1_800_000_000L))
    }

    @Test
    fun expiresAndRejectsMalformedPayloads() {
        val expiring = UpstreamManifest.parse(
            """{"schema":1,"revision":"exp","expiresAt":100,"variants":[{"minVersionCode":0,"maxVersionCode":9,"hosts":{"feed":["api5-normal-a.fqnovel.com"]}}]}""",
        )!!
        assertNotNull(expiring.select(0, nowSec = 100))
        assertNull(expiring.select(0, nowSec = 101))

        assertNull(UpstreamManifest.parse("{not json"))
        assertNull(UpstreamManifest.parse("""{"schema":2,"revision":"x"}"""))
        assertNull(UpstreamManifest.parse("""{"schema":1,"revision":"x","variants":[]}"""))
        assertNull(UpstreamManifest.parse("""{"schema":1,"revision":"","variants":[]}"""))
        assertNull(
            UpstreamManifest.parse(
                """{"schema":1,"revision":"x","variants":[{"minVersionCode":0,"maxVersionCode":9,"hosts":{"feed":["evil.example.com"]}}]}""",
            ),
        )
        assertNull(
            UpstreamManifest.parse(
                """{"schema":1,"revision":"x","variants":[{"minVersionCode":0,"maxVersionCode":9,"hosts":{"feed":["api5-normal-a.fqnovel.com"]},"paths":{"reading/bookapi/search/tab/v":"../admin"}}]}""",
            ),
        )
        assertNull(
            UpstreamManifest.parse(
                """{"schema":1,"revision":"x","variants":[{"minVersionCode":0,"maxVersionCode":9,"paths":{"reading/../x":"reading/x"}}]}""",
            ),
        )
        assertNull(
            UpstreamManifest.parse(
                """{"schema":1,"revision":"x","variants":[{"minVersionCode":0,"maxVersionCode":9,"hosts":{"feed":[]}}]}""",
            ),
        )
        assertNull(
            UpstreamManifest.parse(
                """{"schema":1,"revision":"x","variants":[{"minVersionCode":0,"maxVersionCode":82},{"minVersionCode":82,"maxVersionCode":99}]}""",
            ),
        )
        assertNull("x".repeat(UpstreamManifest.MAX_BYTES + 1).let { UpstreamManifest.parse(it) })
    }

    @Test
    fun installAppliesOverridesAndFallsBackToBuiltin() {
        val defaults = listOf("api5-normal-a.fqnovel.com")
        val manifest = UpstreamManifest.parse(valid)!!
        assertTrue(UpstreamRoutes.install(manifest, versionCode = 87, nowSec = 1_800_000_000L))
        assertEquals("2026-12-22.1", UpstreamRoutes.revision())
        assertEquals(listOf("api5-normal-new.fqnovel.com", "api5-normal-new2.fqnovel.com"), UpstreamRoutes.hosts("feed", defaults))
        assertEquals("reading/bookapi/search/tab/v", UpstreamRoutes.path("/reading/bookapi/search/tab/v"))
        assertFalse(UpstreamRoutes.isEnabled("novel.related"))
        assertTrue(UpstreamRoutes.isEnabled("novel.comments"))
        // 未配置的 host 组仍回退到调用方内置值。
        assertEquals(defaults, UpstreamRoutes.hosts("search", defaults))

        assertFalse(UpstreamRoutes.install(manifest, versionCode = 1, nowSec = 1_800_000_000L))
        assertEquals("", UpstreamRoutes.revision())
        assertEquals(defaults, UpstreamRoutes.hosts("feed", defaults))
        assertTrue(UpstreamRoutes.isEnabled("novel.related"))
    }

    @Test
    fun shippedWebsiteManifestIsValidAndCoversCurrentVersion() {
        val candidates = listOf(
            File("../website/upstream-routes.json"),
            File("website/upstream-routes.json"),
        )
        val file = candidates.firstOrNull { it.isFile }
        assertNotNull("shipped manifest should exist", file)
        val manifest = UpstreamManifest.parse(file!!.readText())
        assertNotNull("shipped manifest should parse", manifest)
        assertNotNull("shipped manifest should cover current app version", manifest!!.select(87))
    }

    @Test
    fun playbackEndpointsReadInstalledHostAndPathOverrides() {
        assumeTrue(System.getenv("PROXY_MODEL_HOSTS") == null)
        assumeTrue(System.getenv("PROXY_VIDEO_MODEL_HOSTS") == null)
        assumeTrue(System.getenv("PROXY_VIDEO_TAB_HOST") == null)
        assumeTrue(System.getenv("PROXY_PRELOAD_HOST") == null)
        assumeTrue(System.getenv("PROXY_REGISTER_HOST") == null)
        val manifest = UpstreamManifest.parse(
            """
            {
              "schema": 1,
              "revision": "endpoint-test",
              "variants": [
                {
                  "minVersionCode": 87,
                  "maxVersionCode": 87,
                  "hosts": {
                    "playback_model": ["api5-normal-alt.fqnovel.com"],
                    "playback_video_model": ["api5-normal-alt2.fqnovel.com"],
                    "video_tab": ["api5-normal-vt.fqnovel.com"],
                    "preload": ["reading.snssdk.com"],
                    "register": ["log5-applog-alt.fqnovel.com"]
                  },
                  "paths": {
                    "reading/bookapi/video_tab/multi_video_model/v1/": "reading/bookapi/v2/video_tab/multi_video_model/v1/",
                    "novel/player/multi_video_model/preload/v1": "novel/player/v2/multi_video_model/preload/v1"
                  }
                }
              ]
            }
            """.trimIndent(),
        )!!
        assertTrue(UpstreamRoutes.install(manifest, versionCode = 87, nowSec = 1_800_000_000L))
        assertEquals(listOf("api5-normal-alt.fqnovel.com"), UpstreamEndpoints.modelHosts())
        assertEquals(listOf("api5-normal-alt2.fqnovel.com"), UpstreamEndpoints.videoModelHosts())
        assertEquals("api5-normal-vt.fqnovel.com", UpstreamEndpoints.videoTabHost())
        assertEquals("reading.snssdk.com", UpstreamEndpoints.preloadHost())
        assertEquals("https://log5-applog-alt.fqnovel.com", UpstreamEndpoints.registerBaseUrl())
        assertEquals(
            "https://api5-normal-vt.fqnovel.com/reading/bookapi/v2/video_tab/multi_video_model/v1/",
            UpstreamEndpoints.videoTabBases().first(),
        )
        assertEquals(
            "novel/player/v2/multi_video_model/preload/v1",
            UpstreamRoutes.path("novel/player/multi_video_model/preload/v1"),
        )
    }
}
