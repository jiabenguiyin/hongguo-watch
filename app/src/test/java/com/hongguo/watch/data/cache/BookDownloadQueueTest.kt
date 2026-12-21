package com.hongguo.watch.data.cache

import com.hongguo.watch.data.model.AudiobookChapter
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class BookDownloadQueueTest {
    @get:Rule val temp = TemporaryFolder()
    private val media = MutableStateFlow(DownloadNetwork.READY)
    private val owners = MutableStateFlow<String?>("guest")
    private fun task(tone: Long? = null) = BookTask(
        "1234567", "测试书", "guest",
        (1..3).map { AudiobookChapter("123456$it", it, if (tone == null) "" else "第${it}章", "1234567") },
        tone = tone, voice = if (tone == null) "" else "原声",
    )

    @Test fun processRestartOnlyResumesQueuedTasks() = runBlocking {
        val file = File(temp.root, "queue.json")
        val novel = task()
        val audio = task(45)
        val first = BookDownloadQueue(BookTaskStore(file), {}) { _, report ->
            report(BookProgress(1, 2))
            awaitCancellation()
        }
        assertEquals(3, first.enqueue(novel))
        assertEquals(0, first.enqueue(novel))
        assertEquals(3, first.enqueue(audio))
        first.change(setOf(audio.id), DownloadStatus.PAUSED)
        val worker = first.start(this, media, owners)
        withTimeout(4000) { first.progress.first { it[novel.id]?.done == 1 } }
        worker.cancelAndJoin()
        assertEquals(listOf(novel, audio.copy(status = DownloadStatus.PAUSED)), BookTaskStore(file).read())
        val ran = mutableListOf<String>()
        val second = BookDownloadQueue(BookTaskStore(file), {}) { entry, _ -> ran.add(entry.id); null }
        val restart = second.start(this, media, owners)
        try {
            withTimeout(4000) { second.tasks.first { it.size == 1 && it.single().id == audio.id } }
            assertEquals(listOf(novel.id), ran)
            second.change(setOf(audio.id), DownloadStatus.QUEUED)
            withTimeout(4000) { second.tasks.first { it.isEmpty() } }
            assertEquals(listOf(novel.id, audio.id), ran)
            assertTrue(BookTaskStore(file).read().isEmpty())
        } finally { restart.cancelAndJoin() }
    }

    @Test fun networkChangeCancelsWorkAndReconnectionRequeuesIt() = runBlocking {
        val store = BookTaskStore(File(temp.root, "queued"))
        val entry = task(7)
        val queue = BookDownloadQueue(store, {}) { _, _ -> awaitCancellation() }
        media.value = DownloadNetwork.MOBILE
        queue.enqueue(entry)
        val parent = queue.start(this, media, owners)
        try {
            withTimeout(5000) {
                queue.network.first { it == DownloadNetwork.MOBILE }
                assertNull(queue.running.value)
                media.value = DownloadNetwork.READY
                queue.running.first { it == entry.id }
                media.value = DownloadNetwork.OFFLINE
                queue.running.first { it == null }
                assertEquals(DownloadStatus.QUEUED, store.read().single().status)
                media.value = DownloadNetwork.READY
                queue.running.first { it == entry.id }
                queue.change(setOf(entry.id), DownloadStatus.PAUSED)
                queue.running.first { it == null }
                assertEquals(DownloadStatus.PAUSED, store.read().single().status)
                queue.change(setOf(entry.id), null)
                assertTrue(store.read().isEmpty())
            }
        } finally { parent.cancelAndJoin() }
    }

    @Test fun failureIsNotSuccessAndAccountChangesPreventWrongResume() = runBlocking {
        val store = BookTaskStore(File(temp.root, "failed"))
        val entry = task()
        val q = BookDownloadQueue(store, {}) { _, _ -> "存储空间不足" }
        q.enqueue(entry)
        val worker = q.start(this, media, owners)
        try {
            withTimeout(4000) {
                q.tasks.first { it.singleOrNull()?.status?.failed == true }
                assertEquals("存储空间不足", store.read().single().reason)
                owners.value = "new"
                q.change(setOf(entry.id), DownloadStatus.QUEUED)
                q.tasks.first { it.singleOrNull()?.status == DownloadStatus.PAUSED }
                assertEquals("账号已切换", store.read().single().reason)
            }
        } finally { worker.cancelAndJoin() }
    }

    @Test fun mobileApprovalIsScopedAndCannotOverrideWifiOnly() = runBlocking {
        val store = BookTaskStore(File(temp.root, "wifi"))
        val q = BookDownloadQueue(store, {}) { _, _ -> null }
        val t = task(23)
        q.enqueue(t)
        q.enqueue(task(77))
        q.allowMobile(t.id)
        val saved = store.read()
        assertTrue(saved.first().permits(DownloadNetwork.MOBILE))
        assertFalse(saved.first().permits(DownloadNetwork.WAIT_WIFI))
        assertFalse(saved.last().permits(DownloadNetwork.MOBILE))
    }
}
