package com.hongguo.watch.data.reader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class NovelOfflineCacheTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun downloadFixture(size: Int, load: (Int) -> PublishedChapter): Pair<NovelDownloadProgress, List<Int>> {
        val book = Novel("71234567", "模拟章节")
        val chapters = (1..size).map { NovelChapter((8200000 + it).toString(), "第 ${it} 章") }
        val cache = NovelOfflineCache(
            rootDir = tempFolder.newFolder(),
            keyBytes = NovelCacheCrypto.generateKeyBytes(),
            fetchDirectory = { NovelDirectory(book, chapters) },
            fetchChapter = { _, id -> load(id.toInt() - 8200000) },
            throttleDelayMs = 0L,
        )
        val finished = CountDownLatch(1)
        var result: NovelDownloadProgress? = null
        cache.enqueueDownload(book, null, size, chapters.mapTo(linkedSetOf()) { it.id }) {
            result = it
            finished.countDown()
        }
        assertTrue(finished.await(20, TimeUnit.SECONDS))
        return requireNotNull(result) to cache.cachedChapterIds(book.id).map { it.toInt() - 8200000 }.sorted()
    }

    @Test fun doNotContinueAfterRateOrPermissionFailures() {
        for (code in listOf(401, 403, 429)) {
            val (progress, saved) = downloadFixture(5) { n ->
                if (n == 2) throw java.io.IOException("HTTP $code")
                PublishedChapter("测试 $n", null, false)
            }
            assertEquals(listOf(1), saved)
            assertEquals("HTTP $code", progress.stopReason)
        }
        assertFalse(NovelOfflineCache.isRateLimitOrSecurityError("请求超时 4291 ms"))
    }

    @Test fun emptyOrTruncatedFilesCanBeDownloadedAgain() {
        val root = tempFolder.newFolder()
        val book = Novel("71234567", "模拟章节")
        val id = "8200001"
        val cache = NovelOfflineCache(root, NovelCacheCrypto.generateKeyBytes(),
            { error("offline") }, { _, _ -> error("offline") })
        val full = PublishedChapter("测试正文", null, false)
        for (size in listOf(0, 16, 32)) {
            assertTrue(cache.saveChapter(book.id, id, full))
            val file = root.walkTopDown().first { it.name == NovelCacheCrypto.opaqueId(id) + ".vlt" }
            file.writeBytes(ByteArray(size))
            assertFalse(cache.hasChapterFile(book.id, id))
            assertTrue(cache.cachedChapterIds(book.id).isEmpty())
            assertNull(cache.readChapter(book.id, id))
        }
        assertTrue(cache.saveChapter(book.id, id, full))
        assertEquals(setOf(id), cache.cachedChapterIds(book.id))
    }

    @Test fun firstTwoPartialChaptersDoNotHideCompleteOnesThatFollow() {
        val (result, saved) = downloadFixture(6) { n ->
            PublishedChapter("章节内容 $n", null, preview = n <= 2 || n == 5)
        }
        assertEquals(listOf(3, 4, 6), saved)
        assertEquals(3, result.doneCount)
        assertEquals(3, result.skippedPreviewCount)
        assertFalse(result.stopReason.contains("账号"))
    }

    @Test fun isolatedPartialChaptersDoNotStopTheBook() {
        val (result, saved) = downloadFixture(9) { n ->
            PublishedChapter("章节内容 $n", null, preview = n == 2 || n == 7)
        }
        assertEquals(listOf(1, 3, 4, 5, 6, 8, 9), saved)
        assertEquals(2, result.skippedPreviewCount)
    }

    @Test fun repeatedPartialsStopEarlyWithoutBlamingAccountOrCachingSamples() {
        val attempts = mutableListOf<Int>()
        val (result, saved) = downloadFixture(871) { n ->
            attempts += n
            PublishedChapter("片段 $n", null, preview = true)
        }
        assertEquals(listOf(1, 2, 3), attempts)
        assertTrue(saved.isEmpty())
        assertEquals(871, result.totalCount)
        assertEquals(0, result.doneCount)
        assertFalse(result.stopReason.contains("账号"))
        assertTrue(result.stopReason.contains("不完整"))
        assertEquals("8200004", result.nextChapterId)
    }

    @Test fun partialAtEndDoesNotOfferAnEmptyContinuation() {
        val (result, _) = downloadFixture(3) { n ->
            PublishedChapter("不应记录的用户内容 $n", null, true, ChapterParagraphCounts(42, 9, 9))
        }
        assertNull(result.nextChapterId)
        assertEquals("NovelCache selected=3 saved=0 partial=3 failed=0 firstPartial=1 declared=42 free=9 received=9",
            result.diagnostic())
    }

    @Test fun mixedPartialAndFailedRequestsDoNotRunThroughTheEntireBook() {
        val calls = mutableListOf<Int>()
        val (result, _) = downloadFixture(871) { n ->
            calls += n
            if (n == 2) throw java.io.IOException("网络错误")
            PublishedChapter("试读", null, true)
        }
        assertEquals(listOf(1, 2, 3), calls)
        assertNull(result.nextChapterId)
        assertEquals(1, result.failedCount)
        assertEquals(2, result.skippedPreviewCount)
        assertEquals("连续 3 章未能缓存", result.incompleteReason())
    }

    @Test fun bookOf871ChaptersCanResumeAfterAPartialPrefixWithoutSavingOrRepeatingIt() {
        val root = tempFolder.newFolder()
        val book = Novel("71234567", "模拟章节")
        val chapters = (1..871).map { NovelChapter((8300000 + it).toString(), "第 ${it} 章") }
        val requests = mutableListOf<String>()
        val key = NovelCacheCrypto.generateKeyBytes()
        var partial = true
        fun makeCache() = NovelOfflineCache(root, key, { NovelDirectory(book, chapters) }, { _, id ->
            requests += id
            val n = id.toInt() - 8300000
            PublishedChapter("第 $n 章", null, preview = partial && n <= 3)
        }, throttleDelayMs = 0)
        fun runBatch(from: String?): NovelDownloadProgress {
            val done = CountDownLatch(1)
            var result: NovelDownloadProgress? = null
            val ids = chapters.map { it.id }.dropWhile { from != null && it != from }.toSet()
            makeCache().enqueueDownload(book, null, ids.size, ids) {
                result = it
                done.countDown()
            }
            assertTrue(done.await(60, TimeUnit.SECONDS))
            return requireNotNull(result)
        }
        val blocked = runBatch(null)
        assertEquals(0, blocked.doneCount)
        assertEquals(chapters[3].id, blocked.nextChapterId)
        assertEquals(868, runBatch(blocked.nextChapterId).doneCount)
        assertEquals(chapters.map { it.id }, requests)
        val restored = makeCache()
        assertEquals(868, restored.cachedCount(book.id))
        assertNull(restored.readChapter(book.id, chapters[0].id))
        assertEquals("第 4 章", restored.readChapter(book.id, chapters[3].id)?.paragraphs)
        assertEquals("第 871 章", restored.readChapter(book.id, chapters.last().id)?.paragraphs)
        partial = false
        requests.clear()
        assertEquals(3, runBatch(null).doneCount)
        assertEquals(chapters.take(3).map { it.id }, requests)
        assertEquals(871, makeCache().cachedCount(book.id))
    }

    @Test fun permissionFailureIsNotRetriedAsPartial() {
        val (result, saved) = downloadFixture(871) { n ->
            if (n == 1) PublishedChapter("片段", null, preview = true)
            else if (n == 2) throw OfficialReaderAuthException(101009, "暂无本章阅读权限")
            else error("不应再请求")
        }
        assertTrue(saved.isEmpty())
        assertEquals(1, result.skippedPreviewCount)
        assertEquals(1, result.failedCount)
        assertEquals("暂无本章阅读权限", result.stopReason)
    }

    @Test
    fun cryptoSealsPlaintextAndRejectsWrongKeyAadOrTampering() {
        val key = NovelCacheCrypto.generateKeyBytes()
        val otherKey = NovelCacheCrypto.generateKeyBytes()
        val secretText = "第一章 神秘暗号：夜班车开往有星星的那一站。"
        val plain = secretText.toByteArray(Charsets.UTF_8)

        val blob = NovelCacheCrypto.encrypt(plain, key, "ch:7123456:8123456")
        assertFalse(
            "Ciphertext must not contain plaintext UTF-8",
            String(blob, Charsets.ISO_8859_1).contains("神秘暗号"),
        )

        val decrypted = NovelCacheCrypto.decrypt(blob, key, "ch:7123456:8123456")
        assertNotNull(decrypted)
        assertEquals(secretText, String(decrypted!!, Charsets.UTF_8))

        assertNull(NovelCacheCrypto.decrypt(blob, otherKey, "ch:7123456:8123456"))
        assertNull(NovelCacheCrypto.decrypt(blob, key, "ch:7123456:9999999"))

        val tampered = blob.copyOf()
        tampered[tampered.lastIndex] = (tampered[tampered.lastIndex].toInt() xor 0xFF).toByte()
        assertNull(NovelCacheCrypto.decrypt(tampered, key, "ch:7123456:8123456"))
    }

    @Test
    fun roundTripDirectoryAndChapterRefusesPreviewAndNeverWritesPlaintext() {
        val root = tempFolder.newFolder("vault")
        val book = Novel("71234567890", "测试小说", "作者甲", "", "简介", 2)
        val ch1 = NovelChapter("81234567891", "第一章 初见", 2000)
        val ch2 = NovelChapter("81234567892", "第二章 试读", 2000)
        val dir = NovelDirectory(book, listOf(ch1, ch2))

        val cache = NovelOfflineCache(
            rootDir = root,
            keyBytes = NovelCacheCrypto.generateKeyBytes(),
            fetchDirectory = { dir },
            fetchChapter = { _, _ -> PublishedChapter("正文内容", null, preview = false) },
            throttleDelayMs = 0L,
        )

        cache.saveDirectory(dir)
        val restoredDir = cache.readDirectory(book.id)
        assertNotNull(restoredDir)
        assertEquals(book.title, restoredDir!!.book.title)
        assertEquals(listOf(ch1.id, ch2.id), restoredDir.chapters.map { it.id })

        val fullText = "独一无二的完整章节正文内容，不能以明文落盘。"
        assertTrue(cache.saveChapter(book.id, ch1.id, PublishedChapter(fullText, null, preview = false)))
        assertFalse(cache.saveChapter(book.id, ch2.id, PublishedChapter("仅试读片段", null, preview = true)))
        assertFalse(cache.saveRequestedChapter(book.id, ch2.id, PublishedChapter("仅试读片段", null, preview = true)))
        assertFalse(cache.saveRequestedChapter(book.id, ch2.id, PublishedChapter("", null, preview = false)))

        assertEquals(setOf(ch1.id), cache.cachedChapterIds(book.id))
        assertEquals(1, cache.cachedCount(book.id))
        val readBack = cache.readChapter(book.id, ch1.id)
        assertNotNull(readBack)
        assertEquals(fullText, readBack!!.paragraphs)
        assertFalse(readBack.preview)
        assertNull(cache.readChapter(book.id, ch2.id))

        // Verify zero files on disk contain plaintext
        val allBytes = root.walkTopDown().filter { it.isFile }.map { it.readBytes() }.toList()
        assertTrue(allBytes.isNotEmpty())
        for (fileBytes in allBytes) {
            assertFalse(String(fileBytes, Charsets.UTF_8).contains("独一无二的完整章节"))
            assertFalse(String(fileBytes, Charsets.UTF_8).contains("测试小说"))
        }

        assertTrue(cache.removeBook(book.id))
        assertEquals(0, cache.cachedCount(book.id))
        assertNull(cache.readDirectory(book.id))
        assertNull(cache.readChapter(book.id, ch1.id))
    }

    @Test
    fun enqueueDownloadSkipsCachedAndStopsImmediatelyOnRateLimit() {
        val root = tempFolder.newFolder("vault_batch")
        val book = Novel("72345678901", "风控测试书", "作者乙", "", "", 5)
        val chapters = (1..5).map { NovelChapter("8234567890$it", "第${it}章", 1500) }
        val dir = NovelDirectory(book, chapters)
        val fetchedIds = mutableListOf<String>()

        val cache = NovelOfflineCache(
            rootDir = root,
            keyBytes = NovelCacheCrypto.generateKeyBytes(),
            fetchDirectory = { dir },
            fetchChapter = { _, cid ->
                fetchedIds += cid
                if (cid == chapters[3].id) {
                    throw InvalidBook("请求过于频繁（101033），请稍后再试")
                }
                PublishedChapter("正文 $cid", null, preview = false)
            },
            throttleDelayMs = 0L,
        )

        // Pre-cache chapter 2 so batch starting at chapter 2 skips it
        cache.saveChapter(book.id, chapters[1].id, PublishedChapter("已缓存第二章", null, preview = false))

        val latch = CountDownLatch(1)
        var finalProgress: NovelDownloadProgress? = null
        cache.enqueueDownload(book, startChapterId = chapters[1].id, batchSize = 999) { p ->
            finalProgress = p
            latch.countDown()
        }
        assertTrue("Download did not finish in time", latch.await(5, TimeUnit.SECONDS))
        assertNotNull(finalProgress)
        // Chapter 2 was skipped; Chapter 3 succeeded; Chapter 4 triggered rate limit and stopped before Chapter 5!
        assertEquals(listOf(chapters[2].id, chapters[3].id), fetchedIds)
        assertEquals(1, finalProgress!!.doneCount)
        assertTrue(finalProgress!!.stopReason.contains("101033"))
        assertEquals(setOf(chapters[1].id, chapters[2].id), cache.cachedChapterIds(book.id))
    }

    @Test fun wholeBookAndSparseChoiceAreIndependentOfCurrentChapterAndQuickLimit() {
        val book = Novel("12345678", "测试小说")
        val chapters = (1..105).map { NovelChapter((8300000 + it).toString(), "第${it}章") }
        val fetched = mutableListOf<String>()
        val cache = NovelOfflineCache(
            rootDir = tempFolder.newFolder("selected"),
            keyBytes = NovelCacheCrypto.generateKeyBytes(),
            fetchDirectory = { NovelDirectory(book, chapters) },
            fetchChapter = { _, id -> fetched.add(id); PublishedChapter("正文 $id", null, false) },
            throttleDelayMs = 0,
        )
        fun runBatch(ids: Set<String>): NovelDownloadProgress {
            val done = CountDownLatch(1)
            var result: NovelDownloadProgress? = null
            cache.enqueueDownload(book, chapters.last().id, ids.size, selectedIds = ids) {
                result = it
                done.countDown()
            }
            assertTrue(done.await(12, TimeUnit.SECONDS))
            return requireNotNull(result)
        }
        val ids = chapters.map { it.id }
        val subset = setOf(ids[100], ids[0], ids[52])
        assertEquals(3, runBatch(subset).doneCount)
        assertEquals(listOf(ids[0], ids[52], ids[100]), fetched)
        fetched.clear()
        assertEquals(102, runBatch(ids.toSet()).doneCount)
        assertEquals(ids.filterNot { it in subset }, fetched)
        assertEquals(ids.toSet(), cache.cachedChapterIds(book.id))
        assertEquals(0, runBatch(ids.toSet()).totalCount)
        assertEquals(102, fetched.size)
    }
}
