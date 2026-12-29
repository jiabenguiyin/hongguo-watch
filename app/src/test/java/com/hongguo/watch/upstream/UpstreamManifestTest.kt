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
    private val issuedAt = 1_700_000_000L
    private val expiresAt = 1_700_086_400L
    private val nowSec = issuedAt + 100L

    private val valid = """
        {
          "schema": 1,
          "generation": 7,
          "revision": "2026-12-22.1",
          "issuedAt": $issuedAt,
          "expiresAt": $expiresAt,
          "variants": [
            {
              "minVersionCode": 80,
              "maxVersionCode": 86,
              "adapter": 1,
              "hosts": {"feed": ["api5-normal-old.fqnovel.com"]},
              "paths": {"reading/bookapi/search/tab/v": "reading/bookapi/v2/search/tab/v"}
            },
            {
              "minVersionCode": 87,
              "maxVersionCode": 999999,
              "adapter": 1,
              "hosts": {"feed": ["api5-normal-new.fqnovel.com", "api5-normal-new2.fqnovel.com"]},
              "paths": {"reading/bookapi/search/tab/v": "reading/bookapi/search/tab/v"},
              "profiles": {
                "search": {"versionCode": "72332", "versionName": "7.2.3.32"},
                "playback": {"versionCode": "75932", "versionName": "7.5.9.32"}
              },
              "disabled": ["novel.related", "video.related", "video.comments", "video.danmaku"]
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
        assertEquals(7, manifest.generation)
        val old = manifest.select(versionCode = 85, nowSec = nowSec)!!
        assertEquals(listOf("api5-normal-old.fqnovel.com"), old.hosts["feed"])
        assertEquals("reading/bookapi/v2/search/tab/v", old.paths["reading/bookapi/search/tab/v"])
        assertTrue(old.disabled.isEmpty())
        assertTrue(old.profiles.isEmpty())

        val current = manifest.select(versionCode = 87, nowSec = nowSec)!!
        assertEquals(listOf("api5-normal-new.fqnovel.com", "api5-normal-new2.fqnovel.com"), current.hosts["feed"])
        assertTrue("novel.related" in current.disabled)
        assertEquals(UpstreamProfile("72332", "7.2.3.32"), current.profiles["search"])
        assertEquals(UpstreamProfile("75932", "7.5.9.32"), current.profiles["playback"])
        assertNull(manifest.select(versionCode = 79, nowSec = nowSec))
        assertNull(manifest.select(versionCode = 1_000_000, nowSec = nowSec))
    }

    @Test
    fun baseOverlayMergesWithSelectedVariant() {
        val manifest = UpstreamManifest.parse(
            """
            {
              "schema": 1,
              "generation": 2,
              "revision": "merge-test",
              "issuedAt": $issuedAt,
              "expiresAt": $expiresAt,
              "hosts": {"search": ["api5-normal-base.fqnovel.com"]},
              "paths": {"reading/reader/full/v": "reading/reader/v2/full/v"},
              "profiles": {"common": {"versionCode": "74632", "versionName": "7.4.6.32"}},
              "disabled": ["novel.comments"],
              "variants": [
                {
                  "minVersionCode": 87,
                  "maxVersionCode": 87,
                  "adapter": 1,
                  "hosts": {"comment": ["api5-normal-comment.fqnovel.com"]}
                }
              ]
            }
            """.trimIndent(),
        )!!
        val overlay = manifest.select(87, nowSec = nowSec)!!
        assertEquals(listOf("api5-normal-base.fqnovel.com"), overlay.hosts["search"])
        assertEquals(listOf("api5-normal-comment.fqnovel.com"), overlay.hosts["comment"])
        assertEquals("reading/reader/v2/full/v", overlay.paths["reading/reader/full/v"])
        assertEquals(UpstreamProfile("74632", "7.4.6.32"), overlay.profiles["common"])
        assertEquals(setOf("novel.comments"), overlay.disabled)
        // 有 variants 但没匹配版本时，整份清单不生效。
        assertNull(manifest.select(86, nowSec = nowSec))
    }

    @Test
    fun skipsVariantsWithUnknownAdapter() {
        val manifest = UpstreamManifest.parse(
            """
            {
              "schema": 1,
              "generation": 1,
              "revision": "adapter-test",
              "issuedAt": $issuedAt,
              "expiresAt": $expiresAt,
              "variants": [
                {"minVersionCode": 87, "maxVersionCode": 87, "adapter": 2,
                 "hosts": {"feed": ["api5-normal-future.fqnovel.com"]}},
                {"minVersionCode": 85, "maxVersionCode": 86, "adapter": 1,
                 "hosts": {"feed": ["api5-normal-current.fqnovel.com"]}}
              ]
            }
            """.trimIndent(),
        )!!
        assertNull(manifest.select(87, nowSec = nowSec))
        assertEquals(listOf("api5-normal-current.fqnovel.com"), manifest.select(85, nowSec = nowSec)!!.hosts["feed"])
    }

    @Test
    fun expiresAndRejectsMalformedPayloads() {
        val manifest = UpstreamManifest.parse(valid)!!
        assertNull(manifest.select(87, nowSec = issuedAt - 1))
        assertNotNull(manifest.select(87, nowSec = expiresAt - 1))
        assertNull(manifest.select(87, nowSec = expiresAt))
        assertNull(manifest.select(87, nowSec = expiresAt + 1))

        assertNull(UpstreamManifest.parse("{not json"))
        assertNull(UpstreamManifest.parse("""{"schema":2,"generation":1,"revision":"x"}"""))
        assertNull(UpstreamManifest.parse("""{"schema":1,"generation":0,"revision":"x"}"""))
        assertNull(UpstreamManifest.parse("""{"schema":1,"revision":"x"}"""))
        assertNull(
            UpstreamManifest.parse(
                """{"schema":1,"generation":1,"revision":"x","issuedAt":$issuedAt,"expiresAt":$expiresAt,"variants":[]}""",
            ),
        )
        assertNull(
            UpstreamManifest.parse(
                """{"schema":1,"generation":1,"revision":"x","issuedAt":$issuedAt,"expiresAt":${issuedAt + 31L * 86_400L},"variants":[{"minVersionCode":0,"maxVersionCode":9,"adapter":1,"hosts":{"feed":["api5-normal-a.fqnovel.com"]}}]}""",
            ),
        )
        assertNull(
            UpstreamManifest.parse(
                """{"schema":1,"generation":1,"revision":"x","issuedAt":$issuedAt,"expiresAt":$expiresAt,"variants":[{"minVersionCode":0,"maxVersionCode":9,"adapter":1,"hosts":{"feed":["evil.example.com"]}}]}""",
            ),
        )
        assertNull(
            UpstreamManifest.parse(
                """{"schema":1,"generation":1,"revision":"x","issuedAt":$issuedAt,"expiresAt":$expiresAt,"variants":[{"minVersionCode":0,"maxVersionCode":9,"adapter":1,"hosts":{"feed":["api5-normal-a.fqnovel.com"]},"paths":{"reading/bookapi/search/tab/v":"../admin"}}]}""",
            ),
        )
        assertNull(
            UpstreamManifest.parse(
                """{"schema":1,"generation":1,"revision":"x","issuedAt":$issuedAt,"expiresAt":$expiresAt,"variants":[{"minVersionCode":0,"maxVersionCode":9,"adapter":1,"paths":{"reading/../x":"reading/x"}}]}""",
            ),
        )
        assertNull(
            UpstreamManifest.parse(
                """{"schema":1,"generation":1,"revision":"x","issuedAt":$issuedAt,"expiresAt":$expiresAt,"variants":[{"minVersionCode":0,"maxVersionCode":9,"adapter":1,"hosts":{"feed":[]}}]}""",
            ),
        )
        assertNull(
            UpstreamManifest.parse(
                """{"schema":1,"generation":1,"revision":"x","issuedAt":$issuedAt,"expiresAt":$expiresAt,"variants":[{"minVersionCode":0,"maxVersionCode":82,"adapter":1},{"minVersionCode":82,"maxVersionCode":99,"adapter":1}]}""",
            ),
        )
        assertNull(
            UpstreamManifest.parse(
                """{"schema":1,"generation":1,"revision":"x","issuedAt":$issuedAt,"expiresAt":$expiresAt,"variants":[{"minVersionCode":0,"maxVersionCode":9,"adapter":1,"hosts":{"feed":["api5-normal-a.fqnovel.com"]},"profiles":{"search":{"versionCode":"abc","versionName":"7.2.2.32"}}}]}""",
            ),
        )
        assertNull("x".repeat(UpstreamManifest.MAX_PAYLOAD_BYTES + 1).let { UpstreamManifest.parse(it) })
    }

    @Test
    fun unmatchedRefreshRetainsActiveRoutesOnlyUntilExpiry() {
        val manifest = UpstreamManifest.parse(valid)!!
        var time = nowSec
        assertTrue(UpstreamRoutes.install(manifest, 87, clock = { time }))
        assertFalse(UpstreamRoutes.install(manifest, 1, clock = { time }, retainOnMiss = true))
        assertEquals(manifest.generation, UpstreamRoutes.generation())
        time = expiresAt
        assertEquals(0, UpstreamRoutes.generation())
        assertEquals("", UpstreamRoutes.revision())
        assertEquals(listOf("local"), UpstreamRoutes.hosts("feed", listOf("local")))
    }

    @Test
    fun installAppliesOverridesAndFallsBackToBuiltin() {
        val defaults = listOf("api5-normal-a.fqnovel.com")
        val manifest = UpstreamManifest.parse(valid)!!
        assertTrue(UpstreamRoutes.install(manifest, versionCode = 87, clock = { nowSec }))
        assertEquals("2026-12-22.1", UpstreamRoutes.revision())
        assertEquals(7, UpstreamRoutes.generation())
        assertEquals(listOf("api5-normal-new.fqnovel.com", "api5-normal-new2.fqnovel.com"), UpstreamRoutes.hosts("feed", defaults))
        assertEquals("reading/bookapi/search/tab/v", UpstreamRoutes.path("/reading/bookapi/search/tab/v"))
        assertEquals(UpstreamProfile("72332", "7.2.3.32"), UpstreamRoutes.profile("search"))
        assertEquals(UpstreamProfile("72332", "7.2.3.32"), UpstreamRoutes.profileOrDefault("search", "72232", "7.2.2.32"))
        assertEquals(UpstreamProfile("75932", "7.5.9.32"), UpstreamRoutes.profileOrDefault("playback", "74932", "7.4.9.32"))
        assertEquals("75932", MobilePlayback.PLAYBACK_VERSION_CODE)
        assertEquals("7.5.9.32", MobilePlayback.PLAYBACK_VERSION_NAME)
        assertFalse(UpstreamRoutes.isEnabled("novel.related"))
        assertTrue(UpstreamRoutes.isEnabled("novel.comments"))
        assertFalse(UpstreamRoutes.isEnabled("video.related"))
        assertFalse(UpstreamRoutes.isEnabled("video.comments"))
        assertFalse(UpstreamRoutes.isEnabled("video.danmaku"))
        // 未配置的 host 组仍回退到调用方内置值。
        assertEquals(defaults, UpstreamRoutes.hosts("search", defaults))

        assertFalse(UpstreamRoutes.install(manifest, versionCode = 1, clock = { nowSec }))
        assertEquals("", UpstreamRoutes.revision())
        assertEquals(0, UpstreamRoutes.generation())
        assertEquals(defaults, UpstreamRoutes.hosts("feed", defaults))
        assertTrue(UpstreamRoutes.isEnabled("novel.related"))
        assertNull(UpstreamRoutes.profile("search"))
        assertEquals(UpstreamProfile("72232", "7.2.2.32"), UpstreamRoutes.profileOrDefault("search", "72232", "7.2.2.32"))
        assertEquals("75132", MobilePlayback.PLAYBACK_VERSION_CODE)
    }

    @Test
    fun shippedSeedIsValidAndCoversCurrentVersion() {
        val candidates = listOf(
            File("../docs/upstream-server-seed.json"),
            File("docs/upstream-server-seed.json"),
        )
        val file = candidates.firstOrNull { it.isFile }
        assertNotNull("server seed should exist", file)
        val manifest = UpstreamManifest.parse(file!!.readText())
        assertNotNull("server seed should parse", manifest)
        val selected = manifest!!.select(87, nowSec = manifest.issuedAt + 1)
        assertNotNull("server seed should cover current app version", selected)
        assertEquals(UpstreamProfile("74532", "7.4.5.32"), selected!!.profiles["common"])
        assertEquals(UpstreamProfile("74932", "7.4.9.32"), selected.profiles["playback"])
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
              "generation": 1,
              "revision": "endpoint-test",
              "issuedAt": $issuedAt,
              "expiresAt": $expiresAt,
              "variants": [
                {
                  "minVersionCode": 87,
                  "maxVersionCode": 87,
                  "adapter": 1,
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
        assertTrue(UpstreamRoutes.install(manifest, versionCode = 87, clock = { nowSec }))
        assertEquals(listOf("api5-normal-alt.fqnovel.com"), UpstreamEndpoints.modelHosts())
        assertEquals(listOf("api5-normal-alt2.fqnovel.com"), UpstreamEndpoints.videoModelHosts())
        assertEquals("api5-normal-vt.fqnovel.com", UpstreamEndpoints.videoTabHost())
        assertEquals("reading.snssdk.com", UpstreamEndpoints.preloadHost())
        assertEquals("https://log5-applog-alt.fqnovel.com", UpstreamEndpoints.registerBaseUrl())
        assertTrue(DeviceRegister.accountUrl().startsWith(UpstreamEndpoints.DEFAULT_REGISTER_HOST + "/"))
        assertEquals(
            "https://api5-normal-vt.fqnovel.com/reading/bookapi/v2/video_tab/multi_video_model/v1/",
            UpstreamEndpoints.videoTabBases().first(),
        )
        assertEquals(
            "novel/player/v2/multi_video_model/preload/v1",
            UpstreamRoutes.path("novel/player/multi_video_model/preload/v1"),
        )
    }

    @Test
    fun contentUserAgentFollowsRemoteCommonProfileWhileAccountDefaultsStayFrozen() {
        val manifest = UpstreamManifest.parse(
            """
            {
              "schema": 1,
              "generation": 1,
              "revision": "ua-test",
              "issuedAt": $issuedAt,
              "expiresAt": $expiresAt,
              "variants": [
                {
                  "minVersionCode": 87,
                  "maxVersionCode": 87,
                  "adapter": 1,
                  "profiles": {"common": {"versionCode": "74632", "versionName": "7.4.6.32"}}
                }
              ]
            }
            """.trimIndent(),
        )!!
        assertTrue(UpstreamRoutes.install(manifest, versionCode = 87, clock = { nowSec }))
        assertTrue(VendorConstants.contentVideoUa.contains("com.phoenix.read/74632 "))
        assertTrue(VendorConstants.contentAppUa.contains("com.phoenix.read/74632 "))
        assertTrue(VendorConstants.contentPlayerUa.contains("com.phoenix.read/74632 "))
        // 账号/凭据静态常量与默认 SDK 身份不随远程 common profile 改变。
        assertTrue(VendorConstants.VIDEO_UA.contains("com.phoenix.read/74532 "))
        assertTrue(VendorConstants.APP_UA.contains("com.phoenix.read/74532 "))
        assertTrue(VendorConstants.PLAYER_UA.contains("com.phoenix.read/74532 "))
        assertEquals("74532", VendorConstants.device["version_code"])
    }
}
