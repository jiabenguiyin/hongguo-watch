// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.data.reader

import android.content.Context
import android.util.Base64
import com.hongguo.watch.data.ContentFetch
import com.hongguo.watch.data.cache.VideoCacheBudget
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.security.GeneralSecurityException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

internal data class NovelDownloadProgress(
    val active: Boolean = false,
    val bookId: String = "",
    val bookTitle: String = "",
    val doneCount: Int = 0,
    val totalCount: Int = 0,
    val skippedPreviewCount: Int = 0,
    val failedCount: Int = 0,
    val stopReason: String = "",
    val firstPartialPosition: Int = 0,
    val firstPartialCounts: ChapterParagraphCounts? = null,
    val nextChapterId: String? = null,
) {
    fun incompleteReason(): String = when {
        stopReason.isNotBlank() -> stopReason
        skippedPreviewCount == 0 -> ""
        failedCount > 0 -> "有 ${skippedPreviewCount + failedCount} 章未缓存"
        skippedPreviewCount == 1 -> "第 ${firstPartialPosition} 章内容不完整"
        else -> "有 ${skippedPreviewCount} 章内容不完整"
    }

    // 只记录计数。书名、书籍及章节 ID、正文和账号信息均不进入日志。
    fun diagnostic(): String = buildString {
        append("NovelCache selected=$totalCount saved=$doneCount partial=$skippedPreviewCount failed=$failedCount")
        append(" firstPartial=$firstPartialPosition")
        firstPartialCounts?.let { append(" ${it.diagnostic()}") }
    }
}

/**
 * 私有离线缓存加解密原语：GZIP 压缩 + AES-256-GCM 认证加密。
 *
 * - 每次写入独立随机 12 字节 IV，并绑定 `bookId:chapterId` 作为 AAD 防替换篡改；
 * - 密钥由设备本地 `SecureRandom` 生成，仅存于应用私有不可备份存储，无导出通道。
 */
internal object NovelCacheCrypto {
    private val MAGIC = byteArrayOf('H'.code.toByte(), 'G'.code.toByte(), 'V'.code.toByte(), '1'.code.toByte())
    private const val IV_BYTES = 12
    private const val GCM_TAG_BITS = 128
    private const val MAX_DECOMPRESSED_BYTES = 2 * 1024 * 1024
    private val random = SecureRandom()

    fun generateKeyBytes(): ByteArray = ByteArray(32).also { random.nextBytes(it) }

    fun encrypt(plain: ByteArray, keyBytes: ByteArray, aad: String): ByteArray {
        require(keyBytes.size == 32) { "AES-256 key must be 32 bytes" }
        val compressed = gzip(plain)
        val iv = ByteArray(IV_BYTES).also { random.nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(keyBytes, "AES"), GCMParameterSpec(GCM_TAG_BITS, iv))
        cipher.updateAAD(aad.toByteArray(Charsets.UTF_8))
        val sealed = cipher.doFinal(compressed)
        return ByteArray(MAGIC.size + IV_BYTES + sealed.size).apply {
            System.arraycopy(MAGIC, 0, this, 0, MAGIC.size)
            System.arraycopy(iv, 0, this, MAGIC.size, IV_BYTES)
            System.arraycopy(sealed, 0, this, MAGIC.size + IV_BYTES, sealed.size)
        }
    }

    fun hasPayload(length: Long): Boolean = length > MAGIC.size + IV_BYTES + GCM_TAG_BITS / 8

    fun decrypt(blob: ByteArray, keyBytes: ByteArray, aad: String): ByteArray? {
        if (keyBytes.size != 32 || !hasPayload(blob.size.toLong())) return null
        for (i in MAGIC.indices) {
            if (blob[i] != MAGIC[i]) return null
        }
        return try {
            val iv = blob.copyOfRange(MAGIC.size, MAGIC.size + IV_BYTES)
            val cipherBody = blob.copyOfRange(MAGIC.size + IV_BYTES, blob.size)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(keyBytes, "AES"), GCMParameterSpec(GCM_TAG_BITS, iv))
            cipher.updateAAD(aad.toByteArray(Charsets.UTF_8))
            val compressed = cipher.doFinal(cipherBody)
            gunzipBounded(compressed)
        } catch (_: GeneralSecurityException) {
            null
        } catch (_: IOException) {
            null
        }
    }

    fun opaqueId(raw: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(Charsets.UTF_8))
        val hex = "0123456789abcdef"
        return buildString(16) {
            for (i in 0 until 8) {
                val byte = digest[i].toInt() and 0xff
                append(hex[byte ushr 4])
                append(hex[byte and 15])
            }
        }
    }

    private fun gzip(data: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(minOf(data.size, 8192).coerceAtLeast(128))
        GZIPOutputStream(out).use { it.write(data) }
        return out.toByteArray()
    }

    private fun gunzipBounded(data: ByteArray): ByteArray {
        GZIPInputStream(ByteArrayInputStream(data)).use { input ->
            val out = ByteArrayOutputStream(minOf(data.size * 3, 65536).coerceAtLeast(256))
            val buf = ByteArray(4096)
            while (true) {
                val n = input.read(buf)
                if (n == -1) break
                if (out.size() + n > MAX_DECOMPRESSED_BYTES) throw IOException("Chapter too large")
                out.write(buf, 0, n)
            }
            return out.toByteArray()
        }
    }
}

/**
 * 在线电子书应用内加密离线缓存（仅存于本应用私有不可备份目录，不可导出，严格串行节流防风控）。
 */
internal class NovelOfflineCache(
    private val rootDir: File,
    private val keyBytes: ByteArray,
    private val fetchDirectory: suspend (Novel) -> NovelDirectory,
    private val fetchChapter: suspend (bookId: String, chapterId: String) -> PublishedChapter,
    private val throttleDelayMs: Long = DEFAULT_THROTTLE_MS,
    private val fetchCover: suspend (String) -> ByteArray? = { null },
) {
    private val lock = Any()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile private var downloadJob: Job? = null
    private val generation = AtomicLong()
    private val coverLocks = mutableMapOf<String, Mutex>()

    private val _progress = MutableStateFlow(NovelDownloadProgress())
    val progress: StateFlow<NovelDownloadProgress> = _progress.asStateFlow()

    // Shelf counts are a projection. Actual reads and retries always verify the files on disk.
    private val counts = ConcurrentHashMap<String, Int>()
    // 仅供展示。读取正文、实际下载和补缺仍以磁盘为准。下载中的索引只在 lock 内访问。
    private val displayIndexes = object : LinkedHashMap<String, Set<String>>(4, .75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Set<String>>) = size > 3
    }
    private val _changes = MutableStateFlow<Change?>(null)
    val changes = _changes.asStateFlow()
    internal data class Change(val bookId: String?, val count: Int)

    private fun publishCount(bookId: String, count: Int) {
        if (count > 0) counts[bookId] = count else counts.remove(bookId)
        _changes.value = Change(bookId, count)
    }

    init {
        rootDir.mkdirs()
    }

    fun isDownloading(bookId: String? = null): Boolean {
        val active = downloadJob?.isActive == true
        if (!active) return false
        return bookId == null || _progress.value.bookId == bookId
    }

    fun cancelDownload() {
        generation.incrementAndGet()
        downloadJob?.cancel()
        downloadJob = null
        _progress.value = NovelDownloadProgress()
    }

    fun cachedChapterIds(bookId: String): Set<String> {
        if (!Novel.ID.matches(bookId)) return emptySet()
        return synchronized(lock) {
            readIndexLocked(bookId).also {
                if (it.isEmpty()) {
                    displayIndexes.remove(bookId)
                    // An existing index can point only to truncated or deleted files.
                    if (indexFile(bookId).isFile) counts[bookId] = 0 else counts.remove(bookId)
                } else {
                    displayIndexes[bookId] = it
                    counts[bookId] = it.size
                }
            }
        }
    }

    fun chapterIdsForDisplay(bookId: String): Set<String> = synchronized(lock) {
        displayIndexes[bookId]?.toSet() ?: cachedChapterIds(bookId)
    }

    fun cachedCount(bookId: String): Int = counts[bookId] ?: cachedChapterIds(bookId).size

    // The private index is written atomically. Use its count for first paint, then check
    // the actual files in the background. Never use the estimate to skip a download.
    fun indexedCount(bookId: String): Int {
        if (!Novel.ID.matches(bookId)) return 0
        return knownCount(bookId) ?: synchronized(lock) {
            knownCount(bookId) ?: indexEntriesLocked(bookId, bookDir(bookId))?.length() ?: 0
        }
    }

    fun knownCount(bookId: String): Int? = counts[bookId]

    fun hasChapterFile(bookId: String, chapterId: String): Boolean =
        Novel.ID.matches(bookId) && Novel.ID.matches(chapterId) && isStored(chapterFile(bookId, chapterId))

    // 空文件或只写了文件头的章节必须允许补下。浏览书架时不解密整本正文。
    private fun isStored(file: File) = file.isFile && NovelCacheCrypto.hasPayload(file.length())

    fun readCover(bookId: String): ByteArray? {
        if (!Novel.ID.matches(bookId)) return null
        val file = File(bookDir(bookId), "cover.vlt")
        return runCatching {
            if (file.length() !in 1L..(MAX_COVER_BYTES + 512L)) return null
            NovelCacheCrypto.decrypt(file.readBytes(), keyBytes, "cover:$bookId")
                ?.takeIf { it.size in 1..MAX_COVER_BYTES }
        }.getOrNull()
    }

    /** 下载和书架补图共用。同一本只取一次，等网络时不占用章节锁。 */
    suspend fun ensureCover(
        book: Novel,
        backfill: Boolean = false,
        mayFetch: suspend () -> Boolean = { true },
    ): ByteArray? {
        val id = book.id
        if (!Novel.ID.matches(id)) return null
        readCover(id)?.let { return it }
        val writer = synchronized(lock) {
            if (!indexFile(id).isFile) return null
            coverLocks.getOrPut(id) { Mutex() }
        }
        return writer.withLock {
            readCover(id)?.let { return@withLock it }
            try {
                if (!indexFile(id).isFile || !hasRoom() || !mayFetch()) return@withLock null
                // Older books may need both a directory request and an image request.
                // These run in the background. Keep the active download's optional image bounded.
                val timeout = if (backfill) ContentFetch.PAGE_MS + COVER_TIMEOUT_MS else COVER_TIMEOUT_MS
                withTimeoutOrNull(timeout) {
                    val url = book.cover.ifBlank { readDirectory(id)?.book?.cover.orEmpty() }
                    var bytes = url.takeIf { it.isNotBlank() }?.let { fetchCover(it) }
                    if (bytes == null && backfill && mayFetch()) {
                        val refreshed = fetchDirectory(book).book
                        if (refreshed.id == id && refreshed.cover.isNotBlank() && refreshed.cover != url && mayFetch()) {
                            bytes = fetchCover(refreshed.cover)
                        }
                    }
                    val thumbnail = bytes?.takeIf { it.size in 1..MAX_COVER_BYTES } ?: return@withTimeoutOrNull null
                    val sealed = NovelCacheCrypto.encrypt(thumbnail, keyBytes, "cover:$id")
                    currentCoroutineContext().ensureActive()
                    if (!mayFetch()) return@withTimeoutOrNull null
                    synchronized(lock) {
                        // A slow image must not recreate a book after the user clears it.
                        if (coverLocks[id] !== writer || !indexFile(id).isFile || !hasRoom()) return@synchronized null
                        writeAtomic(File(bookDir(id), "cover.vlt"), sealed)
                        thumbnail
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
        }
    }

    fun readDirectory(bookId: String): NovelDirectory? {
        if (!Novel.ID.matches(bookId)) return null
        val file = directoryFile(bookId)
        if (!file.isFile) return null
        val plain = synchronized(lock) {
            runCatching { NovelCacheCrypto.decrypt(file.readBytes(), keyBytes, "dir:$bookId") }.getOrNull()
        } ?: return null
        return runCatching {
            val root = JSONObject(String(plain, Charsets.UTF_8))
            val book = Novel.restore(root.getJSONObject("book").toString()) ?: return null
            val arr = root.optJSONArray("chapters") ?: return null
            val chapters = buildList(arr.length()) {
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val id = o.optString("id")
                    if (!Novel.ID.matches(id)) continue
                    add(NovelChapter(id, o.optString("title").ifBlank { "第 ${i + 1} 章" }, o.optInt("words", 0)))
                }
            }
            if (chapters.isEmpty()) null else NovelDirectory(book, chapters)
        }.getOrNull()
    }

    fun readChapter(bookId: String, chapterId: String): PublishedChapter? {
        if (!Novel.ID.matches(bookId) || !Novel.ID.matches(chapterId)) return null
        val file = chapterFile(bookId, chapterId)
        if (!file.isFile) return null
        val plain = synchronized(lock) {
            runCatching { NovelCacheCrypto.decrypt(file.readBytes(), keyBytes, "ch:$bookId:$chapterId") }.getOrNull()
        } ?: return null
        val text = String(plain, Charsets.UTF_8)
        if (text.isBlank()) return null
        return PublishedChapter(paragraphs = text, typeface = null, preview = false)
    }

    fun saveDirectory(directory: NovelDirectory) {
        val bookId = directory.book.id
        if (!Novel.ID.matches(bookId) || directory.chapters.isEmpty()) return
        val chaptersArr = JSONArray()
        directory.chapters.forEach { ch ->
            chaptersArr.put(
                JSONObject()
                    .put("id", ch.id)
                    .put("title", ch.title)
                    .put("words", ch.wordCount),
            )
        }
        val payload = JSONObject()
            .put("book", JSONObject(directory.book.json()))
            .put("chapters", chaptersArr)
            .toString()
            .toByteArray(Charsets.UTF_8)
        val sealed = NovelCacheCrypto.encrypt(payload, keyBytes, "dir:$bookId")
        synchronized(lock) {
            writeAtomic(directoryFile(bookId), sealed)
        }
    }

    fun saveChapter(bookId: String, chapterId: String, chapter: PublishedChapter): Boolean =
        saveChapter(bookId, chapterId, chapter, null, null)

    fun saveRequestedChapter(bookId: String, chapterId: String, chapter: PublishedChapter): Boolean {
        if (chapter.preview || chapter.paragraphs.isBlank() || isDownloading(bookId)) return false
        if (!hasRoom()) return false
        return saveChapter(bookId, chapterId, chapter)
    }

    private fun hasRoom() = rootDir.usableSpace >= VideoCacheBudget.HEADROOM_MIN_BYTES

    private fun saveChapter(
        bookId: String, chapterId: String, chapter: PublishedChapter,
        batchIndex: MutableSet<String>?, token: Long?,
    ): Boolean {
        if (!Novel.ID.matches(bookId) || !Novel.ID.matches(chapterId)) return false
        if (chapter.preview || chapter.paragraphs.isBlank()) return false
        val sealed = NovelCacheCrypto.encrypt(
            chapter.paragraphs.toByteArray(Charsets.UTF_8),
            keyBytes,
            "ch:$bookId:$chapterId",
        )
        synchronized(lock) {
            if (token != null && token != generation.get()) return false
            writeAtomic(chapterFile(bookId, chapterId), sealed)
            // 整本缓存沿用本批索引，避免每写一章就重新逐个检查之前所有文件。
            val ids = batchIndex ?: readIndexLocked(bookId).toMutableSet()
            if (ids.add(chapterId)) writeIndexLocked(bookId, ids)
            displayIndexes[bookId] = ids
            publishCount(bookId, ids.size)
        }
        return true
    }

    /**
     * 串行节流缓存指定的 [selectedIds]，未指定时缓存接下来 [batchSize] 章（自动跳过已缓存章节，绝不缓存试读残章，遇限流/鉴权错误立即止损）。
     */
    fun enqueueDownload(
        novel: Novel,
        startChapterId: String?,
        batchSize: Int,
        selectedIds: Set<String>? = null,
        networkStop: suspend () -> String? = { null },
        workerScope: CoroutineScope = scope,
        onChapter: (Int, Int) -> Unit = { _, _ -> },
        onComplete: ((NovelDownloadProgress) -> Unit)? = null,
    ) {
        // 50 章上限只用于快捷缓存。手选和整本按确认的目录快照逐章执行。
        val selection = selectedIds?.toSet()
        val clampedBatch = selection?.size ?: batchSize.coerceIn(1, MAX_BATCH_CHAPTERS)
        val gen = generation.incrementAndGet()
        downloadJob?.cancel()
        _progress.value = NovelDownloadProgress(
            active = true,
            bookId = novel.id,
            bookTitle = novel.title,
            doneCount = 0,
            totalCount = clampedBatch,
        )
        downloadJob = workerScope.launch {
            var done = 0
            var skippedPreview = 0
            var failed = 0
            var firstPartialPosition = 0
            var firstPartialCounts: ChapterParagraphCounts? = null
            var consecutiveMisses = 0
            var consecutivePartials = 0
            var nextChapterId: String? = null
            var stopReason = ""
            var total = clampedBatch
            try {
                networkStop()?.let { stopReason = it; return@launch }
                val directory = runCatching { fetchDirectory(novel) }.getOrNull()
                    ?: readDirectory(novel.id)
                    ?: throw InvalidBook("未能获取章节目录，请检查网络")
                if (gen != generation.get()) return@launch
                synchronized(lock) {
                    if (gen != generation.get()) return@launch
                    saveDirectory(directory)
                }

                val startIdx = startChapterId
                    ?.takeIf { it.isNotBlank() }
                    ?.let { cid -> directory.chapters.indexOfFirst { it.id == cid }.takeIf { it >= 0 } }
                    ?: 0
                val alreadyCached = cachedChapterIds(novel.id).toMutableSet()
                val queue = directory.chapters.asSequence()
                    .drop(if (selection == null) startIdx else 0)
                    .filter { it.id !in alreadyCached && (selection == null || it.id in selection) }
                    .distinctBy { it.id }
                    .take(clampedBatch)
                    .toList()
                total = queue.size
                if (queue.isEmpty()) {
                    stopReason = if (selection == null) "后续章节已全部缓存" else "没有需要缓存的章节"
                    return@launch
                }

                _progress.value = NovelDownloadProgress(
                    active = true,
                    bookId = novel.id,
                    bookTitle = directory.book.title,
                    doneCount = 0,
                    totalCount = total,
                )

                val positions = directory.chapters.mapIndexed { i, ch -> ch.id to (i + 1) }.toMap()
                var coverJob: Job? = null
                for ((index, chapter) in queue.withIndex()) {
                    onChapter(done, positions.getValue(chapter.id))
                    if (gen != generation.get()) return@launch
                    if (index > 0 && throttleDelayMs > 0L) {
                        delay(throttleDelayMs)
                    }
                    if (gen != generation.get()) return@launch
                    val blocked = networkStop()
                    if (blocked != null || !hasRoom()) {
                        stopReason = blocked ?: "存储空间不足，已停止缓存"
                        break
                    }
                    try {
                        val fetched = fetchChapter(novel.id, chapter.id)
                        currentCoroutineContext().ensureActive()
                        if (gen != generation.get()) return@launch
                        val afterFetch = networkStop()
                        if (afterFetch != null) {
                            stopReason = afterFetch
                            break
                        }
                        if (fetched.preview) {
                            if (skippedPreview == 0) {
                                firstPartialPosition = positions.getValue(chapter.id)
                                firstPartialCounts = fetched.counts
                            }
                            skippedPreview++
                            consecutiveMisses++
                            consecutivePartials++
                        } else if (saveChapter(novel.id, chapter.id, fetched, alreadyCached, gen)) {
                            done++
                            if (done == 1) {
                                coverJob = launch(Dispatchers.IO) {
                                    ensureCover(directory.book) { gen == generation.get() && networkStop() == null }
                                }
                            }
                            onChapter(done, positions.getValue(chapter.id))
                            consecutiveMisses = 0
                            consecutivePartials = 0
                        } else {
                            failed++
                            stopReason = "无法保存章节，已停止缓存"
                            break
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (auth: OfficialReaderAuthException) {
                        failed++
                        stopReason = auth.message ?: "账号权限受限，已停止缓存"
                        break
                    } catch (e: Exception) {
                        failed++
                        val msg = e.message.orEmpty()
                        if (isRateLimitOrSecurityError(msg)) {
                            stopReason = msg.ifBlank { "触发接口频控，已暂停缓存" }
                            break
                        }
                        consecutiveMisses++
                        consecutivePartials = 0
                    }
                    // 只有连续无法保存才暂停。混合失败也要限次，避免整本空跑。
                    if (consecutiveMisses >= MAX_CONSECUTIVE_MISSES) {
                        stopReason = if (consecutivePartials == consecutiveMisses) {
                            nextChapterId = queue.getOrNull(index + 1)?.id
                            "连续 ${consecutiveMisses} 章内容不完整"
                        } else {
                            "连续 ${consecutiveMisses} 章未能缓存"
                        }
                        break
                    }
                    if (gen == generation.get()) {
                        _progress.value = NovelDownloadProgress(
                            active = true,
                            bookId = novel.id,
                            bookTitle = directory.book.title,
                            doneCount = done,
                            totalCount = total,
                            skippedPreviewCount = skippedPreview,
                            failedCount = failed,
                        )
                    }
                }
                coverJob?.let { image ->
                    // A slow poster gets the duration of the batch, but cannot hold up the next book.
                    withTimeoutOrNull(5_000L) { image.join() } ?: image.cancel()
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                stopReason = e.message.orEmpty().ifBlank { "离线缓存失败，请稍后重试" }
            } finally {
                if (gen == generation.get()) {
                    val finalState = NovelDownloadProgress(
                        active = false,
                        bookId = novel.id,
                        bookTitle = novel.title,
                        doneCount = done,
                        totalCount = total,
                        skippedPreviewCount = skippedPreview,
                        failedCount = failed,
                        stopReason = stopReason,
                        firstPartialPosition = firstPartialPosition,
                        firstPartialCounts = firstPartialCounts,
                        nextChapterId = nextChapterId,
                    )
                    _progress.value = finalState
                    onComplete?.invoke(finalState)
                }
            }
        }
    }

    fun removeBook(bookId: String): Boolean {
        if (!Novel.ID.matches(bookId)) return false
        if (isDownloading(bookId)) cancelDownload()
        return synchronized(lock) {
            coverLocks.remove(bookId)
            displayIndexes.remove(bookId)
            val dir = bookDir(bookId)
            val removed = dir.exists() && dir.deleteRecursively()
            if (!dir.exists()) publishCount(bookId, 0)
            removed
        }
    }

    fun clearAll() {
        cancelDownload()
        synchronized(lock) {
            coverLocks.clear()
            displayIndexes.clear()
            rootDir.listFiles()?.forEach { it.deleteRecursively() }
            counts.clear()
            _changes.value = Change(null, 0)
        }
    }

    fun totalBytes(): Long = synchronized(lock) {
        if (!rootDir.exists()) return@synchronized 0L
        rootDir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
    }

    private fun bookDir(bookId: String): File = File(rootDir, NovelCacheCrypto.opaqueId(bookId))

    private fun directoryFile(bookId: String): File = File(bookDir(bookId), "dir.vlt")

    private fun indexFile(bookId: String): File = File(bookDir(bookId), "idx.vlt")

    private fun chapterFile(bookId: String, chapterId: String) = chapterFile(bookDir(bookId), chapterId)

    private fun chapterFile(dir: File, chapterId: String) =
        File(dir, NovelCacheCrypto.opaqueId(chapterId) + ".vlt")

    private fun indexEntriesLocked(bookId: String, dir: File): JSONArray? {
        val file = File(dir, "idx.vlt")
        if (!file.isFile) return null
        return runCatching {
            val plain = NovelCacheCrypto.decrypt(file.readBytes(), keyBytes, "idx:$bookId") ?: return null
            JSONArray(String(plain, Charsets.UTF_8))
        }.getOrNull()
    }

    private fun readIndexLocked(bookId: String): Set<String> {
        val dir = bookDir(bookId)
        val arr = indexEntriesLocked(bookId, dir) ?: return emptySet()
        return buildSet(arr.length()) {
            for (i in 0 until arr.length()) {
                val id = arr.optString(i)
                if (Novel.ID.matches(id) && isStored(chapterFile(dir, id))) add(id)
            }
        }
    }

    private fun writeIndexLocked(bookId: String, ids: Set<String>) {
        val arr = JSONArray()
        ids.forEach { arr.put(it) }
        val sealed = NovelCacheCrypto.encrypt(
            arr.toString().toByteArray(Charsets.UTF_8),
            keyBytes,
            "idx:$bookId",
        )
        writeAtomic(indexFile(bookId), sealed)
    }

    private fun writeAtomic(target: File, data: ByteArray) {
        target.parentFile?.mkdirs()
        val tmp = File(target.parentFile, target.name + ".tmp")
        tmp.writeBytes(data)
        com.hongguo.watch.data.cache.CacheStoragePolicy.safeReplaceFile(tmp, target)
    }

    companion object {
        const val DIR_NAME = "novel_vault"
        private const val MAX_COVER_BYTES = 128 * 1024
        private const val COVER_TIMEOUT_MS = 15_000L
        const val MAX_BATCH_CHAPTERS = 50
        private const val MAX_CONSECUTIVE_MISSES = 3
        private const val DEFAULT_THROTTLE_MS = 650L
        private const val KEY_PREFS = "novel_vault_k"
        private const val KEY_MASTER = "k1"
        private val STOP_HTTP = Regex("""(?i)\bHTTP\s*[:=]?\s*(?:401|403|429)\b""")

        internal fun isRateLimitOrSecurityError(message: String): Boolean {
            if (message.isBlank()) return false
            return STOP_HTTP.containsMatchIn(message) ||
                message.contains("101033") ||
                message.contains("限流") ||
                message.contains("频繁") ||
                message.contains("安全校验") ||
                message.contains("登录") ||
                message.contains("权限")
        }

        fun create(
            context: Context,
            fetchDirectory: suspend (Novel) -> NovelDirectory,
            fetchChapter: suspend (bookId: String, chapterId: String) -> PublishedChapter,
        ): NovelOfflineCache {
            val app = context.applicationContext
            val key = loadOrCreateKey(app)
            return NovelOfflineCache(
                rootDir = File(app.noBackupFilesDir, DIR_NAME),
                keyBytes = key,
                fetchDirectory = fetchDirectory,
                fetchChapter = fetchChapter,
                fetchCover = { app.novelCoverImage(it) },
            )
        }

        private fun loadOrCreateKey(context: Context): ByteArray {
            val prefs = context.getSharedPreferences(KEY_PREFS, Context.MODE_PRIVATE)
            val existing = prefs.getString(KEY_MASTER, null)
            if (!existing.isNullOrBlank()) {
                val decoded = runCatching { Base64.decode(existing, Base64.NO_WRAP) }.getOrNull()
                if (decoded != null && decoded.size == 32) return decoded
            }
            val created = NovelCacheCrypto.generateKeyBytes()
            prefs.edit().putString(KEY_MASTER, Base64.encodeToString(created, Base64.NO_WRAP)).commit()
            return created
        }
    }
}
