package com.hongguo.watch.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

class UpdateMirrorPolicyTest {
    @Test
    fun defaultModeIsAutoWhenUnset() {
        assertEquals(UpdateMirrorPolicy.Mode.AUTO, UpdateMirrorPolicy.parseMode(null))
        assertEquals(UpdateMirrorPolicy.Mode.AUTO, UpdateMirrorPolicy.parseMode(""))
        assertEquals(UpdateMirrorPolicy.Mode.OFFICIAL, UpdateMirrorPolicy.parseMode("OFFICIAL"))
        assertEquals(UpdateMirrorPolicy.Mode.PREFERRED, UpdateMirrorPolicy.parseMode("preferred"))
    }

    @Test
    fun normalizeDefaultsToAkaereAndRejectsNonCatalog() {
        assertEquals(
            UpdateMirrorPolicy.DEFAULT_MIRROR_BASE,
            UpdateMirrorPolicy.normalizeMirrorBase(null),
        )
        assertEquals(
            "https://gh.monlor.com/",
            UpdateMirrorPolicy.normalizeMirrorBase("gh.monlor.com"),
        )
        assertEquals(
            UpdateMirrorPolicy.GITHUB_HOME,
            UpdateMirrorPolicy.normalizeMirrorBase("github.com"),
        )
        assertEquals(
            UpdateMirrorPolicy.DEFAULT_MIRROR_BASE,
            UpdateMirrorPolicy.normalizeMirrorBase("https://github.com.example/"),
        )
        assertEquals(
            UpdateMirrorPolicy.DEFAULT_MIRROR_BASE,
            UpdateMirrorPolicy.normalizeMirrorBase("https://evil.example/"),
        )
        // 历史 meali / 已废 ghfast 不再在目录内，回落默认
        assertEquals(
            UpdateMirrorPolicy.DEFAULT_MIRROR_BASE,
            UpdateMirrorPolicy.normalizeMirrorBase("https://gh.meali.top/"),
        )
        assertEquals(
            UpdateMirrorPolicy.DEFAULT_MIRROR_BASE,
            UpdateMirrorPolicy.normalizeMirrorBase("jiashu.1win.eu.org"),
        )
        assertEquals(
            UpdateMirrorPolicy.DEFAULT_MIRROR_BASE,
            UpdateMirrorPolicy.normalizeMirrorBase("https://ghfast.top/"),
        )
    }

    @Test
    fun rewritePrefixesFullGithubUrl() {
        val apk =
            "https://github.com/jiabenguiyin/hongguo-watch/releases/download/v0.5.8/hongguo-watch-0.5.8-universal.apk"
        assertEquals(
            "https://cdn.akaere.online/$apk",
            UpdateMirrorPolicy.rewrite(apk, UpdateMirrorPolicy.DEFAULT_MIRROR_BASE),
        )
        assertEquals(
            "https://gh.monlor.com/$apk",
            UpdateMirrorPolicy.rewrite(apk, "https://gh.monlor.com/"),
        )
        assertEquals(apk, UpdateMirrorPolicy.rewrite(apk, UpdateMirrorPolicy.GITHUB_HOME))
    }

    @Test
    fun rewriteDoesNotDoubleWrap() {
        val apk =
            "https://github.com/jiabenguiyin/hongguo-watch/releases/download/v0.5.8/a.apk"
        val once = UpdateMirrorPolicy.rewrite(apk, "https://cdn.akaere.online/")
        assertEquals(once, UpdateMirrorPolicy.rewrite(once, "https://cdn.akaere.online/"))
    }

    @Test
    fun autoDownloadCandidatesFollowShanghaiFullPassThenOfficial() {
        val apk =
            "https://github.com/jiabenguiyin/hongguo-watch/releases/download/v0.5.8/a.apk"
        val urls = UpdateMirrorPolicy.downloadCandidateUrls(
            preference = UpdateMirrorPolicy.Preference(
                mode = UpdateMirrorPolicy.Mode.AUTO,
                mirrorBase = UpdateMirrorPolicy.DEFAULT_MIRROR_BASE,
            ),
            officialApkUrl = apk,
            mainlandChina = true,
        )
        assertEquals(
            listOf(
                "https://cdn.akaere.online/$apk",
                "https://gh.monlor.com/$apk",
                "https://fastgit.cc/$apk",
                "https://github.ikgy.top/$apk",
                "https://git.669966.xyz/$apk",
                "https://down.mxw.xx.kg/$apk",
                "https://tvv.tw/$apk",
                "https://gh.my-website.ccwu.cc/$apk",
                apk,
            ),
            urls,
        )
        assertFalse(urls.any { it.contains("ghfast.top") })
        assertFalse(urls.any { it.contains("gh.meali.top") })
        assertFalse(urls.any { it.contains("jiashu.1win.eu.org") })
        assertFalse(urls.any { it.contains("ghproxy.imciel.com") })
        assertFalse(urls.any { it.contains("xsadwsd.kdns.fr") })
        assertEquals(apk, urls.last())
        assertEquals(urls.size, urls.toSet().size)
        assertEquals(UpdateMirrorPolicy.PROXY_NODE_KEYS.size + 1, urls.size)
    }

    @Test
    fun nonMainlandAutoDownloadUsesOfficialOnly() {
        val apk =
            "https://github.com/jiabenguiyin/hongguo-watch/releases/download/v0.5.8/a.apk"
        val urls = UpdateMirrorPolicy.downloadCandidateUrls(
            preference = UpdateMirrorPolicy.Preference(
                mode = UpdateMirrorPolicy.Mode.AUTO,
                mirrorBase = UpdateMirrorPolicy.DEFAULT_MIRROR_BASE,
            ),
            officialApkUrl = apk,
            mainlandChina = false,
        )
        assertEquals(listOf(apk), urls)
    }

    @Test
    fun preferredMirrorWorksOutsideMainlandAndKeepsDefaultFallback() {
        val apk = "https://github.com/jiabenguiyin/hongguo-watch/releases/download/v0.5.8/a.apk"
        val selected = "https://fastgit.cc/"
        val urls = UpdateMirrorPolicy.downloadCandidateUrls(
            preference = UpdateMirrorPolicy.Preference(UpdateMirrorPolicy.Mode.PREFERRED, selected),
            officialApkUrl = apk,
            mainlandChina = false,
        )

        assertEquals(selected + apk, urls.first())
        assertEquals(UpdateMirrorPolicy.DEFAULT_MIRROR_BASE + apk, urls[1])
        assertEquals(apk, urls.last())
        assertEquals(UpdateMirrorPolicy.PROXY_NODE_KEYS.size + 1, urls.size)
    }

    @Test
    fun preferredOfficialStartsDirectAndKeepsMirrorFallbacks() {
        val apk = "https://github.com/jiabenguiyin/hongguo-watch/releases/download/v0.5.8/a.apk"
        val preference =
            UpdateMirrorPolicy.Preference(UpdateMirrorPolicy.Mode.PREFERRED, UpdateMirrorPolicy.GITHUB_HOME)
        val urls = UpdateMirrorPolicy.downloadCandidateUrls(
            preference = preference,
            officialApkUrl = apk,
            mainlandChina = false,
        )

        assertEquals(apk, urls.first())
        assertEquals(UpdateMirrorPolicy.DEFAULT_MIRROR_BASE + apk, urls[1])
        assertEquals(UpdateMirrorPolicy.PROXY_NODE_KEYS.size + 1, urls.size)
        assertEquals("GitHub 官方", UpdateMirrorPolicy.displayLabel(preference))
    }

    @Test
    fun apiPoolIsIndependentFromApkSelectedMirror() {
        val api = "https://api.github.com/repos/jiabenguiyin/hongguo-watch/releases/latest"
        val urls = UpdateMirrorPolicy.apiCandidateUrls(
            UpdateMirrorPolicy.Preference(
                mode = UpdateMirrorPolicy.Mode.AUTO,
                mirrorBase = UpdateMirrorPolicy.DEFAULT_MIRROR_BASE,
            ),
            api,
        )
        assertEquals(
            listOf(
                "https://ghproxy.imciel.com/$api",
                "https://gh-proxy.com/$api",
                "https://cdn.gh-proxy.com/$api",
                "https://gh.ddlc.top/$api",
                "https://gh.monlor.com/$api",
                api,
            ),
            urls,
        )
        assertFalse(urls.any { it.contains("ghfast.top") })
        assertFalse(urls.any { it.contains("gh.meali.top") })
        assertFalse(urls.any { it.contains("jiashu.1win.eu.org") })
        assertEquals(api, urls.last())
        UpdateMirrorPolicy.API_PROXY_KEYS.forEach { key ->
            assertFalse(UpdateMirrorPolicy.APK_ONLY_MIRROR_KEYS.contains(key))
        }
    }

    @Test
    fun apiPoolIgnoresApkPreferenceEvenWhenNonDefault() {
        val api = "https://api.github.com/repos/jiabenguiyin/hongguo-watch/releases/latest"
        val urls = UpdateMirrorPolicy.apiCandidateUrls(
            UpdateMirrorPolicy.Preference(
                mode = UpdateMirrorPolicy.Mode.PREFERRED,
                mirrorBase = UpdateMirrorPolicy.GITHUB_HOME,
            ),
            api,
        )
        assertFalse(urls.any { it.contains("cdn.akaere.online") })
        assertEquals("https://ghproxy.imciel.com/$api", urls.first())
        assertEquals(api, urls.last())
    }

    @Test
    fun officialModeOnlyUsesGithub() {
        val api = "https://api.github.com/repos/jiabenguiyin/hongguo-watch/releases/latest"
        val apk = "https://github.com/jiabenguiyin/hongguo-watch/releases/download/v0.5.8/a.apk"
        val preference =
            UpdateMirrorPolicy.Preference(UpdateMirrorPolicy.Mode.OFFICIAL, UpdateMirrorPolicy.DEFAULT_MIRROR_BASE)
        assertEquals(listOf(api), UpdateMirrorPolicy.apiCandidateUrls(preference, api))
        assertEquals(listOf(apk), UpdateMirrorPolicy.downloadCandidateUrls(preference, apk, mainlandChina = true))
    }

    @Test
    fun catalogIsShanghaiFullPassWithoutGhfast() {
        assertEquals(
            listOf(
                "cdn.akaere.online",
                "gh.monlor.com",
                "fastgit.cc",
                "github.ikgy.top",
                "git.669966.xyz",
                "down.mxw.xx.kg",
                "tvv.tw",
                "gh.my-website.ccwu.cc",
            ),
            UpdateMirrorPolicy.PROXY_NODE_KEYS,
        )
        assertEquals("cdn.akaere.online", UpdateMirrorPolicy.PROXY_NODE_KEYS.first())
        assertEquals(8, UpdateMirrorPolicy.BUILT_IN_NODES.size)
        assertFalse(UpdateMirrorPolicy.PROXY_NODE_KEYS.contains("ghfast.top"))
        assertFalse(UpdateMirrorPolicy.PROXY_NODE_KEYS.contains("gh.meali.top"))
        assertFalse(UpdateMirrorPolicy.PROXY_NODE_KEYS.contains("ghproxy.imciel.com"))
        assertTrue(UpdateMirrorPolicy.APK_ONLY_MIRROR_KEYS.contains("ghfast.top"))
        assertFalse(UpdateMirrorPolicy.API_PROXY_KEYS.contains("ghfast.top"))
        assertFalse(UpdateMirrorPolicy.isGithubFamilyUrl("https://example.com/a.apk"))
        assertTrue(
            UpdateMirrorPolicy.isGithubFamilyUrl(
                "https://api.github.com/repos/jiabenguiyin/hongguo-watch/releases/latest",
            ),
        )
    }

    @Test
    fun mainlandDetectionUsesLocaleCountryOrTimezone() {
        assertTrue(
            UpdateMirrorPolicy.isLikelyMainlandChina(
                locale = Locale.SIMPLIFIED_CHINESE,
                timeZoneId = "Asia/Tokyo",
            ),
        )
        assertTrue(
            UpdateMirrorPolicy.isLikelyMainlandChina(
                locale = Locale.US,
                timeZoneId = "Asia/Shanghai",
            ),
        )
        assertFalse(
            UpdateMirrorPolicy.isLikelyMainlandChina(
                locale = Locale.JAPAN,
                timeZoneId = "Asia/Tokyo",
            ),
        )
        assertFalse(
            UpdateMirrorPolicy.isLikelyMainlandChina(
                locale = Locale.TRADITIONAL_CHINESE,
                timeZoneId = "Asia/Taipei",
            ),
        )
    }

    @Test
    fun displayLabelShowsHostForAuto() {
        assertEquals(
            "GitHub 官方",
            UpdateMirrorPolicy.displayLabel(
                UpdateMirrorPolicy.Preference(UpdateMirrorPolicy.Mode.OFFICIAL, ""),
            ),
        )
        assertEquals(
            "cdn.akaere.online",
            UpdateMirrorPolicy.displayLabel(
                UpdateMirrorPolicy.Preference(
                    UpdateMirrorPolicy.Mode.AUTO,
                    UpdateMirrorPolicy.DEFAULT_MIRROR_BASE,
                ),
            ),
        )
    }
}
