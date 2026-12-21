// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.data.reader

import android.content.Context
import android.util.Base64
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
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.security.GeneralSecurityException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Locale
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
)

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

    fun decrypt(blob: ByteArray, keyBytes: ByteArray, aad: String): ByteArray? {
        if (keyBytes.size != 32 || blob.size <= MAGIC.size + IV_BYTES + 16) return null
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
        return buildString(16) {
            for (i in 0 until 8) {
                append("%02x".format(Locale.ROOT, digest[i].toInt() and 0xFF))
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
) {
    private val lock = Any()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile private var downloadJob: Job? = null
    private val generation = AtomicLong()

    private val _progress = MutableStateFlow(NovelDownloadProgress())
    val progress: StateFlow<NovelDownloadProgress> = _progress.asStateFlow()

    private val _revision = MutableStateFlow(0L)
    val revision: StateFlow<Long> = _revision.asStateFlow()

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
        return synchronized(lock) { readIndexLocked(bookId) }
    }

    fun cachedCount(bookId: String): Int = cachedChapterIds(bookId).size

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
            if (ids.add(chapterId)) {
                writeIndexLocked(bookId, ids)
            }
        }
        _revision.value = _revision.value + 1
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
            var consecutiveFailures = 0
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
                for ((index, chapter) in queue.withIndex()) {
                    onChapter(done, positions.getValue(chapter.id))
                    if (gen != generation.get()) return@launch
                    if (index > 0 && throttleDelayMs > 0L) {
                        delay(throttleDelayMs)
                    }
                    if (gen != generation.get()) return@launch
                    val blocked = networkStop()
                    if (blocked != null || rootDir.usableSpace < com.hongguo.watch.data.cache.VideoCacheBudget.HEADROOM_MIN_BYTES) {
                        stopReason = blocked ?: "存储空间不足，已停止缓存"
                        break
                    }
                    try {
                        val fetched = fetchChapter(novel.id, chapter.id)
                        currentCoroutineContext().ensureActive()
                        if (gen != generation.get()) return@launch
                        if (fetched.preview) {
                            skippedPreview++
                            if (skippedPreview >= 2) {
                                stopReason = "当前账号仅返回试读内容，已停止缓存"
                                break
                            }
                        } else if (saveChapter(novel.id, chapter.id, fetched, alreadyCached, gen)) {
                            done++
                            onChapter(done, positions.getValue(chapter.id))
                            consecutiveFailures = 0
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
                        if (++consecutiveFailures >= 3) {
                            stopReason = "连续加载失败，请检查网络后重试"
                            break
                        }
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
        val deleted = synchronized(lock) {
            val dir = bookDir(bookId)
            if (dir.exists()) dir.deleteRecursively() else false
        }
        if (deleted) {
            _revision.value = _revision.value + 1
        }
        return deleted
    }

    fun clearAll() {
        cancelDownload()
        synchronized(lock) {
            rootDir.listFiles()?.forEach { it.deleteRecursively() }
        }
        _revision.value = _revision.value + 1
    }

    fun totalBytes(): Long = synchronized(lock) {
        if (!rootDir.exists()) return@synchronized 0L
        rootDir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
    }

    private fun bookDir(bookId: String): File = File(rootDir, NovelCacheCrypto.opaqueId(bookId))

    private fun directoryFile(bookId: String): File = File(bookDir(bookId), "dir.vlt")

    private fun indexFile(bookId: String): File = File(bookDir(bookId), "idx.vlt")

    private fun chapterFile(bookId: String, chapterId: String): File =
        File(bookDir(bookId), NovelCacheCrypto.opaqueId(chapterId) + ".vlt")

    private fun readIndexLocked(bookId: String): Set<String> {
        val file = indexFile(bookId)
        if (!file.isFile) return emptySet()
        val plain = runCatching {
            NovelCacheCrypto.decrypt(file.readBytes(), keyBytes, "idx:$bookId")
        }.getOrNull() ?: return emptySet()
        return runCatching {
            val arr = JSONArray(String(plain, Charsets.UTF_8))
            buildSet(arr.length()) {
                for (i in 0 until arr.length()) {
                    val id = arr.optString(i)
                    if (Novel.ID.matches(id) && chapterFile(bookId, id).isFile) add(id)
                }
            }
        }.getOrDefault(emptySet())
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
        const val MAX_BATCH_CHAPTERS = 50
        private const val DEFAULT_THROTTLE_MS = 650L
        private const val KEY_PREFS = "novel_vault_k"
        private const val KEY_MASTER = "k1"

        internal fun isRateLimitOrSecurityError(message: String): Boolean {
            if (message.isBlank()) return false
            return message.contains("101033") ||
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
