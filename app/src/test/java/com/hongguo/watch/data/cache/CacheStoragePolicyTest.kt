// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.data.cache

import com.hongguo.watch.data.model.StreamInfo
import com.hongguo.watch.upstream.DanmakuItem
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

class CacheStoragePolicyTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun normalizeCustomPath_acceptsValidAbsolutePathsAndNormalizesSlashes() {
        assertEquals(
            "/storage/sdcard1/HongguoWatch",
            CacheStoragePolicy.normalizeCustomPath("  /storage/sdcard1/HongguoWatch/  "),
        )
        assertEquals(
            "/mnt/extsd/hongguo/cache",
            CacheStoragePolicy.normalizeCustomPath("/mnt//extsd///hongguo/cache///"),
        )
    }

    @Test
    fun normalizeCustomPath_rejectsInvalidRelativeTraversalAndSystemPaths() {
        val invalid = listOf(
            "",
            "   ",
            "/",
            "///",
            "sdcard1/HongguoWatch",
            "/storage/sdcard1/../etc",
            "/storage/./sdcard1",
            "/system",
            "/system/priv-app",
            "/proc/self",
            "/dev/null",
            "/sys/class",
            "/vendor/lib",
            "/apex/com.android.art",
            "/etc/hosts",
            "/storage/sdcard1\nfoo",
            "/storage/sdcard1\u0000foo",
        )
        invalid.forEach { raw ->
            assertNull("Expected null for '$raw'", CacheStoragePolicy.normalizeCustomPath(raw))
        }
    }

    @Test
    fun pathsOverlap_detectsNestedCacheDirectoriesWithoutFalsePositives() {
        val base = tmp.newFolder("base")
        val nestedInVideo = File(base, "${VideoCacheManager.DIR_NAME}/sub")
        val nestedInDanmaku = File(base, "${DanmakuCacheStore.DIR_NAME}/sub")
        val safeChild = File(base, "custom_sub")
        val sibling = tmp.newFolder("other")

        assertTrue(CacheStoragePolicy.pathsOverlap(base, base))
        assertTrue(CacheStoragePolicy.pathsOverlap(base, nestedInVideo))
        assertTrue(CacheStoragePolicy.pathsOverlap(base, nestedInDanmaku))
        assertTrue(CacheStoragePolicy.pathsOverlap(nestedInVideo, base))
        assertFalse(CacheStoragePolicy.pathsOverlap(base, safeChild))
        assertFalse(CacheStoragePolicy.pathsOverlap(base, sibling))
    }

    @Test
    fun needsLegacyStoragePermission_exemptsAppDirsAndChecksApiRange() {
        val internal = tmp.newFolder("internal_files")
        val extApp = tmp.newFolder("ext_app_files")
        val sdRoot = tmp.newFolder("sd_root")
        val appOwned = listOf(internal, extApp)

        assertFalse(CacheStoragePolicy.needsLegacyStoragePermission(28, internal, appOwned))
        assertFalse(CacheStoragePolicy.needsLegacyStoragePermission(28, File(extApp, "sub"), appOwned))
        assertTrue(CacheStoragePolicy.needsLegacyStoragePermission(24, File(sdRoot, "HongguoWatch"), appOwned))
        assertTrue(CacheStoragePolicy.needsLegacyStoragePermission(29, File(sdRoot, "HongguoWatch"), appOwned))
        assertFalse(CacheStoragePolicy.needsLegacyStoragePermission(30, File(sdRoot, "HongguoWatch"), appOwned))
        assertFalse(CacheStoragePolicy.needsLegacyStoragePermission(34, File(sdRoot, "HongguoWatch"), appOwned))
    }

    @Test
    fun probeWritable_createsDirCleansProbeAndRejectsFileConflicts() {
        val fresh = File(tmp.root, "fresh_sd/HongguoWatch")
        val ok = CacheStoragePolicy.probeWritable(fresh)
        assertTrue(ok.ok)
        assertTrue(fresh.isDirectory)
        assertTrue(fresh.listFiles().orEmpty().isEmpty())

        val blockingFile = tmp.newFile("not_a_dir")
        val failFile = CacheStoragePolicy.probeWritable(blockingFile)
        assertFalse(failFile.ok)
        assertEquals(WriteCheckFailure.NOT_WRITABLE, failFile.failure)

        val conflictDir = tmp.newFolder("conflict_dir")
        File(conflictDir, VideoCacheManager.DIR_NAME).writeText("conflict")
        val failConflict = CacheStoragePolicy.probeWritable(conflictDir)
        assertFalse(failConflict.ok)
    }

    @Test
    fun safeReplaceFile_overwritesExistingTargetCleanly() {
        val dir = tmp.newFolder("replace")
        val target = File(dir, "clip.mp4").apply { writeText("old-data") }
        val tmpFile = File(dir, "clip.mp4.tmp").apply { writeText("new-longer-data") }

        CacheStoragePolicy.safeReplaceFile(tmpFile, target)

        assertEquals("new-longer-data", target.readText())
        assertFalse(tmpFile.exists())
        assertFalse(File(dir, "clip.mp4.bak").exists())
    }

    @Test
    fun migrateAndHotSwitch_movesVideosAndDanmakuMergesExistingIndexAndFreesSource() = runBlocking {
        val dirA = tmp.newFolder("internal_base")
        val dirB = tmp.newFolder("sd_base")
        val dirC = tmp.newFolder("empty_base")

        val server = MockWebServer()
        server.start()
        try {
            // 先在 SD 卡（dirB）放一部原有缓存剧，验证迁移合并索引时不会抹掉 SD 卡原有缓存
            val preExistingCache = VideoCacheManager(
                rootDir = File(dirB, VideoCacheManager.DIR_NAME),
                http = OkHttpClient.Builder().retryOnConnectionFailure(false).build(),
                budgetProvider = { 128L * 1024 * 1024 },
                freeSpaceProvider = { 512L * 1024 * 1024 },
            )
            server.enqueue(MockResponse().setBody("sd-existing-clip-bytes"))
            preExistingCache.enqueue(
                VideoCacheRequest("s_sd", "e_sd_1", "内存卡旧剧", 1),
                StreamInfo(server.url("/sd1").toString(), quality = "480p"),
            )!!.await()
            assertEquals(1, preExistingCache.listReady().size)

            // 在内置存储（dirA）缓存一部剧 + 离线弹幕 + 一个应被跳过的残留 .part 文件
            val danmakuStore = DanmakuCacheStore(File(dirA, DanmakuCacheStore.DIR_NAME))
            val videoCache = VideoCacheManager(
                rootDir = File(dirA, VideoCacheManager.DIR_NAME),
                http = OkHttpClient.Builder().retryOnConnectionFailure(false).build(),
                budgetProvider = { 128L * 1024 * 1024 },
                freeSpaceProvider = { 512L * 1024 * 1024 },
            )
            server.enqueue(MockResponse().setBody("internal-video-payload-123456"))
            videoCache.enqueue(
                VideoCacheRequest("s_int", "e_int_1", "内置缓存剧", 1),
                StreamInfo(server.url("/int1").toString(), quality = "480p"),
            )!!.await()
            danmakuStore.write(
                seriesId = "s_int",
                episodeId = "e_int_1",
                items = listOf(DanmakuItem("d1", "好看！", 1200L)),
                updatedAtMs = 1000L,
            )
            val stalePart = File(File(dirA, VideoCacheManager.DIR_NAME), "stale.part").apply {
                writeText("incomplete")
            }

            // 执行迁移 dirA -> dirB
            val summary = CacheStoragePolicy.migrateCacheDirectories(
                fromBase = dirA,
                toBase = dirB,
                availableBytesProvider = { 512L * 1024 * 1024 },
                headroomBytes = 1024L,
            )
            assertEquals(1, summary.videoFilesCopied)
            assertEquals(1, summary.danmakuFilesCopied)
            assertTrue(summary.copiedBytes > 0L)

            // 源目录已迁移的正式视频/索引/弹幕已释放，残留 .part 没被拷到目标
            val srcVideoRemaining = File(dirA, VideoCacheManager.DIR_NAME).listFiles().orEmpty()
            assertTrue(srcVideoRemaining.none { it.name.endsWith(".mp4") || it.name == "index.json" })
            assertTrue(stalePart.isFile)
            assertFalse(File(File(dirB, VideoCacheManager.DIR_NAME), "stale.part").exists())
            assertTrue(File(dirA, DanmakuCacheStore.DIR_NAME).listFiles().orEmpty().isEmpty())

            // 热切换内存实例至 dirB，验证新旧两部剧与弹幕均完整可读
            videoCache.switchRootDirectory(File(dirB, VideoCacheManager.DIR_NAME))
            danmakuStore.switchRootDirectory(File(dirB, DanmakuCacheStore.DIR_NAME))

            assertEquals(2, videoCache.listReady().size)
            val migratedFile = videoCache.resolvePlayFile("s_int", "e_int_1")
            assertNotNull(migratedFile)
            assertEquals("internal-video-payload-123456", migratedFile!!.readText())
            assertTrue(migratedFile.absolutePath.startsWith(dirB.absolutePath))

            val preservedSdFile = videoCache.resolvePlayFile("s_sd", "e_sd_1")
            assertNotNull(preservedSdFile)
            assertEquals("sd-existing-clip-bytes", preservedSdFile!!.readText())

            val migratedDanmaku = danmakuStore.read("s_int", "e_int_1")
            assertNotNull(migratedDanmaku)
            assertEquals(1, migratedDanmaku!!.items.size)
            assertEquals("好看！", migratedDanmaku.items.first().text)

            // 再模拟「仅切换」到空目录 dirC：列表变空，但 dirB 原文件完好保留
            videoCache.switchRootDirectory(File(dirC, VideoCacheManager.DIR_NAME))
            danmakuStore.switchRootDirectory(File(dirC, DanmakuCacheStore.DIR_NAME))
            assertTrue(videoCache.listReady().isEmpty())
            assertTrue(danmakuStore.snapshotMeta().isEmpty())
            assertTrue(migratedFile.isFile)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun migrateCacheDirectories_abortsOnLowSpaceWithoutTouchingSource() {
        val dirA = tmp.newFolder("src_low")
        val dirB = tmp.newFolder("dst_low")
        val srcVideoDir = File(dirA, VideoCacheManager.DIR_NAME).apply { mkdirs() }
        val clip = File(srcVideoDir, "clip.mp4").apply { writeBytes(ByteArray(4096) { 7 }) }

        var caught: IOException? = null
        try {
            CacheStoragePolicy.migrateCacheDirectories(
                fromBase = dirA,
                toBase = dirB,
                availableBytesProvider = { 1024L },
                headroomBytes = 2048L,
            )
        } catch (err: IOException) {
            caught = err
        }

        assertNotNull(caught)
        assertTrue(VideoCacheManager.isNoSpace(caught!!))
        assertTrue(clip.isFile)
        assertEquals(4096L, clip.length())
        assertFalse(File(File(dirB, VideoCacheManager.DIR_NAME), "clip.mp4").exists())
    }

    @Test
    fun formatCompactPath_preservesShortAndEllipsizesMiddleOfLongPath() {
        assertEquals("/mnt/extsd", CacheStoragePolicy.formatCompactPath("/mnt/extsd", 24))
        val longPath = "/storage/1234-5678/Android/data/com.hongguo.watch/files"
        val compact = CacheStoragePolicy.formatCompactPath(longPath, 26)
        assertEquals(26, compact.length)
        assertTrue(compact.startsWith("/storage/"))
        assertTrue(compact.endsWith("/files"))
        assertTrue(compact.contains("..."))
    }
}
