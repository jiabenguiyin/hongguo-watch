package com.hongguo.watch.data.audio

import com.hongguo.watch.data.model.Audiobook
import com.hongguo.watch.data.model.AudiobookChapter
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class AudiobookVariantsTest {
    @get:Rule val temp = TemporaryFolder()
    private val book = Audiobook("234567", "测试有声书")
    private val chapter = AudiobookChapter("777777", 1, "第一章", book.id)
    private val dir by lazy { temp.newFolder("audio_cache") }
    private fun fileEntry(tone: Long, oldName: Boolean): JSONObject {
        val filename = book.id + "/" + chapter.id + (if (oldName) "" else "-$tone") + ".m4a"
        File(dir,filename).apply { parentFile!!.mkdirs(); writeBytes(ByteArray(2048) { tone.toByte() }) }
        return JSONObject().put("bookId",book.id).put("bookTitle",book.title)
            .put("chapterId",chapter.id).put("chapterIndex",1).put("toneId",tone)
            .put("bytes",2048).put("fileName",filename)
    }

    private fun cache(vararg rows: JSONObject): AudiobookCacheManager {
        File(dir,"index.json").writeText(JSONObject().put("v",1).put("items",JSONArray(rows.toList())).toString())
        return AudiobookCacheManager(dir, { _,_,_ -> error("unexpected network") })
    }

    @Test fun preUpgradeAudioDoesNotMatchAnotherTone() {
        val cache=cache(fileEntry(74,true))
        assertTrue(cache.findCachedFile(book.id,chapter.id,74)!!.isFile)
        assertNull(cache.findCachedFile(book.id,chapter.id,1))
        assertEquals(setOf(chapter.id),cache.cachedChapterIds(book.id,74))
        assertEquals(emptySet<String>(),cache.cachedChapterIds(book.id,1))
        assertEquals(0,cache.enqueueDownload(book,listOf(chapter),74))
    }

    @Test fun twoVoicesOneChapterWithIndependentFilesAndDeletion() {
        val cache=cache(fileEntry(0,true),fileEntry(74,false))
        val group=cache.listGroups().single()
        assertEquals(1,group.distinctCount)
        assertEquals(4096L,group.totalBytes)
        assertEquals(74,cache.findCachedFile(book.id,chapter.id,74)!!.readBytes().first().toInt())
        cache.removeChapter(book.id,chapter.id,0)
        assertNotNull(cache.findCachedFile(book.id,chapter.id,74))
        assertNull(cache.findCachedFile(book.id,chapter.id,0))
        assertEquals(2048L,cache.totalBytes())
    }

    @Test fun incompleteFilesDoNotCountAsPlayedOrDownloaded() {
        val cache=cache(fileEntry(74,true).put("bytes", 9999))
        assertNull(cache.findCachedFile(book.id,chapter.id,74))
        assertTrue(cache.listGroups().isEmpty())
    }

    private fun record(n:Int, position:Long) =
        AudiobookHistoryEntry(book, "chapter-$n", n,"章 $n",position,90000,74,updatedAtMs=1000L)

    @Test fun lateWriteCannotUndoUserChapterChoiceOrRewind() {
        val store=AudiobookHistoryStore(File(temp.root,"progress.json"))
        val old=store.stage(record(1,75000))
        val mid=store.stage(record(2,70000))
        val fresh=store.stage(record(2,3000))
        fresh()
        mid()
        old()
        assertEquals(2,store.get(book.id)?.chapterIndex)
        assertEquals(3000L,store.get(book.id)?.positionMs)
        val delayed=store.stage(record(3,55))
        store.remove(book.id)
        delayed()
        assertNull(store.get(book.id))
    }

    @Test fun selectedChaptersUseChosenToneAndSkipDuplicatesAndExistingFiles() {
        val server = okhttp3.mockwebserver.MockWebServer()
        server.start()
        try {
            repeat(130) {
                server.enqueue(okhttp3.mockwebserver.MockResponse().setResponseCode(206)
                    .setHeader("Content-Range", "bytes 0-2047/2048").setBody("x".repeat(2048)))
            }
            val ids = mutableListOf<String>()
            val cache = AudiobookCacheManager(dir, { _, id, tone ->
                ids.add(id)
                com.hongguo.watch.data.model.AudiobookStream(server.url("/audio").toString(), toneId = tone)
            })
            val rows = listOf(chapter, chapter.copy(id = "888888", index = 3), chapter)
            val latch = java.util.concurrent.CountDownLatch(1)
            assertEquals(2, cache.enqueueDownload(book, rows, 74) { _, _ -> latch.countDown() })
            assertTrue(latch.await(8, java.util.concurrent.TimeUnit.SECONDS))
            assertEquals(listOf("777777", "888888"), ids)
            assertEquals(ids.toSet(), cache.cachedChapterIds(book.id, 74))
            assertTrue(cache.cachedChapterIds(book.id, 0).isEmpty())
            assertEquals(0, cache.enqueueDownload(book, rows, 74))

            val remaining = (4..58).map { chapter.copy(id = (900000 + it).toString(), index = it) }
            val allDone = java.util.concurrent.CountDownLatch(1)
            assertEquals(55, cache.enqueueDownload(book, rows + remaining, 74) { _, _ -> allDone.countDown() })
            assertTrue(allDone.await(20, java.util.concurrent.TimeUnit.SECONDS))
            assertEquals(57, cache.cachedChapterIds(book.id, 74).size)
            assertEquals(57, ids.size)
            assertEquals(0, cache.enqueueDownload(book, rows + remaining, 74))
        } finally {
            server.shutdown()
        }
    }

    @Test fun newManagerResumesAtLastStoredAudioByte() = kotlinx.coroutines.runBlocking {
        val bytes = ByteArray(1_300_000) { (it % 251).toByte() }
        val server = okhttp3.mockwebserver.MockWebServer()
        server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
            override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): okhttp3.mockwebserver.MockResponse {
                val (from, to) = request.getHeader("Range")!!.removePrefix("bytes=").split("-").map { it.toInt() }
                val end = minOf(to, bytes.lastIndex)
                return okhttp3.mockwebserver.MockResponse().setResponseCode(206)
                    .setHeader("Content-Range", "bytes $from-$end/${bytes.size}")
                    .setBody(okio.Buffer().write(bytes, from, end - from + 1))
            }
        }
        server.start()
        try {
            val root = dir
            val id = java.util.UUID.randomUUID().toString()
            fun manager() = AudiobookCacheManager(root, { _, _, tone ->
                com.hongguo.watch.data.model.AudiobookStream(server.url("/audio").toString(), toneId = tone)
            })
            val first = manager()
            kotlinx.coroutines.coroutineScope {
                first.enqueueDownload(book, listOf(chapter), 9, workerScope = this, batch = id,
                    onBytes = { _, _, written, _ -> if (written >= 524288) first.cancelDownload() })
            }
            val part = File(root, "audio-$id.part")
            assertEquals(524288L, part.length())
            assertNull(first.findCachedFile(book.id, chapter.id, 9))
            val restored = manager()
            val offsets = mutableListOf<Long>()
            kotlinx.coroutines.coroutineScope {
                restored.enqueueDownload(book, listOf(chapter), 9, workerScope = this, batch = id,
                    onBytes = { _, _, written, total -> if (total > 0) offsets.add(written) })
            }
            assertEquals(524288L, offsets.first())
            assertArrayEquals(bytes, restored.findCachedFile(book.id, chapter.id, 9)!!.readBytes())
            assertFalse(part.exists())
        } finally { server.shutdown() }
    }
}
