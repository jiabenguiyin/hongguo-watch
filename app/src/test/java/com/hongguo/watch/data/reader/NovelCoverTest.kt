// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.data.reader

import com.hongguo.watch.data.CoverUrls
import com.hongguo.watch.upstream.AudiobookParser
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException

class NovelCoverTest {
    @get:Rule val temp = TemporaryFolder()
    private val art = "https://example.org/text.jpg"
    private val audio = "https://example.org/audio.jpg"
    private val book = Novel("71234567", "测试书", "作者", art, "简介", 2)
    private val chapters = listOf(NovelChapter("81234567", "第一章"), NovelChapter("81234568", "第二章"))
    private val directory = NovelDirectory(book, chapters)
    private val chapter = PublishedChapter("测试文本", null, false)
    private val bytes = "fixture thumbnail".toByteArray()

    private fun row() = JSONObject().put("book_id", book.id).put("book_name", book.title).put("genre", 0)
        .put("audio_thumb_uri", audio).put("audio_thumb_url_hd", audio).put("thumb_url", art)

    @Test fun mixedRowsPreferTheTextEditionOnlyInTheNovelScreens() = runBlocking {
        val entry = row()
        val cells = JSONArray().put(JSONObject().put("book_data", JSONArray().put(entry)))
        val catalog = NovelCatalog({ path, _ ->
            val search = path.startsWith("search")
            val tab = JSONObject().put("tab_type", if (search) 1 else 2).put(if (search) "data" else "cell_data", cells)
            JSONObject().put("code", 0).put(if (search) "search_tabs" else "tab_item", JSONArray().put(tab))
        }, CoverUrls::normalize)
        for (keyword in listOf("", "测试")) assertEquals(art, catalog.list(keyword, 0, "").books.single().cover)
        assertEquals(art, ReadingSync.parseBook(entry)!!.cover)
        assertEquals(audio, AudiobookParser.parseBook(entry, CoverUrls::normalize)!!.cover)
        entry.put("thumb_url", JSONObject.NULL).put("detail_page_thumb_url", art)
        assertEquals(art, novelCover(entry, CoverUrls::normalize))
        entry.put("detail_page_thumb_url", "file:///sdcard/unused")
        assertEquals("", novelCover(entry, CoverUrls::normalize))
    }

    @Test fun oldMetadataOnlyDiscardsUnverifiedArtwork() {
        val raw = JSONObject(book.copy(cover = audio).json()).apply { remove("textCover") }
        assertEquals(book.copy(cover = ""), Novel.restore(raw.toString()))
        assertEquals(book, Novel.restore(book.json()))
    }

    @Test fun heicOnlyTextArtKeepsItsOriginalUrlAndDoesNotSelectTheAudioImage() {
        val original = "https://p3-reading-sign.fqnovelpic.com/other-bucket/book~large.heic?test=123"
        val row = row().put("thumb_url", original).put("expand_thumb_url", original)
        assertTrue(CoverUrls.normalize(original).isEmpty())
        assertEquals(original, novelCover(row, CoverUrls::normalize))
        assertEquals(original, ReadingSync.parseBook(row)!!.cover)
        row.put("detail_page_thumb_url", art)
        assertEquals(art, novelCover(row, CoverUrls::normalize))
    }

    @Test fun directoryReplacesOldAudioArtAndKeepsSeparateBooksFresh() = runBlocking {
        var calls = 0
        val catalog = NovelCatalog({ _, args ->
            calls++
            val data = JSONObject().put("book_info", row().put("book_id", args.getValue("book_id")))
                .put("item_data_list", JSONArray(chapters.map { JSONObject().put("item_id", it.id) }))
            JSONObject().put("code", 0).put("data", data)
        }, CoverUrls::normalize)
        assertEquals(art, catalog.directory(book.copy(cover = audio)).book.cover)
        catalog.directory(book.copy(id = "71234569"))
        catalog.directory(book)
        assertEquals(2, calls)
        catalog.directory(book.copy(count = 3))
        catalog.directory(book.copy(count = 3)) // A larger advertised count must not cause a fetch on every tap.
        catalog.directory(book, refresh = true)
        assertEquals(4, calls)
    }

    @Test fun firstSavedChapterAddsAPrivateThumbnailThatSurvivesRestart() = runBlocking {
        val root = temp.newFolder()
        val key = NovelCacheCrypto.generateKeyBytes()
        var requests = 0
        fun open() = NovelOfflineCache(root, key, { directory }, { _, _ -> chapter }, 0L) { url ->
            assertEquals(art, url)
            requests++
            bytes
        }
        val cache = open()
        val done = CompletableDeferred<NovelDownloadProgress>()
        cache.enqueueDownload(book.copy(cover = audio), null, 2) { done.complete(it) }
        val result = withTimeout(10000) { done.await() }
        assertEquals(2, result.doneCount)
        assertEquals(0, result.failedCount)
        val file = root.walkTopDown().single { it.name == "cover.vlt" }
        assertFalse(file.readText().contains("fixture thumbnail"))
        val reopened = open()
        assertArrayEquals(bytes, reopened.ensureCover(book, backfill = true) { error("must stay offline") })
        assertEquals(1, requests)
        assertEquals(2, reopened.cachedCount(book.id))
        assertEquals(chapters.map { it.id }.toSet(), reopened.chapterIdsForDisplay(book.id))
        assertTrue(reopened.removeBook(book.id))
        assertFalse(file.exists())
        assertTrue(reopened.chapterIdsForDisplay(book.id).isEmpty())
    }

    @Test fun wifiBackfillOnlyReadsMetadataAndRepairsACorruptThumbnail() = runBlocking {
        val root = temp.newFolder()
        var lookups = 0
        val cache = NovelOfflineCache(root, NovelCacheCrypto.generateKeyBytes(),
            { lookups++; directory }, { _, _ -> error("no chapters") }, fetchCover = { bytes })
        val missing = book.copy(cover = "")
        cache.saveDirectory(directory.copy(book = missing))
        cache.saveChapter(book.id, chapters.first().id, chapter)
        assertNull(cache.ensureCover(missing, backfill = true) { false })
        assertEquals(0, lookups)
        assertArrayEquals(bytes, cache.ensureCover(missing, backfill = true))
        assertEquals(1, lookups)
        val file = root.walkTopDown().single { it.name == "cover.vlt" }
        file.writeBytes(ByteArray(43))
        assertNull(cache.readCover(book.id))
        assertArrayEquals(bytes, cache.ensureCover(book))
        assertEquals(1, cache.cachedCount(book.id))
        assertEquals(chapter.paragraphs, cache.readChapter(book.id, chapters.first().id)?.paragraphs)
        cache.clearAll()
        assertNull(cache.readCover(book.id))
        assertEquals(0L, cache.totalBytes())
    }

    @Test fun failureDoesNotFailTheBookAndPreviewOnlyCreatesNoCover() = runBlocking {
        for (preview in listOf(false, true)) {
            var requests = 0
            val cache = NovelOfflineCache(temp.newFolder(), NovelCacheCrypto.generateKeyBytes(),
                { directory }, { _, _ -> chapter.copy(preview = preview) }, 0L) {
                requests++
                throw IOException("cover unavailable")
            }
            val done = CompletableDeferred<NovelDownloadProgress>()
            cache.enqueueDownload(book, null, 2) { done.complete(it) }
            val result = withTimeout(10000) { done.await() }
            assertEquals(if (preview) 0 else 2, result.doneCount)
            assertEquals(if (preview) 2 else 0, result.skippedPreviewCount)
            assertEquals(if (preview) 0 else 1, requests)
            assertEquals(0, result.failedCount)
            assertNull(cache.readCover(book.id))
        }
    }

    @Test fun concurrentRequestsShareOneDownloadAndClearWinsAgainstLateResults() = runBlocking {
        for (clear in listOf(false, true)) {
            val ready = CompletableDeferred<Unit>()
            val resume = CompletableDeferred<Unit>()
            var requests = 0
            val cache = NovelOfflineCache(temp.newFolder(), NovelCacheCrypto.generateKeyBytes(),
                { directory }, { _, _ -> chapter }, fetchCover = {
                    requests++
                    ready.complete(Unit)
                    resume.await()
                    bytes
                })
            cache.saveChapter(book.id, chapters.first().id, chapter)
            val first = async { cache.ensureCover(book) }
            withTimeout(5000) { ready.await() }
            val second = async { cache.ensureCover(book) }
            if (clear) cache.removeBook(book.id)
            resume.complete(Unit)
            assertArrayEquals(if (clear) null else bytes, first.await())
            assertArrayEquals(if (clear) null else bytes, second.await())
            assertEquals(1, requests)
            if (clear) assertEquals(0L, cache.totalBytes())
        }
    }

    @Test fun firstPaintUsesIndexButVerificationAndRepairStillCheckFiles() {
        val root = temp.newFolder()
        val key = NovelCacheCrypto.generateKeyBytes()
        fun open() = NovelOfflineCache(root, key, { directory }, { _, _ -> chapter })
        val initial = open()
        for (ch in chapters) initial.saveChapter(book.id, ch.id, chapter)
        val reopened = open()
        val first = chapters.first().id
        val last = chapters.last().id
        val name = NovelCacheCrypto.opaqueId(first) + ".vlt"
        val firstFile = root.walkTopDown().single { it.name == name }
        firstFile.writeBytes(byteArrayOf(1))
        assertEquals(2, reopened.indexedCount(book.id))
        assertNull(reopened.knownCount(book.id))
        assertEquals(1, reopened.cachedCount(book.id))
        assertEquals(1, reopened.indexedCount(book.id))
        val snapshot = reopened.chapterIdsForDisplay(book.id)
        assertEquals(setOf(last), snapshot)
        reopened.saveChapter(book.id, first, chapter)
        assertEquals(setOf(last), snapshot)
        assertEquals(setOf(first, last), reopened.chapterIdsForDisplay(book.id))
        assertTrue(firstFile.delete())
        assertEquals(setOf(last), reopened.cachedChapterIds(book.id))
        assertEquals(setOf(last), reopened.chapterIdsForDisplay(book.id))
        reopened.clearAll()
        assertTrue(reopened.chapterIdsForDisplay(book.id).isEmpty())
        assertEquals(0, reopened.indexedCount(book.id))
    }

    @Test fun aWrongBookOrOversizedImageCannotBeStored() = runBlocking {
        var attempts = 0
        val cache = NovelOfflineCache(temp.newFolder(), NovelCacheCrypto.generateKeyBytes(),
            { directory.copy(book = book.copy(id = "70000001")) }, { _, _ -> chapter },
            fetchCover = { attempts++; ByteArray(256 * 1024) })
        cache.saveChapter(book.id, chapters.first().id, chapter)
        assertNull(cache.ensureCover(book.copy(cover = ""), backfill = true))
        assertEquals(0, attempts)
        assertNull(cache.ensureCover(book))
        assertNull(cache.readCover(book.id))
        assertEquals(1, attempts)
        assertEquals(1, cache.cachedCount(book.id))
    }
}
