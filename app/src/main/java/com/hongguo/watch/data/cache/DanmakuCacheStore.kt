// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.data.cache

import android.content.Context
import com.hongguo.watch.upstream.DanmakuItem
import okio.FileSystem
import okio.Path.Companion.toOkioPath
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap

data class CachedDanmakuMeta(
    val seriesId: String,
    val episodeId: String,
    val itemCount: Int,
    val updatedAtMs: Long,
)

data class CachedDanmakuRecord(
    val seriesId: String,
    val episodeId: String,
    val updatedAtMs: Long,
    val items: List<DanmakuItem>,
) {
    fun toMeta(): CachedDanmakuMeta = CachedDanmakuMeta(
        seriesId = seriesId,
        episodeId = episodeId,
        itemCount = items.size,
        updatedAtMs = updatedAtMs,
    )
}

/**
 * 离线弹幕磁盘存储（`filesDir/danmaku_cache/`）。
 * 每集独立 JSON，与视频缓存解耦且不占用视频 LRU 预算；
 * 随分集/整剧/清空视频缓存联动清理，并维护轻量内存元数据表供离线列表零 IO 展示状态。
 */
class DanmakuCacheStore(dir: File) {
    constructor(context: Context) : this(
        File(context.applicationContext.filesDir, DIR_NAME).also { it.mkdirs() },
    )

    @Volatile
    private var rootDir: File = dir.also { it.mkdirs() }
    private val metaCache = ConcurrentHashMap<String, CachedDanmakuMeta>()

    @Volatile
    private var metaScanned = false

    fun rootDirectory(): File = rootDir

    @Synchronized
    fun switchRootDirectory(newDir: File) {
        newDir.mkdirs()
        rootDir = newDir
        metaCache.clear()
        metaScanned = false
    }

    fun has(seriesId: String, episodeId: String): Boolean =
        readMeta(seriesId, episodeId) != null

    fun readMeta(seriesId: String, episodeId: String): CachedDanmakuMeta? {
        val key = VideoCacheEntry.cacheId(seriesId, episodeId)
        metaCache[key]?.let { return it }
        val file = fileFor(seriesId, episodeId)
        if (!file.isFile || file.length() <= 0L) return null
        val record = parseFile(file) ?: return null
        val meta = record.toMeta()
        metaCache[key] = meta
        return meta
    }

    fun read(seriesId: String, episodeId: String): CachedDanmakuRecord? {
        val file = fileFor(seriesId, episodeId)
        if (!file.isFile || file.length() <= 0L) {
            metaCache.remove(VideoCacheEntry.cacheId(seriesId, episodeId))
            return null
        }
        val record = parseFile(file) ?: return null
        metaCache[VideoCacheEntry.cacheId(seriesId, episodeId)] = record.toMeta()
        return record
    }

    @Synchronized
    fun write(
        seriesId: String,
        episodeId: String,
        items: List<DanmakuItem>,
        updatedAtMs: Long = System.currentTimeMillis(),
    ): CachedDanmakuRecord {
        val sId = seriesId.trim()
        val eId = episodeId.trim()
        val normalized = items
            .asSequence()
            .filter { it.text.isNotBlank() }
            .distinctBy { it.id.ifBlank { "${it.timeMs}:${it.text}" } }
            .sortedBy { it.timeMs }
            .take(MAX_ITEMS)
            .toList()
        val payload = JSONObject()
            .put("v", VERSION)
            .put("seriesId", sId)
            .put("episodeId", eId)
            .put("updatedAtMs", updatedAtMs)
            .put(
                "items",
                JSONArray().also { arr ->
                    normalized.forEach { item ->
                        arr.put(
                            JSONObject()
                                .put("id", item.id)
                                .put("t", item.timeMs)
                                .put("text", item.text),
                        )
                    }
                },
            )
        val target = fileFor(sId, eId)
        target.parentFile?.mkdirs()
        val tmp = File(target.parentFile, "${target.name}.tmp")
        try {
            tmp.writeText(payload.toString(), StandardCharsets.UTF_8)
            // 首选同目录原子重命名；FAT32 / exFAT / FUSE 外置卡不支持 atomicMove 时回退安全替换。
            try {
                FileSystem.SYSTEM.atomicMove(tmp.toOkioPath(), target.toOkioPath())
            } catch (_: IOException) {
                CacheStoragePolicy.safeReplaceFile(tmp, target)
            }
        } finally {
            if (tmp.isFile) tmp.delete()
        }
        val record = CachedDanmakuRecord(
            seriesId = sId,
            episodeId = eId,
            updatedAtMs = updatedAtMs,
            items = normalized,
        )
        metaCache[VideoCacheEntry.cacheId(sId, eId)] = record.toMeta()
        return record
    }

    fun snapshotMeta(): Map<String, CachedDanmakuMeta> {
        ensureMetaScanned()
        return HashMap(metaCache)
    }

    fun remove(seriesId: String, episodeId: String): Boolean {
        val key = VideoCacheEntry.cacheId(seriesId, episodeId)
        metaCache.remove(key)
        val file = fileFor(seriesId, episodeId)
        runCatching { File(file.parentFile, "${file.name}.tmp").delete() }
        return runCatching { file.delete() }.getOrDefault(false)
    }

    fun removeSeries(seriesId: String): Int {
        val sId = seriesId.trim()
        if (sId.isEmpty()) return 0
        val prefix = "${safeToken(sId)}__"
        var removed = 0
        rootDir.listFiles()?.forEach { child ->
            if (child.name.startsWith(prefix)) {
                if (runCatching { child.delete() }.getOrDefault(false)) {
                    removed++
                }
            }
        }
        metaCache.entries.removeIf { it.value.seriesId == sId }
        return removed
    }

    fun clearAll() {
        metaCache.clear()
        metaScanned = true
        rootDir.listFiles()?.forEach { child ->
            runCatching { child.deleteRecursively() }
        }
    }

    private fun ensureMetaScanned() {
        if (metaScanned) return
        synchronized(this) {
            if (metaScanned) return
            rootDir.listFiles()?.forEach { file ->
                if (!file.isFile || !file.name.endsWith(".json")) return@forEach
                val record = parseFile(file) ?: return@forEach
                val key = VideoCacheEntry.cacheId(record.seriesId, record.episodeId)
                metaCache.putIfAbsent(key, record.toMeta())
            }
            metaScanned = true
        }
    }

    private fun fileFor(seriesId: String, episodeId: String): File =
        File(rootDir, "${safeToken(seriesId)}__${safeToken(episodeId)}.json")

    private fun safeToken(raw: String): String =
        raw.trim().replace(Regex("[^A-Za-z0-9._-]"), "_").ifEmpty { "unknown" }

    private fun parseFile(file: File): CachedDanmakuRecord? = runCatching {
        val json = JSONObject(file.readText(StandardCharsets.UTF_8))
        if (json.optInt("v") != VERSION) return@runCatching null
        val seriesId = json.optString("seriesId").trim()
        val episodeId = json.optString("episodeId").trim()
        if (seriesId.isEmpty() || episodeId.isEmpty()) return@runCatching null
        val updatedAtMs = json.optLong("updatedAtMs", 0L).coerceAtLeast(0L)
        val arr = json.optJSONArray("items") ?: JSONArray()
        val items = ArrayList<DanmakuItem>(arr.length())
        for (i in 0 until arr.length()) {
            val row = arr.optJSONObject(i) ?: continue
            val text = row.optString("text").trim()
            if (text.isEmpty()) continue
            val timeMs = row.optLong("t", -1L)
            if (timeMs < 0L) continue
            val id = row.optString("id").ifBlank { "$timeMs:$text" }
            items += DanmakuItem(id = id, text = text, timeMs = timeMs)
        }
        CachedDanmakuRecord(
            seriesId = seriesId,
            episodeId = episodeId,
            updatedAtMs = updatedAtMs,
            items = items,
        )
    }.getOrNull()

    companion object {
        const val DIR_NAME = "danmaku_cache"
        private const val VERSION = 1
        const val MAX_ITEMS = 480
    }
}
