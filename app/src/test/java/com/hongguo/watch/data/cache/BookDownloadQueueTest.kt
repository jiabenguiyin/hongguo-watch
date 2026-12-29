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
        val active = requireNotNull(first.activeNovel("guest", novel.bookId))
        assertEquals(3, active.chapters.size)
        assertEquals(1, active.done)
        assertNull(first.activeNovel("someone-else", novel.bookId))
        assertNull(first.activeNovel("guest", "9876543"))
        worker.cancelAndJoin()
        assertNull(first.activeNovel("guest", novel.bookId))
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

    @Test fun newSelectionRetriesOnlyMissingChaptersInTheSameBatch() = runBlocking {
        val file = File(temp.root, "reselect")
        val saved = setOf("1234561")
        val first = task().copy(
            status = DownloadStatus.TRANSFER_FAILED, done = 1, mobile = true,
            reason = "当前账号仅返回试读内容，已停止缓存",
        )
        val audio = task(7).copy(status = DownloadStatus.TRANSFER_FAILED)
        val other = task().copy(owner = "another", status = DownloadStatus.TRANSFER_FAILED)
        val store = BookTaskStore(file)
        store.write(listOf(first, audio, other))
        val q = BookDownloadQueue(store, {}, recover = { t ->
            BookProgress(t.chapters.count { it.id in saved }, 0)
        }) { _, _ -> error("没有启动下载") }
        val chosen = task().let { it.copy(chapters = it.chapters.takeLast(1)) }
        assertEquals(1, q.enqueue(chosen))
        assertEquals(0, q.enqueue(chosen))
        val current = store.read()
        assertEquals(3, current.size)
        val work = current.single { it.status == DownloadStatus.QUEUED }
        assertEquals(first.id, work.id)
        assertEquals(first.chapters, work.chapters)
        assertEquals(setOf("1234563"), work.remainingSelection())
        assertEquals(1, work.done)
        assertFalse(work.mobile)
        assertEquals("部分章节内容不完整", first.reasonFor(first.done))
        assertTrue(audio in current)
        assertTrue(other in current)
        assertEquals(0, q.enqueue(task(7)))
        val restored = BookDownloadQueue(store, {}) { entry, report ->
            assertEquals(setOf("1234563"), entry.remainingSelection())
            report(BookProgress(2, 2))
            "还有 1 章未缓存"
        }
        val worker = restored.start(this, media, owners)
        try {
            val updated = withTimeout(4000) {
                restored.tasks.first { list -> list.any { it.id == first.id && it.status.failed && it.done == 2 } }
            }.single { it.id == first.id }
            assertEquals(3, updated.chapters.size)
            assertEquals(2, updated.done)
        } finally { worker.cancelAndJoin() }
    }

    @Test fun continueAfterPartialSurvivesProcessDeathAndFullRetryRestoresTheOriginalSelection() = runBlocking {
        val store = BookTaskStore(File(temp.root, "resume"))
        val rows = (1..871).map { AudiobookChapter((8100000 + it).toString(), it, "", "1234567") }
        val initial = task().copy(chapters = rows)
        val q = BookDownloadQueue(store, {}) { _, progress ->
            progress(BookProgress(0, 1, nextChapterId = rows[3].id))
            "连续 3 章内容不完整"
        }
        q.enqueue(initial)
        val worker = q.start(this, media, owners)
        val failed = try {
            withTimeout(6000) { q.tasks.first { it.singleOrNull()?.canContinueLaterChapters == true }.single() }
        } finally { worker.cancelAndJoin() }
        assertEquals(0, failed.done)
        assertTrue(q.continueLaterChapters(failed))
        val queued = store.read().single()
        assertEquals(DownloadStatus.QUEUED, queued.status)
        assertEquals(rows.drop(3).map { it.id }, queued.remainingSelection().toList())
        q.change(setOf(initial.id), DownloadStatus.PAUSED)
        q.continueLaterChapters(failed)
        assertEquals(DownloadStatus.PAUSED, store.read().single().status)
        q.change(setOf(initial.id), DownloadStatus.QUEUED)
        val restored = BookDownloadQueue(store, {}) { item, progress ->
            assertEquals(868, item.remainingSelection().size)
            progress(BookProgress(868, 1))
            "还有 3 章未缓存"
        }
        val second = restored.start(this, media, owners)
        try {
            withTimeout(6000) { restored.tasks.first { it.singleOrNull()?.done == 868 } }
        } finally { second.cancelAndJoin() }
        assertNull(store.read().single().nextChapterId)
        restored.change(setOf(initial.id), DownloadStatus.QUEUED)
        assertEquals(871, store.read().single().remainingSelection().size)
    }

    @Test fun mobileApprovalForSelectedChaptersIsNotCarriedToFullRetry() = runBlocking {
        val store = BookTaskStore(File(temp.root, "mobile-reselect"))
        val batch = task().copy(status = DownloadStatus.TRANSFER_FAILED)
        store.write(listOf(batch))
        val q = BookDownloadQueue(store, {}) { _, _ -> null }
        q.enqueue(task().copy(chapters = batch.chapters.take(1), mobile = true))
        val selected = store.read().single()
        assertTrue(selected.mobile)
        assertEquals(1, selected.remainingSelection().size)
        store.write(listOf(selected.copy(status = DownloadStatus.TRANSFER_FAILED)))
        val restored = BookDownloadQueue(store, {}) { _, _ -> null }
        restored.change(setOf(batch.id), DownloadStatus.QUEUED)
        val retry = store.read().single()
        assertFalse(retry.mobile)
        assertEquals(3, retry.remainingSelection().size)
    }

    @Test fun onlineReadOnlyFillsExplicitlyRequestedChaptersOfTheSameFailedNovel() = runBlocking {
        val entry = task().copy(status = DownloadStatus.TRANSFER_FAILED, reason = "部分章节内容不完整")
        val audio = task(7).copy(status = DownloadStatus.TRANSFER_FAILED)
        val bookFile = BookTaskStore(File(temp.root, "online-read"))
        bookFile.write(listOf(entry, audio))
        val stored = mutableSetOf<String>()
        val queue = BookDownloadQueue(bookFile, {}, recover = { t ->
            BookProgress(if (t.audio) 0 else t.chapters.count { it.id in stored }, 0)
        }) { _, _ -> error("阅读补章不应另起下载任务") }
        val first = entry.chapters.first().id
        assertFalse(queue.fillMissingChapter("other", entry.bookId, first) { error("账号不同") })
        assertFalse(queue.fillMissingChapter(entry.owner, "9999999", first) { error("书籍不同") })
        assertFalse(queue.fillMissingChapter(entry.owner, entry.bookId, "9999999") { error("未选章节") })
        assertFalse(queue.fillMissingChapter(entry.owner, entry.bookId, first) { false })
        assertEquals(0, bookFile.read().first().done)
        for ((index, chapter) in entry.chapters.withIndex()) {
            assertTrue(queue.fillMissingChapter(entry.owner, entry.bookId, chapter.id) { stored.add(chapter.id) })
            if (index < 2) assertEquals(index + 1, bookFile.read().first().done)
        }
        assertEquals(listOf(audio), bookFile.read())
        assertFalse(queue.fillMissingChapter(entry.owner, entry.bookId, first) { error("不能写入听书任务") })
    }

    @Test fun readDoesNotStartDownloadsForAPausedOrQueuedNovel() = runBlocking {
        for (status in listOf(DownloadStatus.PAUSED, DownloadStatus.QUEUED)) {
            val entry = task().copy(status = status)
            val store = BookTaskStore(File(temp.root, "pending-$status"))
            store.write(listOf(entry))
            val q = BookDownloadQueue(store, {}) { _, _ -> null }
            assertFalse(q.fillMissingChapter(entry.owner, entry.bookId, entry.chapters.first().id) { error("不应写入") })
            assertEquals(listOf(entry), store.read())
        }
    }

    @Test fun reselectDoesNotTakePausedChaptersOrDuplicateAnActiveTask() = runBlocking {
        val store = BookTaskStore(File(temp.root, "paused"))
        val paused = task().let { it.copy(status = DownloadStatus.PAUSED, chapters = it.chapters.take(2)) }
        store.write(listOf(paused))
        val queue = BookDownloadQueue(store, {}) { _, _ -> null }
        assertEquals(1, queue.enqueue(task()))
        assertEquals(0, queue.enqueue(task()))
        val tasks = store.read()
        assertEquals(paused, tasks.first())
        assertEquals(listOf(task().chapters.last()), tasks.last().chapters)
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

    @Test fun retryFromMissingListIsOneChapterAndSurvivesRestart() = runBlocking {
        val store = BookTaskStore(File(temp.root, "missing-one"))
        val failed = task().copy(status = DownloadStatus.TRANSFER_FAILED, done = 1, mobile = true)
        store.write(listOf(failed))
        val queue = BookDownloadQueue(store, {}) { _, _ -> null }
        val id = failed.chapters.last().id
        assertFalse(queue.retryChapter(failed.copy(owner="different"), id))
        assertFalse(queue.retryChapter(failed, "7777777"))
        assertTrue(queue.retryChapter(failed, id))
        assertFalse(queue.retryChapter(failed, id))
        val pending = store.read().single()
        assertEquals(3, pending.chapters.size)
        assertEquals(1, pending.done)
        assertEquals(setOf(id), pending.remainingSelection())
        assertFalse(pending.mobile)
        assertEquals(DownloadStatus.QUEUED, pending.status)
        assertFalse(pending.permits(DownloadNetwork.MOBILE))
        assertTrue(pending.permits(DownloadNetwork.READY))
    }
}
