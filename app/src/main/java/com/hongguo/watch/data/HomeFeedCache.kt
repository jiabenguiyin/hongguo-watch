package com.hongguo.watch.data

import android.content.Context
import com.hongguo.watch.data.model.CatalogPage
import com.hongguo.watch.data.model.Series
import com.hongguo.watch.data.model.SeriesSource
import java.io.File
import java.nio.charset.StandardCharsets
import org.json.JSONArray
import org.json.JSONObject

/**
 * 首页推荐/榜单/题材最近一次成功结果的磁盘缓存。
 * 冷启动先画出上一次内容，再后台刷新，避免空屏短转圈。
 *
 * 使用普通 File + 临时文件 rename（不用 android.util.AtomicFile），
 * 以便 JVM 单测可跑通；失败时静默忽略读写。
 */
class HomeFeedCache(dir: File) {
    constructor(context: Context) : this(
        File(context.applicationContext.noBackupFilesDir, DIR).also { it.mkdirs() },
    )

    private val dir = dir.also { it.mkdirs() }

    fun read(categoryId: String): CatalogPage? {
        val id = categoryId.trim()
        if (id.isEmpty()) return null
        return runCatching {
            val file = fileFor(id)
            if (!file.isFile || file.length() <= 0L) return@runCatching null
            parse(JSONObject(file.readText(StandardCharsets.UTF_8)))
        }.getOrNull()?.takeIf { it.items.isNotEmpty() }
    }

    fun write(categoryId: String, page: CatalogPage) {
        val id = categoryId.trim()
        if (id.isEmpty() || page.items.isEmpty()) return
        val payload = JSONObject()
            .put("v", VERSION)
            .put("categoryId", id)
            .put("page", page.page)
            .put("hasMore", page.hasMore)
            .put("nextOffset", page.nextOffset)
            .put("sessionId", page.sessionId)
            .put(
                "items",
                JSONArray().also { arr ->
                    page.items.take(MAX_ITEMS).forEach { series ->
                        arr.put(seriesToJson(series))
                    }
                },
            )
        runCatching {
            val target = fileFor(id)
            val tmp = File(target.parentFile, "${target.name}.tmp")
            tmp.writeText(payload.toString(), StandardCharsets.UTF_8)
            if (!tmp.renameTo(target)) {
                // 跨文件系统 rename 失败时直接覆盖
                tmp.copyTo(target, overwrite = true)
                tmp.delete()
            }
        }
    }

    private fun fileFor(categoryId: String): File {
        val safe = categoryId.replace(Regex("[^A-Za-z0-9._:-]"), "_")
        return File(dir, "$safe.json")
    }

    private fun parse(json: JSONObject): CatalogPage? {
        if (json.optInt("v") != VERSION) return null
        val itemsJson = json.optJSONArray("items") ?: return null
        val items = ArrayList<Series>(itemsJson.length())
        for (i in 0 until itemsJson.length()) {
            val row = itemsJson.optJSONObject(i) ?: continue
            val series = seriesFromJson(row) ?: continue
            items += series
        }
        if (items.isEmpty()) return null
        return CatalogPage(
            items = items,
            page = json.optInt("page", 1).coerceAtLeast(1),
            hasMore = json.optBoolean("hasMore", false),
            nextOffset = json.optInt("nextOffset", 0).coerceAtLeast(0),
            sessionId = json.optString("sessionId"),
        )
    }

    private fun seriesToJson(series: Series): JSONObject = JSONObject()
        .put("id", series.id)
        .put("title", series.title)
        .put("cover", series.cover)
        .put("description", series.description)
        .put("episodeCount", series.episodeCount)
        .put("tags", JSONArray(series.tags))
        .put("source", series.source.name)
        .put("collectCount", series.collectCount)

    private fun seriesFromJson(json: JSONObject): Series? {
        val id = json.optString("id").trim()
        val title = json.optString("title").trim()
        if (id.isEmpty() || title.isEmpty()) return null
        val tagsJson = json.optJSONArray("tags")
        val tags = buildList {
            if (tagsJson != null) {
                for (i in 0 until tagsJson.length()) {
                    val tag = tagsJson.optString(i).trim()
                    if (tag.isNotEmpty()) add(tag)
                }
            }
        }
        val source = runCatching {
            SeriesSource.valueOf(json.optString("source", SeriesSource.APP.name))
        }.getOrDefault(SeriesSource.APP)
        return Series(
            id = id,
            title = title,
            cover = json.optString("cover"),
            description = json.optString("description"),
            episodeCount = json.optInt("episodeCount", 0).coerceAtLeast(0),
            tags = tags,
            source = source,
            collectCount = json.optLong("collectCount", 0L).coerceAtLeast(0L),
        )
    }

    companion object {
        private const val DIR = "home_feed_cache"
        private const val VERSION = 1
        private const val MAX_ITEMS = 48
    }
}
