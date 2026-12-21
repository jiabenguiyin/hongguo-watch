package com.hongguo.watch.data.audio

import com.hongguo.watch.data.cache.CacheStoragePolicy
import com.hongguo.watch.data.model.Audiobook
import com.hongguo.watch.data.model.AudiobookChapter
import com.hongguo.watch.data.model.AudiobookStream
import com.hongguo.watch.upstream.RemoteVideo
import com.hongguo.watch.upstream.StreamInfo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.RandomAccessFile
import java.io.FileOutputStream
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit

data class CachedAudioChapter(
    val bookId: String,
    val bookTitle: String,
    val cover: String,
    val author: String,
    val chapterId: String,
    val chapterIndex: Int,
    val chapterTitle: String,
    val toneId: Long,
    val fileName: String,
    val bytes: Long,
    val durationMs: Long,
    val savedAtMs: Long,
)

data class CachedAudiobookGroup(
    val book: Audiobook,
    val chapters: List<CachedAudioChapter>,
    val totalBytes: Long,
) {
    val distinctCount: Int get() = chapters.distinctBy { it.chapterId }.size
}

data class AudioDownloadProgress(
    val active: Boolean = false,
    val bookId: String = "",
    val bookTitle: String = "",
    val doneCount: Int = 0,
    val totalCount: Int = 0,
    val failedCount: Int = 0,
)

/**
 * 听书离线缓存管理器。
 *
 * 与视频/弹幕共用 [com.hongguo.watch.data.cache.CacheStorageManager] 的根目录（自动支持外置 SD/TF 卡），
 * 通过 [RemoteVideo] 在下载阶段完成实时解密并落盘为标准 `.m4a`，断网直接秒播。
 */
class AudiobookCacheManager(
    initialRootDir: File,
    private val fetchStream: suspend (bookId: String, chapterId: String, toneId: Long) -> AudiobookStream,
    private val httpClient: OkHttpClient = com.hongguo.watch.data.SharedHttpClients.newBuilder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .followRedirects(true)
        .build(),
) {
    private val lock = Any()
    @Volatile
    private var rootDir: File = initialRootDir.also { it.mkdirs() }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile private var downloadJob: Job? = null
    private val generation = java.util.concurrent.atomic.AtomicLong()

    private val _progress = MutableStateFlow(AudioDownloadProgress())
    val progress: StateFlow<AudioDownloadProgress> = _progress.asStateFlow()

    private val _revision = MutableStateFlow(0L)
    val revision: StateFlow<Long> = _revision.asStateFlow()

    fun switchRootDirectory(newRootDir: File) = synchronized(lock) {
        if (newRootDir != rootDir) cancelDownload()
        newRootDir.mkdirs()
        rootDir = newRootDir
        _revision.value = _revision.value + 1
    }

    fun rootDirectory(): File = rootDir

    fun isDownloading(): Boolean = downloadJob?.isActive == true

    fun cancelDownload() {
        generation.incrementAndGet()
        downloadJob?.cancel()
        downloadJob = null
        _progress.value = AudioDownloadProgress()
    }

    private fun CachedAudioChapter.usable(): Boolean {
        val file = File(rootDir, fileName)
        return file.isFile && file.length().let { it > 1024L && (bytes == 0L || it == bytes) }
    }

    fun findCachedFile(bookId: String, chapterId: String, toneId: Long): File? = synchronized(lock) {
        val entry = readIndexLocked().firstOrNull {
            it.bookId == bookId && it.chapterId == chapterId && it.toneId == toneId && it.usable()
        } ?: return null
        File(rootDir, entry.fileName)
    }

    fun cachedChapterIds(bookId: String, toneId: Long): Set<String> = synchronized(lock) {
        readIndexLocked()
            .asSequence()
            .filter { it.bookId == bookId && it.toneId == toneId && it.usable() }
            .map { it.chapterId }
            .toSet()
    }

    fun listGroups(): List<CachedAudiobookGroup> = synchronized(lock) {
        val valid = readIndexLocked().filter { it.usable() }
        valid.groupBy { it.bookId }
            .values
            .map { entries ->
                val sorted = entries.sortedBy { it.chapterIndex }
                val first = sorted.first()
                CachedAudiobookGroup(
                    book = Audiobook(
                        id = first.bookId,
                        title = first.bookTitle,
                        cover = first.cover,
                        author = first.author,
                        chapterCount = sorted.maxOf { it.chapterIndex },
                    ),
                    chapters = sorted,
                    totalBytes = sorted.sumOf { it.bytes },
                )
            }
            .sortedByDescending { group -> group.chapters.maxOfOrNull { it.savedAtMs } ?: 0L }
    }

    fun removeBook(bookId: String) = synchronized(lock) {
        if (progress.value.bookId == bookId) cancelDownload()
        val entries = readIndexLocked()
        val keep = mutableListOf<CachedAudioChapter>()
        for (e in entries) {
            if (e.bookId == bookId) {
                runCatching { File(rootDir, e.fileName).delete() }
            } else {
                keep += e
            }
        }
        runCatching { File(rootDir, safeSegment(bookId)).deleteRecursively() }
        writeIndexLocked(keep)
        _revision.value = _revision.value + 1
    }

    fun removeChapter(bookId: String, chapterId: String, toneId: Long? = null) = synchronized(lock) {
        val entries = readIndexLocked()
        val keep = mutableListOf<CachedAudioChapter>()
        for (e in entries) {
            if (e.bookId == bookId && e.chapterId == chapterId && (toneId == null || e.toneId == toneId)) {
                runCatching { File(rootDir, e.fileName).delete() }
            } else {
                keep += e
            }
        }
        writeIndexLocked(keep)
        _revision.value = _revision.value + 1
    }

    fun totalBytes(): Long = synchronized(lock) {
        readIndexLocked().sumOf { e ->
            val f = File(rootDir, e.fileName)
            if (f.isFile) f.length() else 0L
        }
    }

    /** 批量离线下载指定章节列表（跳过已缓存章，边解密边落盘 `.m4a`）。 */
    fun enqueueDownload(
        book: Audiobook,
        chapters: List<AudiobookChapter>,
        toneId: Long,
        networkStop: suspend () -> String? = { null },
        onStopped: (String) -> Unit = {},
        workerScope: CoroutineScope = scope,
        batch: String? = null,
        onBytes: (Int, Int, Long, Long) -> Unit = { _, _, _, _ -> },
        onComplete: ((done: Int, failed: Int) -> Unit)? = null,
    ): Int {
        val already = cachedChapterIds(book.id, toneId)
        val pending = chapters.filter { it.id !in already }.distinctBy { it.id }
        if (pending.isEmpty()) return 0
        val token = generation.incrementAndGet()
        downloadJob?.cancel()
        _progress.value = AudioDownloadProgress(
            active = true,
            bookId = book.id,
            bookTitle = book.title,
            doneCount = 0,
            totalCount = pending.size,
            failedCount = 0,
        )
        downloadJob = workerScope.launch {
            var done = 0
            var failed = 0
            var consecutiveFailures = 0
            try {
                for (chapter in pending) {
                    if (!isActive) break
                    val reason = networkStop()
                    if (reason != null || rootDir.usableSpace < com.hongguo.watch.data.cache.VideoCacheBudget.HEADROOM_MIN_BYTES) {
                        onStopped(reason ?: "存储空间不足")
                        break
                    }
                    val ok = try {
                        onBytes(done, chapter.index, 0, 0)
                        downloadSingleChapter(book, chapter, toneId, token, batch) { bytes, size ->
                            onBytes(done, chapter.index, bytes, size)
                        }
                        true
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: InsufficientSpace) {
                        onStopped("存储空间不足")
                        break
                    } catch (_: Exception) { false }
                    if (token != generation.get()) break
                    if (ok) {
                        done++
                        consecutiveFailures = 0
                    } else {
                        failed++
                        if (++consecutiveFailures >= 3) break
                    }
                    _progress.value = AudioDownloadProgress(
                        active = true,
                        bookId = book.id,
                        bookTitle = book.title,
                        doneCount = done,
                        totalCount = pending.size,
                        failedCount = failed,
                    )
                }
            } catch (c: CancellationException) {
                throw c
            } finally {
                if (token == generation.get()) {
                    _progress.value = AudioDownloadProgress()
                    _revision.update { it + 1 }
                    onComplete?.invoke(done, pending.size - done)
                }
            }
        }
        return pending.size
    }

    private class InsufficientSpace : java.io.IOException()

    private suspend fun downloadSingleChapter(
        book: Audiobook,
        chapter: AudiobookChapter,
        toneId: Long,
        token: Long,
        batch: String?,
        progress: (Long, Long) -> Unit,
    ) {
        val stream = fetchStream(book.id, chapter.id, toneId)
        currentCoroutineContext().ensureActive()
        check(stream.toneId == toneId) { "当前音色暂不可用" }
        val root = rootDir
        val bookDir = File(root, safeSegment(book.id)).also { it.mkdirs() }
        val relPath = "${safeSegment(book.id)}/${safeSegment(chapter.id)}-${stream.toneId}.m4a"
        val target = File(root, relPath)
        val part = if (batch == null) File.createTempFile("audio-", ".part", bookDir)
            else partialFile(batch)
        val meta = File(part.path + ".meta")
        val rv = RemoteVideo(
            httpClient,
            StreamInfo(url = stream.url, key = stream.decryptionKey, quality = "${stream.quality}k"),
        )
        try {
            rv.prepare()
            val total = rv.total
            if (total <= 0L) error("音频长度为 0")
            // 刷新临时地址后，仅在章节、音色、版本、长度和断点两端的内容都一致时追加。
            val stamp = JSONArray().put(book.id).put(chapter.id).put(toneId).put(chapter.version)
                .put(stream.quality).put(total).toString()
            var pos = if (batch != null && meta.isFile && meta.readText() == stamp &&
                part.length() in 1..total && matchesRemote(part, rv)
            ) part.length() else 0L
            if (total - pos > root.usableSpace - com.hongguo.watch.data.cache.VideoCacheBudget.HEADROOM_MIN_BYTES) {
                throw InsufficientSpace()
            }
            if (batch != null && pos == 0L) {
                FileOutputStream(part).close()
                meta.writeText(stamp)
            }
            progress(pos, total)
            FileOutputStream(part, pos > 0L).use { out ->
                val buf = ByteArray(64 * 1024)
                while (pos < total) {
                    currentCoroutineContext().ensureActive()
                    val toRead = minOf(512 * 1024L, total - pos).toInt()
                    rv.openRead(pos, toRead).use { input ->
                        var copied = 0
                        while (copied < toRead) {
                            currentCoroutineContext().ensureActive()
                            val n = input.read(buf, 0, minOf(buf.size, toRead - copied))
                            if (n <= 0) break
                            out.write(buf, 0, n)
                            copied += n
                        }
                        if (copied <= 0) error("音频流提前结束")
                        pos += copied
                        progress(pos, total)
                    }
                }
                out.fd.sync()
            }
            currentCoroutineContext().ensureActive()
            val entry = CachedAudioChapter(
                bookId = book.id,
                bookTitle = book.title,
                cover = book.cover,
                author = book.author,
                chapterId = chapter.id,
                chapterIndex = chapter.index,
                chapterTitle = chapter.title,
                toneId = stream.toneId,
                fileName = relPath,
                bytes = part.length(),
                durationMs = (stream.durationSec * 1000.0).toLong().coerceAtLeast(0L),
                savedAtMs = System.currentTimeMillis(),
            )
            synchronized(lock) {
                if (token != generation.get() || root != rootDir) throw CancellationException()
                val (replaced, keep) = readIndexLocked().partition {
                    it.bookId == book.id && it.chapterId == chapter.id && it.toneId == stream.toneId
                }
                CacheStoragePolicy.safeReplaceFile(part, target)
                meta.delete()
                val updated = keep + entry
                writeIndexLocked(updated)
                replaced.filter { it.fileName != relPath }.forEach { File(root, it.fileName).delete() }
            }
            _revision.value = _revision.value + 1
        } catch (e: Exception) {
            if (batch == null) runCatching { part.delete() }
            throw e
        } finally {
            rv.close()
        }
    }

    private fun partialFile(batch: String): File =
        File(rootDir, "audio-${java.util.UUID.fromString(batch)}.part")

    internal fun partialProgress(batch: String, bookId: String, tone: Long, ids: Set<String>): Triple<String, Long, Long>? {
        val part = partialFile(batch)
        val meta = File(part.path + ".meta")
        if (!part.isFile || !meta.isFile) return null
        return runCatching {
            val info = JSONArray(meta.readText())
            val chapter = info.getString(1)
            val total = info.getLong(5)
            if (info.getString(0) != bookId || info.getLong(2) != tone ||
                chapter !in ids || part.length() !in 1..total
            ) null else Triple(chapter, part.length(), total)
        }.getOrNull()
    }

    internal fun discardPartial(batch: String) {
        val part = partialFile(batch)
        part.delete()
        File(part.path + ".meta").delete()
    }

    private fun matchesRemote(part: File, remote: RemoteVideo): Boolean {
        val size = minOf(4096L, part.length()).toInt()
        val local = ByteArray(size)
        val fresh = ByteArray(size)
        RandomAccessFile(part, "r").use { file ->
            for (offset in setOf(0L, part.length() - size)) {
                file.seek(offset)
                file.readFully(local)
                java.io.DataInputStream(remote.openRead(offset, size)).use { it.readFully(fresh) }
                if (!local.contentEquals(fresh)) return false
            }
        }
        return true
    }

    private fun readIndexLocked(): List<CachedAudioChapter> {
        val indexFile = File(rootDir, INDEX_FILE)
        if (!indexFile.isFile || indexFile.length() <= 0L) return emptyList()
        return runCatching {
            val root = JSONObject(indexFile.readText(StandardCharsets.UTF_8))
            val arr = root.optJSONArray("items") ?: return@runCatching emptyList()
            buildList(arr.length()) {
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val bookId = o.optString("bookId").trim()
                    val chapterId = o.optString("chapterId").trim()
                    val fileName = o.optString("fileName").trim()
                    if (bookId.isEmpty() || chapterId.isEmpty() || fileName.isEmpty() ||
                        fileName != safeSegment(bookId) + "/" + File(fileName).name ||
                        !fileName.endsWith(".m4a", ignoreCase = true)
                    ) continue
                    add(
                        CachedAudioChapter(
                            bookId = bookId,
                            bookTitle = o.optString("bookTitle"),
                            cover = o.optString("cover"),
                            author = o.optString("author"),
                            chapterId = chapterId,
                            chapterIndex = o.optInt("chapterIndex", 1).coerceAtLeast(1),
                            chapterTitle = o.optString("chapterTitle"),
                            toneId = o.optLong("toneId", 0L),
                            fileName = fileName,
                            bytes = o.optLong("bytes", 0L).coerceAtLeast(0L),
                            durationMs = o.optLong("durationMs", 0L).coerceAtLeast(0L),
                            savedAtMs = o.optLong("savedAtMs", 0L),
                        ),
                    )
                }
            }
        }.getOrDefault(emptyList())
    }

    private fun writeIndexLocked(items: List<CachedAudioChapter>) {
        val arr = JSONArray()
        for (item in items) {
            arr.put(
                JSONObject()
                    .put("bookId", item.bookId)
                    .put("bookTitle", item.bookTitle)
                    .put("cover", item.cover)
                    .put("author", item.author)
                    .put("chapterId", item.chapterId)
                    .put("chapterIndex", item.chapterIndex)
                    .put("chapterTitle", item.chapterTitle)
                    .put("toneId", item.toneId)
                    .put("fileName", item.fileName)
                    .put("bytes", item.bytes)
                    .put("durationMs", item.durationMs)
                    .put("savedAtMs", item.savedAtMs),
            )
        }
        val payload = JSONObject().put("v", 2).put("items", arr).toString()
        run {
            rootDir.mkdirs()
            val target = File(rootDir, INDEX_FILE)
            val tmp = File(rootDir, "$INDEX_FILE.tmp")
            tmp.writeText(payload, StandardCharsets.UTF_8)
            CacheStoragePolicy.safeReplaceFile(tmp, target)
        }
    }

    private fun safeSegment(raw: String): String =
        raw.replace(Regex("[^A-Za-z0-9._-]"), "_").trim('.').ifBlank { "item" }

    companion object {
        const val DIR_NAME = "audio_cache"
        private const val INDEX_FILE = "index.json"
    }
}
