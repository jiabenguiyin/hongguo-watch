// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.data.reader

import com.hongguo.watch.data.CoverUrls
import com.hongguo.watch.upstream.objects
import org.json.JSONArray
import org.json.JSONObject

/** A text cursor has no playback seconds or video episode ID. Ratios are always in [0,1]. */
internal data class ReadingCursor(
    val book: Novel,
    val itemId: String,
    val chapterTitle: String,
    val itemRate: Double,
    val bookRate: Double,
    val timestamp: Long,
) {
    fun offset(length: Int): Int = kotlin.math.round(itemRate * length).toInt().coerceIn(0, (length - 1).coerceAtLeast(0))

    fun payload(): ByteArray {
        require(Novel.ID.matches(book.id) && Novel.ID.matches(itemId))
        require(timestamp > 0 && itemRate in 0.0..1.0 && bookRate in 0.0..1.0)
        val row = JSONObject().put("book_id", book.id).put("book_type", 0)
            .put("item_id", itemId).put("chapter_id", itemId)
            .put("item_progress_rate", itemRate.toString())
            .put("page_progress_rate", itemRate)
            .put("progress_rate", bookRate.toString()).put("read_timestamp_ms", timestamp)
            .put("is_listen_mode", false).put("is_local_book", false)
            .put("check_timestamp", true)
        return JSONObject().put("books", JSONArray().put(row)).put("write_mode", 1).toString().toByteArray()
    }
}

internal object ReadingSync {
    fun progress(root: JSONObject): List<ReadingCursor> {
        val rows = root.optJSONArray("data")
            ?: root.optJSONObject("data")?.optJSONArray("data")
            ?: root.optJSONObject("data")?.optJSONArray("read_data")
            ?: root.optJSONObject("data")?.optJSONArray("data_list")
            ?: return emptyList()
        return rows.objects().mapNotNull { row ->
            if (row.optInt("book_type", 0) != 0 || row.optBoolean("is_delete") ||
                row.optBoolean("is_listen_mode") || row.optInt("is_listen_mode") == 1 ||
                row.optInt("genre", 0) !in listOf(0, 6)) return@mapNotNull null
            val book = parseBook(row) ?: return@mapNotNull null
            val id = row.optString("item_id").ifBlank { row.optString("chapter_id") }
            val time = row.optLong("read_timestamp_ms").takeIf { it > 0L }
                ?: (row.optLong("read_timestamp") * 1000L)
            if (!Novel.ID.matches(id) || time <= 0) return@mapNotNull null
            ReadingCursor(book, id, row.optString("title").take(140),
                row.ratio("page_progress_rate")?.takeIf { it > 0.0 } ?: row.ratio("item_progress_rate") ?: 0.0,
                row.ratio("progress_rate") ?: 0.0, time)
        }.sortedByDescending { it.timestamp }.distinctBy { it.book.id }
    }

    private fun JSONObject.ratio(name: String) =
        optDouble(name).takeIf { it.isFinite() && it in 0.0..1.0 }

    fun textIds(root: JSONObject): List<String> {
        val data = root.optJSONObject("data") ?: return emptyList()
        val entries = data.optJSONArray("book_shelf_info_all") ?: data.optJSONArray("book_shelf_info")
            ?: data.optJSONObject("book_shelf_info_update")?.optJSONArray("book_shelf_info")
            ?: return emptyList()
        return entries.objects().filter { it.optInt("book_type", -1) == 0 && !it.optBoolean("is_delete") && it.optInt("is_delete", 0) != 1 }
            .sortedByDescending { it.optLong("last_operate_time") }
            .map { it.optString("book_id") }.filter { Novel.ID.matches(it) }.distinct()
    }

    fun parseBook(row: JSONObject): Novel? {
        val id = row.optString("book_id_str").ifBlank { row.optString("book_id") }
        if (!Novel.ID.matches(id) || row.optInt("genre", 0) !in listOf(0,6)) return null
        return Novel(id, row.optString("book_name").trim().ifBlank { "在线小说" }.take(120),
            row.optString("author").take(100), CoverUrls.normalize(row.optString("thumb_url")),
            row.optString("abstract").take(600), row.optInt("serial_count").coerceAtLeast(0))
    }

    /** An explicit choice wins. Never map a stale item ID to a different chapter by index. */
    fun restore(
        book: NovelDirectory, explicitItem: String?, localItem: String, localTime: Long, cloud: ReadingCursor?,
    ): String {
        val wanted = cloud?.takeIf { it.book.id == book.book.id && (localItem.isBlank() || it.timestamp > localTime) }?.itemId
        for (id in listOfNotNull(explicitItem, wanted, localItem)) {
            if (id.isNotBlank() && book.chapters.any { it.id == id }) return id
        }
        return book.chapters.first().id
    }
}
