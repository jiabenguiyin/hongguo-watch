package com.hongguo.watch.data.cache

import android.content.Context
import android.os.StatFs
import android.util.Log
import com.hongguo.watch.BuildConfig
import com.hongguo.watch.data.model.StreamInfo
import com.hongguo.watch.upstream.PlaybackModels
import com.hongguo.watch.upstream.RemoteVideo
import com.hongguo.watch.upstream.StreamInfo as UpstreamStreamInfo
import com.hongguo.watch.upstream.VendorConstants
import com.hongguo.watch.upstream.forCdnBackup
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.async
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.coroutines.CoroutineContext

/**
 * 短剧集本地缓存：解密落盘 → 本地文件播放；LRU + 磁盘预算；空间不足时软失败。
 *
 * 目录：`<baseDir>/video_cache/`（默认 `filesDir/video_cache/`，可切换到外置 SD/TF 卡或自定义路径）。
 * 写入由详情页用户发起（多选 / 全季）；[listReady] 供库·离线管理。
 */
class VideoCacheManager internal constructor(
    rootDir: File,
    private val http: OkHttpClient = defaultHttp,
    /** 测试可注入；默认按本机 StatFs + 已用缓存动态计算。 */
    private val budgetProvider: (() -> Long)? = null,
    private val onEpisodeRemoved: ((seriesId: String, episodeId: String) -> Unit)? = null,
    private val onSeriesRemoved: ((seriesId: String) -> Unit)? = null,
    private val onAllCleared: (() -> Unit)? = null,
    private val freeSpaceProvider: (() -> Long)? = null,
    private val storeMore: () -> Boolean = { false },
) {
    constructor(
        context: Context,
        http: OkHttpClient = defaultHttp,
        budgetProvider: (() -> Long)? = null,
        onEpisodeRemoved: ((String, String) -> Unit)? = null,
        onSeriesRemoved: ((String) -> Unit)? = null,
        onAllCleared: (() -> Unit)? = null,
    ) : this(
        File(context.applicationContext.filesDir, DIR_NAME), http, budgetProvider,
        onEpisodeRemoved, onSeriesRemoved, onAllCleared,
    )

    @Volatile
    private var activeRootDir: File = rootDir

    init {
        activeRootDir.mkdirs()
        // 只在启动、还没有任务时清理上次进程退出遗留的临时文件。
        activeRootDir.listFiles { file -> file.name.endsWith(".part") }?.forEach { it.delete() }
    }

    private val indexFile: File
        get() = File(activeRootDir, INDEX_NAME)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val indexMutex = Mutex()
    private val downloadSemaphore = Semaphore(MAX_CONCURRENT_DOWNLOADS)
    // 按临时文件区分同集取消后的重试。改名到写入索引之间临时路径已不存在，仍须计入已写字节。
    private data class Reservation(val total: Long, val complete: Boolean = false) {
        fun written(file: File) = if (complete) total else file.length()
    }
    private val reservations = mutableMapOf<File, Reservation>()
    private val jobs = ConcurrentHashMap<String, Deferred<Unit>>()

    @Volatile
    private var memoryIndex: List<VideoCacheEntry> = loadIndexUnlocked()

    fun rootDirectory(): File = activeRootDir

    /**
     * 热切换视频缓存目录（例如从内置存储切至外置 SD 卡）。
     * 调用方应先确认离线队列无进行中任务；此处仍会取消残留任务并在索引锁内原子切换。
     */
    suspend fun switchRootDirectory(newRootDir: File) = withContext(Dispatchers.IO) {
        cancelAllDownloads()
        indexMutex.withLock {
            if (!newRootDir.exists() && !newRootDir.mkdirs() && !newRootDir.isDirectory) {
                throw IOException("无法创建缓存目录: ${newRootDir.absolutePath}")
            }
            newRootDir.listFiles { file -> file.name.endsWith(".part") }?.forEach { it.delete() }
            activeRootDir = newRootDir
            memoryIndex = loadIndexUnlocked()
        }
    }

    /**
     * 动态预算：每次调用按当前空闲/总量与已用缓存重算（下载前、清空后、空间摘要均走此路径）。
     * @see VideoCacheBudget
     */
    fun budgetBytes(more: Boolean = storeMore()): Long {
        budgetProvider?.let { return it().coerceAtLeast(0L) }
        val occupied = synchronized(reservations) {
            usedBytes() + reservations.entries.sumOf { (file, slot) ->
                if (file.parentFile == activeRootDir) slot.written(file) else 0L
            }
        }
        return VideoCacheBudget.compute(freeSpaceBytes(), totalSpaceBytes(), occupied, more)
    }

    fun usedBytes(): Long = VideoCacheLru.totalReadyBytes(snapshot())

    fun freeSpaceBytes(): Long = runCatching {
        freeSpaceProvider?.invoke() ?: availableBytes(activeRootDir)
    }.getOrDefault(0L)

    fun totalSpaceBytes(): Long = runCatching { totalBytes(activeRootDir) }.getOrDefault(0L)

    internal fun storageExhausted() = freeSpaceBytes() <= STORAGE_HEADROOM_BYTES || budgetBytes() <= 0L

    fun formatUsedLabel(): String = formatBytes(usedBytes())

    fun snapshot(): List<VideoCacheEntry> = memoryIndex

    /** T-57 钩子：已就绪缓存列表（按最近访问倒序）。 */
    fun listReady(): List<VideoCacheEntry> =
        snapshot().filter { it.ready }.sortedByDescending { it.lastAccessMs }

    fun isReady(seriesId: String, episodeId: String): Boolean =
        findReady(seriesId, episodeId) != null

    fun isCaching(seriesId: String, episodeId: String): Boolean {
        val id = VideoCacheEntry.cacheId(seriesId, episodeId)
        return jobs[id]?.isActive == true
    }

    fun activeDownloadCount(): Int = jobs.values.count { it.isActive }

    fun activeDownloadCountForSeries(seriesId: String): Int {
        val prefix = "${seriesId.trim()}::"
        return jobs.entries.count { it.key.startsWith(prefix) && it.value.isActive }
    }

    /** 临时文件由各自的任务清理，不能在下载过程中清扫整个缓存目录。 */
    fun cancelAllDownloads(): Int = cancelDownloads("")

    fun cancelSeriesDownloads(seriesId: String): Int = cancelDownloads("${seriesId.trim()}::")

    @Synchronized
    private fun cancelDownloads(prefix: String): Int {
        val snapshot = jobs.entries.filter { it.key.startsWith(prefix) }
        var cancelled = 0
        for ((id, job) in snapshot) {
            if (jobs.remove(id, job) && job.isActive) {
                job.cancel()
                cancelled++
            }
        }
        return cancelled
    }

    /**
     * 返回可播本地文件；命中时刷新 LRU。未就绪返回 null（播放器回落网络）。
     */
    suspend fun resolvePlayFile(seriesId: String, episodeId: String): File? = withContext(Dispatchers.IO) {
        indexMutex.withLock {
            val entry = memoryIndex.firstOrNull {
                it.seriesId == seriesId && it.episodeId == episodeId && it.ready
            } ?: return@withLock null
            val file = File(activeRootDir, entry.fileName)
            if (!file.isFile || file.length() <= 0L) {
                memoryIndex = memoryIndex.filterNot { it.id == entry.id }
                persistIndexUnlocked()
                return@withLock null
            }
            val touched = entry.copy(lastAccessMs = System.currentTimeMillis())
            memoryIndex = memoryIndex.map { if (it.id == entry.id) touched else it }
            persistIndexUnlocked()
            file
        }
    }

    fun findReady(seriesId: String, episodeId: String): VideoCacheEntry? =
        snapshot().firstOrNull { it.seriesId == seriesId && it.episodeId == episodeId && it.ready }

    /**
     * 后台缓存选中流。已就绪则跳过；同集进行中不重复。
     * 调用方可 await 实际落盘结果，不能将「已入队」当作「已下载」。
     */
    @Synchronized
    fun enqueue(
        request: VideoCacheRequest,
        stream: StreamInfo,
        @Suppress("UNUSED_PARAMETER")
        priority: VideoCachePriority = VideoCachePriority.CURRENT,
        onProgress: (Long, Long) -> Unit = { _, _ -> },
    ): Deferred<Unit>? {
        val id = VideoCacheEntry.cacheId(request.seriesId, request.episodeId)
        if (isReady(request.seriesId, request.episodeId)) return null
        jobs[id]?.takeIf { it.isActive }?.let { return it }
        val job = scope.async(start = CoroutineStart.LAZY) {
            try {
                downloadSemaphore.withPermit {
                    materialize(request, stream, onProgress)
                }
            } catch (oom: OutOfMemoryError) {
                throw IOException("缓存时可用内存不足", oom)
            }
        }
        jobs[id] = job
        // 先登记再启动，防止快速结束的旧任务移除刚重试的同一集。
        job.invokeOnCompletion { jobs.remove(id, job) }
        job.start()
        return job
    }

    /** 删除单集缓存；不存在则 no-op。 */
    suspend fun remove(seriesId: String, episodeId: String): Boolean = withContext(Dispatchers.IO) {
        val id = VideoCacheEntry.cacheId(seriesId, episodeId)
        jobs.remove(id)?.cancel()
        indexMutex.withLock {
            val entry = memoryIndex.firstOrNull { it.id == id } ?: return@withLock false
            runCatching { File(activeRootDir, entry.fileName).delete() }
            runCatching { File(activeRootDir, "${entry.fileName}.part").delete() }
            memoryIndex = memoryIndex.filterNot { it.id == id }
            persistIndexUnlocked()
            runCatching { onEpisodeRemoved?.invoke(entry.seriesId, entry.episodeId) }
            true
        }
    }

    /** 删除某部剧全部已缓存分集。 */
    suspend fun removeSeries(seriesId: String): Int = withContext(Dispatchers.IO) {
        val id = seriesId.trim()
        if (id.isEmpty()) return@withContext 0
        cancelSeriesDownloads(id)
        indexMutex.withLock {
            val victims = memoryIndex.filter { it.seriesId == id }
            if (victims.isEmpty()) return@withLock 0
            victims.forEach { entry ->
                jobs.remove(entry.id)?.cancel()
                runCatching { File(activeRootDir, entry.fileName).delete() }
                runCatching { File(activeRootDir, "${entry.fileName}.part").delete() }
            }
            memoryIndex = memoryIndex.filterNot { it.seriesId == id }
            persistIndexUnlocked()
            runCatching { onSeriesRemoved?.invoke(id) }
            victims.size
        }
    }

    /** 按剧分组：每部剧一条摘要，分集按集号升序。 */
    fun listSeriesGroups(): List<VideoCacheSeriesGroup> {
        return listReady()
            .groupBy { it.seriesId }
            .map { (seriesId, episodes) ->
                val ordered = episodes.sortedBy { it.episodeNumber }
                VideoCacheSeriesGroup(
                    seriesId = seriesId,
                    seriesTitle = ordered.firstOrNull()?.seriesTitle.orEmpty().ifBlank { seriesId },
                    episodeCount = ordered.size,
                    totalBytes = ordered.sumOf { it.sizeBytes },
                    episodes = ordered,
                    cover = ordered.firstOrNull { it.cover.isNotBlank() }?.cover.orEmpty(),
                )
            }
            .sortedByDescending { group -> group.episodes.maxOfOrNull { it.lastAccessMs } ?: 0L }
    }

    suspend fun clearAll() = withContext(Dispatchers.IO) {
        cancelAllDownloads()
        indexMutex.withLock {
            memoryIndex.toList().forEach { entry ->
                runCatching { File(activeRootDir, entry.fileName).delete() }
                runCatching { File(activeRootDir, "${entry.fileName}.part").delete() }
            }
            memoryIndex = emptyList()
            persistIndexUnlocked()
            activeRootDir.listFiles()?.forEach { child ->
                if (child.name != INDEX_NAME && !child.name.endsWith(".part")) runCatching { child.deleteRecursively() }
            }
            runCatching { onAllCleared?.invoke() }
        }
    }

    /** 空间摘要，供离线列表头 / 设置页共用。 */
    fun spaceSummary(): VideoCacheSpaceSummary {
        val used = usedBytes()
        val budget = budgetBytes()
        val free = freeSpaceBytes()
        return VideoCacheSpaceSummary(
            usedBytes = used,
            budgetBytes = budget,
            freeBytes = free,
            entryCount = listReady().size,
        )
    }

    private suspend fun materialize(
        request: VideoCacheRequest,
        stream: StreamInfo,
        onProgress: (Long, Long) -> Unit,
    ) {
        val id = VideoCacheEntry.cacheId(request.seriesId, request.episodeId)
        val fileName = sanitizeFileName("${id.hashCode().toUInt().toString(16)}.mp4")
        val dir = activeRootDir
        dir.mkdirs()
        val target = File(dir, fileName)
        // 取消后可以立刻重试同一集。旧任务只清理自己创建的文件。
        val part = File.createTempFile("$fileName-", ".part", dir)
        try {
            val key = stream.decryptionKey
            if (key != null) {
                writeEncryptedStream(stream, key, part, onProgress)
            } else {
                writePlainHttp(stream, part, onProgress)
            }
            val size = part.length()
            if (size <= 0L) throw IOException("缓存文件为空")
            synchronized(reservations) { reservations[part] = Reservation(size, complete = true) }
            val entry = VideoCacheEntry(
                seriesId = request.seriesId,
                episodeId = request.episodeId,
                seriesTitle = request.seriesTitle,
                episodeNumber = request.episodeNumber,
                quality = CacheQualityLabel.sanitize(stream.quality),
                codec = stream.codec,
                fileName = fileName,
                sizeBytes = size,
                lastAccessMs = System.currentTimeMillis(),
                ready = true,
                cover = request.cover.trim(),
            )
            indexMutex.withLock {
                currentCoroutineContext().ensureActive()
                if (activeRootDir != dir) throw IOException("缓存路径已切换")
                ensureRoomForUnlocked(size, keepId = id)
                currentCoroutineContext().ensureActive()
                CacheStoragePolicy.safeReplaceFile(part, target)
                val previous = memoryIndex
                synchronized(reservations) {
                    reservations.remove(part)
                    memoryIndex = previous.filterNot { it.id == id } + entry
                }
                try {
                    persistIndexUnlocked()
                } catch (error: IOException) {
                    memoryIndex = previous
                    target.delete()
                    throw error
                }
                ensureRoomForUnlocked(0L, keepId = id)
            }
        } catch (err: IOException) {
            if (isNoSpace(err)) throw IOException(ERR_LOW_STORAGE, err)
            throw err
        } finally {
            synchronized(reservations) { reservations.remove(part) }
            part.delete()
        }
    }

    // 在 IO 线程同步读写期间，取消任务也要能打断卡住的网络读取。
    private suspend fun transfer(cancel: () -> Unit, write: CoroutineContext.() -> Unit) {
        suspendCancellableCoroutine<Unit> { continuation ->
            continuation.invokeOnCancellation { cancel() }
            continuation.resumeWith(runCatching {
                continuation.context.ensureActive()
                continuation.context.write()
            })
        }
    }

    private suspend fun writeEncryptedStream(
        stream: StreamInfo, key: ByteArray, part: File, onProgress: (Long, Long) -> Unit,
    ) {
        val info = UpstreamStreamInfo(stream.url, key, stream.quality, stream.isCdnBackup)
        RemoteVideo(http, info).use { remote ->
            transfer(remote::close) {
                remote.prepare()
                val total = remote.total
                if (total <= 0L) throw IOException("视频长度为 0")
                reserve(part, total)
                FileOutputStream(part).use { out ->
                    var offset = 0L
                    while (offset < total) {
                        ensureActive()
                        val chunk = minOf(CHUNK_BYTES.toLong(), total - offset).toInt()
                        val bytes = remote.read(offset, chunk)
                        if (bytes.isEmpty()) throw IOException("视频下载不完整")
                        out.write(bytes)
                        offset += bytes.size
                        onProgress(offset, total)
                    }
                }
            }
        }
    }

    private suspend fun writePlainHttp(
        stream: StreamInfo, part: File, onProgress: (Long, Long) -> Unit,
    ) {
        val transport = if (stream.isCdnBackup) {
            if (!PlaybackModels.isOfficialBackup(stream.url)) throw IOException("备用视频地址无效")
            http.forCdnBackup()
        } else {
            http
        }
        val request = Request.Builder()
            .url(stream.url)
            .header("User-Agent", stream.userAgent ?: VendorConstants.contentVideoUa)
            .apply {
                stream.referer?.takeIf { it.isNotBlank() }?.let { header("Referer", it) }
            }
            .header("Accept-Encoding", "identity")
            .get()
            .build()
        val call = transport.newCall(request)
        transfer(call::cancel) {
            call.execute().use { response ->
                if (!response.isSuccessful) throw IOException("HTTP ${response.code}")
                val body = response.body ?: throw IOException("空响应")
                val declared = body.contentLength()
                var reserved = if (declared > 0) reserve(part, declared) else 0L
                FileOutputStream(part).use { out ->
                    body.byteStream().use { input ->
                        val buf = ByteArray(CHUNK_BYTES)
                        var written = 0L
                        while (true) {
                            ensureActive()
                            val n = input.read(buf)
                            if (n <= 0) break
                            if (written + n > reserved) {
                                if (declared >= 0) throw IOException("视频长度不符")
                                reserved = reserve(part, written + n, written + CHUNK_BYTES)
                            }
                            out.write(buf, 0, n)
                            written += n
                            onProgress(written, declared)
                        }
                    }
                }
                if (declared >= 0 && declared != part.length()) throw IOException("视频下载不完整")
            }
        }
    }

    private fun ensureRoomForUnlocked(neededBytes: Long, keepId: String) {
        val budget = budgetBytes()
        // 文件已完整写入同目录临时文件，改名不再需要第二份等大的可用空间。
        if (neededBytes > budget || (neededBytes > 0 && freeSpaceBytes() < STORAGE_HEADROOM_BYTES)) {
            throw IOException(ERR_LOW_STORAGE)
        }
        var used = VideoCacheLru.totalReadyBytes(memoryIndex)
        val victims = VideoCacheLru.pickVictims(
            entries = memoryIndex.filter { it.id != keepId },
            usedBytes = used,
            budgetBytes = budget,
            neededBytes = neededBytes,
        )
        for (victim in victims) {
            runCatching { File(activeRootDir, victim.fileName).delete() }
            runCatching { File(activeRootDir, "${victim.fileName}.part").delete() }
            runCatching { onEpisodeRemoved?.invoke(victim.seriesId, victim.episodeId) }
            used -= victim.sizeBytes
        }
        if (victims.isNotEmpty()) {
            memoryIndex = memoryIndex - victims.toSet()
            persistIndexUnlocked()
        }
        if (neededBytes > 0L && used + neededBytes > budget) {
            throw IOException(ERR_LOW_STORAGE)
        }
    }

    /** 已写部分已经由系统从 free 扣除。未知长度只按块预留，不对每次网络读取做磁盘检查。 */
    private fun reserve(part: File, required: Long, desired: Long = required): Long = synchronized(reservations) {
        if (part.parentFile != activeRootDir) throw IOException("缓存路径已切换")
        val outstanding = reservations.entries.sumOf { (other, slot) ->
            if (other == part || other.parentFile != activeRootDir) 0L
            else (slot.total - slot.written(other)).coerceAtLeast(0L)
        }
        val room = freeSpaceBytes() - STORAGE_HEADROOM_BYTES - outstanding
        val ceiling = minOf(budgetBytes(), part.length() + room)
        if (required > ceiling) throw IOException(ERR_LOW_STORAGE)
        minOf(ceiling, desired).also { reservations[part] = Reservation(it) }
    }

    private fun loadIndexUnlocked(): MutableList<VideoCacheEntry> {
        if (!indexFile.isFile) return mutableListOf()
        return runCatching {
            val arr = JSONArray(indexFile.readText())
            val out = ArrayList<VideoCacheEntry>(arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val entry = VideoCacheEntry(
                    seriesId = o.optString("seriesId"),
                    episodeId = o.optString("episodeId"),
                    seriesTitle = o.optString("seriesTitle"),
                    episodeNumber = o.optInt("episodeNumber"),
                    quality = CacheQualityLabel.sanitize(o.optString("quality")),
                    codec = o.optString("codec"),
                    fileName = o.optString("fileName"),
                    sizeBytes = o.optLong("sizeBytes"),
                    lastAccessMs = o.optLong("lastAccessMs"),
                    ready = o.optBoolean("ready", true),
                    cover = o.optString("cover"),
                )
                if (entry.seriesId.isBlank() || entry.episodeId.isBlank() || entry.fileName.isBlank()) {
                    continue
                }
                val file = File(activeRootDir, entry.fileName)
                if (entry.ready && (!file.isFile || file.length() <= 0L)) continue
                out += if (file.isFile) entry.copy(sizeBytes = file.length()) else entry
            }
            out
        }.getOrElse {
            Log.w(TAG, "index load failed: ${it.message}")
            mutableListOf()
        }
    }

    private fun persistIndexUnlocked() {
        val arr = JSONArray()
        for (entry in memoryIndex) {
            arr.put(
                JSONObject()
                    .put("seriesId", entry.seriesId)
                    .put("episodeId", entry.episodeId)
                    .put("seriesTitle", entry.seriesTitle)
                    .put("episodeNumber", entry.episodeNumber)
                    .put("quality", entry.quality)
                    .put("codec", entry.codec)
                    .put("fileName", entry.fileName)
                    .put("sizeBytes", entry.sizeBytes)
                    .put("lastAccessMs", entry.lastAccessMs)
                    .put("ready", entry.ready)
                    .put("cover", entry.cover),
            )
        }
        activeRootDir.mkdirs()
        val tmp = File(activeRootDir, "$INDEX_NAME.tmp")
        tmp.writeText(arr.toString())
        try {
            CacheStoragePolicy.safeReplaceFile(tmp, indexFile)
        } finally {
            if (tmp.isFile) tmp.delete()
        }
    }

    companion object {
        private const val TAG = "HgVideoCache"
        private const val MAX_CONCURRENT_DOWNLOADS = 2
        const val DIR_NAME = "video_cache"
        private const val INDEX_NAME = "index.json"
        /** @deprecated 保留兼容旧引用；实际预算见 [VideoCacheBudget]。 */
        const val DEFAULT_BUDGET_BYTES = VideoCacheBudget.FLOOR_BYTES
        /** 写盘前额外预留；动态预算已含更大 headroom。 */
        const val STORAGE_HEADROOM_BYTES = VideoCacheBudget.HEADROOM_MIN_BYTES
        private const val CHUNK_BYTES = 256 * 1024
        const val ERR_LOW_STORAGE = "存储空间不足"

        private val defaultHttp: OkHttpClient = com.hongguo.watch.data.SharedHttpClients.newBuilder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()

        fun sanitizeFileName(name: String): String =
            name.replace(Regex("[^A-Za-z0-9._-]"), "_").ifBlank { "clip.mp4" }

        fun availableBytes(dir: File): Long {
            val path = existingStatPath(dir)
            val stat = StatFs(path.absolutePath)
            return stat.availableBlocksLong * stat.blockSizeLong
        }

        fun totalBytes(dir: File): Long {
            val path = existingStatPath(dir)
            val stat = StatFs(path.absolutePath)
            return stat.blockCountLong * stat.blockSizeLong
        }

        private fun existingStatPath(dir: File): File =
            generateSequence(dir) { it.parentFile }.firstOrNull { it.exists() } ?: dir

        fun isNoSpace(err: Throwable): Boolean {
            var cur: Throwable? = err
            while (cur != null) {
                val msg = cur.message.orEmpty()
                if (msg.contains("ENOSPC", ignoreCase = true) ||
                    msg.contains("No space", ignoreCase = true) ||
                    msg.contains(ERR_LOW_STORAGE)
                ) {
                    return true
                }
                cur = cur.cause
            }
            return false
        }

        fun formatBytes(bytes: Long): String {
            val n = bytes.coerceAtLeast(0L).toDouble()
            return when {
                n >= 1024.0 * 1024.0 * 1024.0 ->
                    String.format("%.1f GB", n / (1024.0 * 1024.0 * 1024.0))
                n >= 1024.0 * 1024.0 ->
                    String.format("%.0f MB", n / (1024.0 * 1024.0))
                n >= 1024.0 ->
                    String.format("%.0f KB", n / 1024.0)
                else -> "${bytes.coerceAtLeast(0L)} B"
            }
        }

        @Suppress("UNUSED_PARAMETER")
        fun userAgent(): String = "HongguoWatch/${BuildConfig.VERSION_NAME}"
    }
}
