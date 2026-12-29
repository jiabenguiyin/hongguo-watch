package com.hongguo.watch.data.cache

import com.hongguo.watch.data.model.AudiobookChapter
import com.hongguo.watch.data.reader.NovelGaps
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.UUID

internal data class BookTask(
    val bookId: String,
    val title: String,
    val owner: String,
    val chapters: List<AudiobookChapter>,
    val tone: Long? = null,
    val voice: String = "",
    val cover: String = "",
    val author: String = "",
    val mobile: Boolean = false,
    val id: String = UUID.randomUUID().toString(),
    val status: DownloadStatus = DownloadStatus.QUEUED,
    val reason: String = "",
    val done: Int = 0,
    // 连续遇到不完整章节后，保留原目录，允许从下一个未尝试的章节继续。
    val nextChapterId: String? = null,
    // 重新选章只改变本次执行范围。进度分母始终使用原批次，重启也不会补下未勾选的章节。
    val selectedIds: Set<String>? = null,
) {
    val audio get() = tone != null
    val label get() = if (audio) "听书 · $title" else "小说 · $title"
    val canReselect get() = !audio && status.failed
    val canContinueLaterChapters get() = canReselect && nextChapterId != null
    fun needsChapterFor(owner: String, bookId: String, chapterId: String): Boolean =
        canReselect && this.owner == owner && this.bookId == bookId && chapters.any { it.id == chapterId }
    fun remainingSelection(): Set<String> {
        val start = if (!audio && nextChapterId != null) {
            chapters.indexOfFirst { it.id == nextChapterId }.coerceAtLeast(0)
        } else 0
        return chapters.asSequence().drop(start).map { it.id }
            .filter { selectedIds == null || it in selectedIds }.toCollection(linkedSetOf())
    }
    fun reasonFor(saved: Int): String = if (canReselect)
        NovelGaps.restoredReason(chapters.size - saved, reason, saved != done) else reason
    fun permits(network: DownloadNetwork) =
        network == DownloadNetwork.READY || (mobile && network == DownloadNetwork.MOBILE)
}

internal data class BookProgress(
    val done: Int, val chapter: Int, val bytes: Long = 0, val total: Long = 0,
    val nextChapterId: String? = null,
) {
    fun percent(count: Int): Int {
        val fraction = if (total > 0) bytes.toDouble() / total else 0.0
        return ((done + fraction) * 100 / count.coerceAtLeast(1)).toInt().coerceIn(0, 100)
    }
}

/** 只保存目录快照和选择，不保存正文、临时播放地址或登录凭据。完成章节以缓存索引为准。 */
internal class BookTaskStore(private val file: File) {
    fun read(): List<BookTask> {
        val backup = File(file.path + ".bak")
        val source = if (file.isFile) file else backup.takeIf { it.isFile } ?: return emptyList()
        val array = JSONArray(source.readText())
        return buildList {
            for (i in 0 until array.length()) {
                val o = array.getJSONObject(i)
                val id = UUID.fromString(o.getString("id")).toString()
                val book = o.getString("book")
                val rows = o.getJSONArray("chapters")
                val chapters = List(rows.length()) { j ->
                    val row = rows.getJSONArray(j)
                    AudiobookChapter(row.getString(0), row.getInt(1), row.optString(2), book, row.optString(3))
                }
                if (chapters.isEmpty()) continue
                val selection = o.optJSONArray("selectedIds")?.let { selected ->
                    buildSet { for (j in 0 until selected.length()) add(selected.getString(j)) }
                }
                add(BookTask(
                    book, o.getString("title"), o.getString("owner"), chapters,
                    if (o.has("tone")) o.getLong("tone") else null, o.optString("voice"),
                    o.optString("cover"), o.optString("author"), o.optBoolean("mobile"), id,
                    DownloadStatus.entries.firstOrNull { it.name == o.optString("status") } ?: DownloadStatus.PAUSED,
                    o.optString("reason"), o.optInt("done"),
                    o.optString("nextChapter").takeIf { next ->
                        !o.has("tone") && next.isNotBlank() && chapters.any { it.id == next }
                    },
                    selection,
                ))
            }
        }
    }

    fun write(tasks: List<BookTask>) {
        val rows = JSONArray()
        for (task in tasks) {
            val ids = JSONArray()
            for (c in task.chapters) {
                val row = JSONArray().put(c.id).put(c.index)
                if (task.audio) row.put(c.title).put(c.version)
                ids.put(row)
            }
            rows.put(JSONObject().put("id", task.id).put("book", task.bookId).put("title", task.title)
                .put("owner", task.owner).put("voice", task.voice).put("author", task.author)
                .put("cover", task.cover).put("mobile", task.mobile).put("status", task.status.name)
                .put("reason", task.reason).put("done", task.done).put("chapters", ids)
                .apply { task.nextChapterId?.let { put("nextChapter", it) } }
                .apply { task.selectedIds?.let { put("selectedIds", JSONArray(it.toList())) } }
                .apply { task.tone?.let { put("tone", it) } })
        }
        val tmp = File(file.path + ".tmp")
        val backup = File(file.path + ".bak")
        try {
            tmp.outputStream().use { it.write(rows.toString().toByteArray()); it.fd.sync() }
            if (!tmp.renameTo(file)) {
                if (!file.isFile || (backup.exists() && !backup.delete()) || !file.renameTo(backup)) throw IOException()
                if (!tmp.renameTo(file)) {
                    backup.renameTo(file)
                    throw IOException()
                }
            }
            backup.delete()
        } finally {
            tmp.delete()
        }
    }
}

internal class BookDownloadQueue(
    private val store: BookTaskStore,
    private val discard: (BookTask) -> Unit,
    private val recover: (BookTask) -> BookProgress? = { null },
    private val execute: suspend (BookTask, (BookProgress) -> Unit) -> String?,
) {
    private val mutex = Mutex()
    private var restored = false
    private val state = MutableStateFlow<List<BookTask>>(emptyList())
    val tasks = state.asStateFlow()
    private val live = MutableStateFlow<Map<String, BookProgress>>(emptyMap())
    val progress = live.asStateFlow()
    val network = MutableStateFlow(DownloadNetwork.OFFLINE)
    val saveFailed = MutableStateFlow(false)
    val running = MutableStateFlow<String?>(null)
    val hasWork = tasks.map { list -> list.any { it.status == DownloadStatus.QUEUED } }.distinctUntilChanged()

    /** UI surfaces use the same whole-batch denominator even after a restart or a partial retry. */
    fun activeNovel(owner: String, bookId: String): BookTask? {
        val id = running.value ?: return null
        val task = tasks.value.firstOrNull {
            it.id == id && it.status == DownloadStatus.QUEUED && !it.audio && it.owner == owner && it.bookId == bookId
        } ?: return null
        return task.copy(done = live.value[id]?.done ?: task.done)
    }

    private suspend fun edit(change: (List<BookTask>) -> List<BookTask>): Boolean =
        withContext(Dispatchers.IO + NonCancellable) {
            mutex.withLock {
                try {
                    if (!restored) {
                        val saved = store.read()
                        live.value = saved.mapNotNull { task ->
                            runCatching { recover(task) }.getOrNull()?.let { task.id to it }
                        }.toMap()
                        state.value = saved
                        restored = true
                    }
                    val before = state.value
                    val next = change(before)
                    if (next != before) {
                        store.write(next)
                        state.value = next
                        val ids = next.mapTo(hashSetOf()) { it.id }
                        live.update { it.filterKeys { id -> id in ids } }
                        before.filterNot { it.id in ids || it.id == running.value }
                            .forEach { runCatching { discard(it) } }
                    }
                    saveFailed.value = false
                    true
                } catch (e: Exception) {
                    saveFailed.value = true
                    false
                }
            }
        }

    suspend fun enqueue(task: BookTask): Int {
        var count = 0
        val ok = edit { all ->
            fun sameBook(other: BookTask) = other.bookId == task.bookId &&
                other.tone == task.tone && other.owner == task.owner
            val occupied = all.asSequence().filter { sameBook(it) && !it.canReselect }
                .flatMap { it.chapters }.mapTo(hashSetOf()) { it.id }
            val add = task.chapters.filter { it.id.isNotBlank() && occupied.add(it.id) }
            count = add.size
            if (add.isEmpty()) return@edit all
            if (task.audio || all.none { it.canReselect && sameBook(it) }) return@edit all + task.copy(chapters = add)
            val unassigned = add.mapTo(hashSetOf()) { it.id }
            val updated = all.map { old ->
                if (!old.canReselect || !sameBook(old)) return@map old
                val selected = old.chapters.asSequence().map { it.id }
                    .filter { unassigned.remove(it) }.toCollection(linkedSetOf())
                if (selected.isEmpty()) return@map old
                old.copy(status = DownloadStatus.QUEUED, reason = "", mobile = task.mobile,
                    selectedIds = selected.takeUnless { it.size == old.chapters.size }, nextChapterId = null)
            }
            if (unassigned.isEmpty()) updated else updated + task.copy(chapters = add.filter { it.id in unassigned })
        }
        return if (ok) count else -1
    }

    suspend fun change(ids: Set<String>, status: DownloadStatus?) = edit { all ->
        all.mapNotNull { t ->
            if (t.id !in ids) t else status?.let {
                t.copy(status = it, reason = "", done = live.value[t.id]?.done ?: t.done,
                    // 单次选章允许流量，不授权扩大到整本重试。
                    mobile = t.mobile && !(t.status.failed && t.selectedIds != null),
                    selectedIds = if (t.status.failed) null else t.selectedIds,
                    nextChapterId = if (t.status.failed) null else t.nextChapterId)
            }
        }
    }

    suspend fun continueLaterChapters(task: BookTask) = edit { all ->
        all.map {
            if (it == task && it.canContinueLaterChapters) it.copy(status = DownloadStatus.QUEUED, reason = "")
            else it
        }
    }

    /** A retry from the gap list must not expand to the rest of the book or grant mobile data. */
    suspend fun retryChapter(task: BookTask, chapterId: String): Boolean {
        var accepted = false
        val ok = edit { all ->
            all.map {
                if (it.id == task.id && it.needsChapterFor(task.owner, task.bookId, chapterId)) {
                    accepted = true
                    it.copy(status = DownloadStatus.QUEUED, reason = "", mobile = false,
                        selectedIds = setOf(chapterId), nextChapterId = null)
                } else it
            }
        }
        return ok && accepted
    }

    /** Reuse a complete online read only for a chapter the user already asked to download. */
    suspend fun fillMissingChapter(owner: String, bookId: String, chapterId: String, save: () -> Boolean): Boolean {
        var saved = false
        val updated = edit { all ->
            val task = all.firstOrNull { it.needsChapterFor(owner, bookId, chapterId) } ?: return@edit all
            // A live batch has its own index snapshot. Let its writer finish instead of racing it.
            if (all.any { it.id == running.value && !it.audio && it.bookId == bookId }) return@edit all
            if (!save()) return@edit all
            saved = true
            val count = recover(task)?.done ?: return@edit all
            // A failed task is not running. Its persisted count now supersedes the last progress event.
            live.update { it - task.id }
            if (count == task.chapters.size) return@edit all - task
            all.map {
                if (it.id != task.id) it else task.copy(done = count,
                    reason = "还有 ${task.chapters.size - count} 章未缓存")
            }
        }
        return saved && updated
    }

    suspend fun allowMobile(id: String) = edit { all ->
        all.map { if (it.id == id) it.copy(mobile = true) else it }
    }

    suspend fun removeBook(book: String, audio: Boolean, owner: String? = null) = edit { all ->
        all.filterNot { it.bookId == book && it.audio == audio && (owner == null || it.owner == owner) }
    }

    fun start(scope: CoroutineScope, connectivity: Flow<DownloadNetwork>, owners: Flow<String?>) =
        scope.launch(Dispatchers.IO) {
            edit { it }
            hasWork.collectLatest { active ->
                if (!active) { network.value = DownloadNetwork.OFFLINE; return@collectLatest }
                combine(tasks, connectivity, owners) { all, net, owner ->
                    network.value = net
                    val pending = all.filter { it.status == DownloadStatus.QUEUED }
                    val wrong = pending.filter { owner != null && it.owner != owner }.map { it.id }
                    if (wrong.isNotEmpty()) edit { list ->
                        list.map { if (it.id in wrong && it.status == DownloadStatus.QUEUED)
                            it.copy(status = DownloadStatus.PAUSED, reason = "账号已切换") else it }
                    }
                    pending.firstOrNull { it.owner == owner && it.permits(net) }
                }.distinctUntilChanged().collectLatest worker@ { task ->
                    if (task == null) return@worker
                    running.value = task.id
                    try {
                        val reason = try {
                            execute(task) { p ->
                                live.update { previous ->
                                    val last = previous[task.id]
                                    when {
                                        tasks.value.none { it.id == task.id } -> previous
                                        // 重新取流期间保留已知断点。拿到实际长度后再校正。
                                        p.total == 0L && last != null && last.total > 0L && last.done == p.done -> previous
                                        else -> previous + (task.id to p)
                                    }
                                }
                            }
                        } catch (e: CancellationException) {
                            currentCoroutineContext().ensureActive()
                            "任务中断，请重试"
                        } catch (_: Exception) { "下载失败，请重试" }
                        currentCoroutineContext().ensureActive()
                        val saved = edit { list ->
                            list.mapNotNull {
                                when {
                                    it.id != task.id || it.status != DownloadStatus.QUEUED -> it
                                    reason == null -> null
                                    else -> it.copy(status = DownloadStatus.TRANSFER_FAILED, reason = reason,
                                        done = live.value[it.id]?.done ?: it.done,
                                        nextChapterId = live.value[it.id]?.nextChapterId)
                                }
                            }
                        }
                        if (!saved) {
                            // 无法落盘时不能让这一项一直显示正在下载，保留旧快照供下次重试。
                            state.update { all -> all.map {
                                if (it.id == task.id && it.status == DownloadStatus.QUEUED)
                                    it.copy(status = DownloadStatus.TRANSFER_FAILED, reason = "任务保存失败")
                                else it
                            } }
                        }
                    } finally {
                        running.value = null
                        if (tasks.value.none { it.id == task.id }) runCatching { discard(task) }
                    }
                }
            }
        }
}
