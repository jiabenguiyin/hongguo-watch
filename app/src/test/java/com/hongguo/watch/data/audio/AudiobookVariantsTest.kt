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
}
