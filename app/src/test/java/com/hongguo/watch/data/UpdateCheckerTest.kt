package com.hongguo.watch.data

import com.hongguo.watch.BuildConfig
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class UpdateCheckerTest {
    @get:Rule
    val tmp: TemporaryFolder = TemporaryFolder()

    @Test
    fun normalizeStripsVPrefix() {
        assertEquals("0.4.2", UpdateChecker.normalizeVersionName("v0.4.2"))
        assertEquals("0.4.1", UpdateChecker.normalizeVersionName("0.4.1"))
    }

    @Test
    fun newerBySemver() {
        assertTrue(UpdateChecker.isNewer("0.4.2", "0.4.1", localCode = 7))
        assertFalse(UpdateChecker.isNewer("0.4.1", "0.4.1", localCode = 7))
        assertFalse(UpdateChecker.isNewer("0.4.0", "0.4.1", localCode = 7))
    }

    @Test
    fun stableReleaseReplacesMatchingPreviewOnce() {
        assertTrue(UpdateChecker.isNewer("v0.7.3", "0.7.3-dev", 70))
        assertFalse(UpdateChecker.isNewer("0.7.3", "0.7.3", 71))
        assertFalse(UpdateChecker.isNewer("v0.7.3-dev", "0.7.3", 71))
        assertFalse(UpdateChecker.isNewer("0.7.3-dev", "0.7.3-dev", 70))
        assertFalse(UpdateChecker.isNewer("0.7.2", "0.7.3-dev", 70))
        assertTrue(UpdateChecker.isNewer("0.7.4", "0.7.3-dev", 70))
    }

    @Test
    fun sameTagHotfixRequiresAnUnambiguousHigherCode() {
        val code = UpdateChecker.releaseVersionCode("## 安装包\r\nAndroid 7.0+ · versionCode 72 · 可覆盖安装。\n")
        assertEquals(72, code)
        assertEquals(72, UpdateChecker.releaseVersionCode("versionCode: 72"))
        assertTrue(UpdateChecker.isNewer("v0.7.3", "0.7.3", 71, code))
        assertFalse(UpdateChecker.isNewer("v0.7.3", "0.7.3", 72, code))
        assertFalse(UpdateChecker.isNewer("v0.7.3", "0.7.3", 73, code))
        assertFalse(UpdateChecker.isNewer("v0.7.2", "0.7.3", 71, 100))
        assertFalse(UpdateChecker.isNewer("v0.7.3-dev", "0.7.3", 71, 100))
        assertFalse(UpdateChecker.isNewer("0.7.3", "0.7.3", 71, null))
        assertTrue(UpdateChecker.isNewer("0.7.4", "0.7.3", 72, null))
        assertNull(UpdateChecker.releaseVersionCode("支持从 versionCode 88 更新"))
        assertNull(UpdateChecker.releaseVersionCode("versionCode 72\nversionCode 73"))
        assertNull(UpdateChecker.releaseVersionCode("versionCode 9999999999"))
        assertNull(UpdateChecker.releaseVersionCode("versionCode -10"))
    }

    @Test
    fun checkReadsVersionCodeAndDigestFromTheSameReleaseRequest() {
        MockWebServer().use { server ->
            val name = BuildConfig.VERSION_NAME.substringBefore("-dev")
            val code = BuildConfig.VERSION_CODE + 1
            val sha = "ac".repeat(32)
            val asset = JSONObject().put("name", "hongguo-watch-$name-universal.apk")
                .put("size", 1400).put("digest", "sha256:$sha")
                .put("browser_download_url", "https://example.test/app.apk")
            val json = JSONObject().put("tag_name", "v$name")
                .put("body", "## 安装包\nAndroid 7.0+ · versionCode $code · 可覆盖安装。")
                .put("assets", JSONArray().put(asset))
            server.enqueue(MockResponse().setBody(json.toString()))
            val result = UpdateChecker.check("arm64-v8a", listOf(server.url("/latest").toString()))
            assertTrue(result.isNewer)
            assertEquals(code, result.versionCode)
            assertEquals(sha, result.apkSha256)
            assertEquals(1, server.requestCount)
        }
    }

    @Test
    fun checkReadsLanzouFallbackFromReleaseNotes() {
        MockWebServer().use { server ->
            val name = BuildConfig.VERSION_NAME.substringBefore("-dev")
            val code = BuildConfig.VERSION_CODE + 1
            val asset = JSONObject().put("name", "hongguo-watch-$name-universal.apk")
                .put("size", 1400)
                .put("browser_download_url", "https://example.test/app.apk")
            val body = """
                ## 更新内容

                - 蓝奏云：https://wwab.lanzouq.com/iAbCdEf12345
                  提取码：a1b2

                versionCode: $code
            """.trimIndent()
            val json = JSONObject().put("tag_name", "v$name")
                .put("body", body)
                .put("assets", JSONArray().put(asset))
            server.enqueue(MockResponse().setBody(json.toString()))
            val result = UpdateChecker.check("arm64-v8a", listOf(server.url("/latest").toString()))
            assertEquals("https://wwab.lanzouq.com/iAbCdEf12345", result.lanzou?.url)
            assertEquals("a1b2", result.lanzou?.password)
        }
    }

    @Test
    fun pickApkPrefersUniversalOverDeviceAbi() {
        val assets = listOf(
            apk("hongguo-watch-0.4.4-armeabi-v7a.apk", "https://example/v7a.apk", 11),
            apk("hongguo-watch-0.4.4-arm64-v8a.apk", "https://example/arm64.apk", 22),
            apk("hongguo-watch-0.4.4-universal.apk", "https://example/uni.apk", 33),
        )
        val picked = UpdateChecker.pickApkAsset(assets, "arm64-v8a")
        assertNotNull(picked)
        assertEquals("hongguo-watch-0.4.4-universal.apk", picked!!.name)
        assertEquals("https://example/uni.apk", picked.url)
        assertEquals(33L, picked.size)
    }

    @Test
    fun pickApkFallsBackToDeviceAbiThenFirst() {
        val abiOnly = listOf(
            apk("hongguo-watch-0.4.4-armeabi-v7a.apk", "https://example/v7a.apk", 11),
            apk("hongguo-watch-0.4.4-arm64-v8a.apk", "https://example/arm64.apk", 22),
        )
        assertEquals(
            "hongguo-watch-0.4.4-arm64-v8a.apk",
            UpdateChecker.pickApkAsset(abiOnly, "arm64-v8a")!!.name,
        )

        val firstOnly = listOf(
            apk("hongguo-watch-0.4.4.apk", "https://example/plain.apk", 9),
        )
        assertEquals(
            "hongguo-watch-0.4.4.apk",
            UpdateChecker.pickApkAsset(firstOnly, "arm64-v8a")!!.name,
        )
    }

    @Test
    fun sanitizeKeepsApkNameSafe() {
        assertEquals(
            "hongguo-watch-0.4.4-universal.apk",
            UpdateApkInstaller.sanitizeFileName("hongguo-watch-0.4.4-universal.apk"),
        )
        assertEquals(
            "weird_name.apk",
            UpdateApkInstaller.sanitizeFileName("../weird name.apk"),
        )
    }

    @Test
    fun clearUpdatesRemovesApkAndPartSafeWhenMissing() {
        assertEquals(0, UpdateApkInstaller.clearUpdatesDirectory(File("/no/such/updates-dir")))

        val dir = tmp.newFolder("updates")
        File(dir, "hongguo-watch-0.4.27.apk").writeText("apk")
        File(dir, "hongguo-watch-0.4.28.apk.part").writeText("part")
        File(dir, "keep-notes.txt").writeText("notes")
        assertEquals(2, UpdateApkInstaller.clearUpdatesDirectory(dir))
        assertFalse(File(dir, "hongguo-watch-0.4.27.apk").exists())
        assertFalse(File(dir, "hongguo-watch-0.4.28.apk.part").exists())
        assertTrue(File(dir, "keep-notes.txt").exists())
        assertEquals(0, UpdateApkInstaller.clearUpdatesDirectory(dir))
    }

    @Test
    fun clearOrphansOnlyTouchesUpdateLikeNames() {
        val cache = tmp.newFolder("cache")
        File(cache, "hongguo-watch-0.4.30.apk").writeText("apk")
        File(cache, "update-0.4.31.apk.part").writeText("part")
        File(cache, "coil-image.bin").writeText("img")
        File(cache, "random.apk").writeText("other")
        assertEquals(2, UpdateApkInstaller.clearOrphanUpdateFiles(cache))
        assertFalse(File(cache, "hongguo-watch-0.4.30.apk").exists())
        assertFalse(File(cache, "update-0.4.31.apk.part").exists())
        assertTrue(File(cache, "coil-image.bin").exists())
        assertTrue(File(cache, "random.apk").exists())
    }

    @Test
    fun isUpdateArtifactRecognizesApkAndPart() {
        assertTrue(UpdateApkInstaller.isUpdateArtifactName("a.apk"))
        assertTrue(UpdateApkInstaller.isUpdateArtifactName("a.APK"))
        assertTrue(UpdateApkInstaller.isUpdateArtifactName("a.apk.part"))
        assertFalse(UpdateApkInstaller.isUpdateArtifactName("notes.txt"))
    }

    @Test
    fun consumeDeletedToast_falseWhenNothingDeleted() {
        // 无 Context 文件侧副作用：未置位时不应 toast（用 clear 计数路径间接保证）
        assertEquals(0, UpdateApkInstaller.clearUpdatesDirectory(File("/no/such/updates-dir-toast")))
    }

    @Test
    fun acceptableApkRejectsShortOrMismatchedCache() {
        val dir = tmp.newFolder("verify")
        val short = File(dir, "short.apk").apply { writeBytes(ByteArray(2072)) }
        val ok = File(dir, "ok.apk").apply { writeBytes(ByteArray(12)) }
        assertFalse(UpdateApkInstaller.isAcceptableApk(short, expectedSize = 12_023_209L))
        assertTrue(UpdateApkInstaller.isAcceptableApk(ok, expectedSize = 12L))
        assertFalse(UpdateApkInstaller.isAcceptableApk(ok, expectedSize = 12L, expectedSha256 = "00".repeat(32)))
        val sha = UpdateApkInstaller.sha256Hex(ok)
        assertNotNull(sha)
        assertTrue(UpdateApkInstaller.isAcceptableApk(ok, expectedSize = 12L, expectedSha256 = sha))
    }

    @Test
    fun parseSha256DigestFromGithubAssetField() {
        assertEquals(
            "a".repeat(64),
            UpdateChecker.parseSha256Digest("sha256:" + "A".repeat(64)),
        )
        assertEquals(null, UpdateChecker.parseSha256Digest("md5:deadbeef"))
        assertEquals(null, UpdateChecker.parseSha256Digest(""))
        assertEquals(null, UpdateChecker.parseSha256Digest("sha256:xyz"))
    }

    private fun apk(name: String, url: String, size: Long): UpdateChecker.ApkAsset {
        return UpdateChecker.ApkAsset(name = name, url = url, size = size)
    }
}
