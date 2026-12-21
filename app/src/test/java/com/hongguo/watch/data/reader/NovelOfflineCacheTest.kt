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
