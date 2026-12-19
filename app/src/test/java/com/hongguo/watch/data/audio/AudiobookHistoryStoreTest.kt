package com.hongguo.watch.data.audio

import com.hongguo.watch.data.model.Audiobook
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class AudiobookHistoryStoreTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun savesOrdersUpdatesAndRemovesListeningHistory() {
        val store = AudiobookHistoryStore(File(tempFolder.root, "audio_hist.json"))
        val bookA = Audiobook(id = "7539783895919627289", title = "凡人修仙", chapterCount = 328, isHumanNarrated = true)
        val bookB = Audiobook(id = "7197652975471299623", title = "村里傻子", chapterCount = 1832, isHumanNarrated = false)

        store.save(
            AudiobookHistoryEntry(
                book = bookA,
                chapterId = "7540278956713315352",
                chapterIndex = 1,
                chapterTitle = "01山边小村",
                positionMs = 45_000L,
                durationMs = 480_000L,
                toneId = 0L,
                toneLabel = "主播：文总",
                speed = 1.25f,
                updatedAtMs = 1000L,
            ),
        )
        store.save(
            AudiobookHistoryEntry(
                book = bookB,
                chapterId = "7197655237467996731",
                chapterIndex = 5,
                chapterTitle = "第5章",
                positionMs = 120_000L,
                durationMs = 360_000L,
                toneId = 74L,
                toneLabel = "成熟大叔音升级版",
                speed = 1.5f,
                updatedAtMs = 2000L,
            ),
        )

        val listed = store.list()
        assertEquals(listOf(bookB.id, bookA.id), listed.map { it.book.id })
        val fetched = store.get(bookA.id)!!
        assertEquals(45_000L, fetched.positionMs)
        assertEquals(1.25f, fetched.speed, 0.001f)

        // Update bookA with newer timestamp -> moves to front
        store.save(fetched.copy(chapterIndex = 2, positionMs = 10_000L, updatedAtMs = 3000L))
        assertEquals(listOf(bookA.id, bookB.id), store.list().map { it.book.id })
        assertEquals(2, store.get(bookA.id)?.chapterIndex)

        store.remove(bookA.id)
        assertNull(store.get(bookA.id))
        assertEquals(1, store.list().size)
    }
}
