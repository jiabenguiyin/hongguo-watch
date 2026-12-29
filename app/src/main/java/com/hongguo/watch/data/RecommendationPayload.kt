// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.data

import com.hongguo.watch.data.model.CatalogPage
import com.hongguo.watch.data.model.Series
import com.hongguo.watch.data.model.SeriesSource
import com.hongguo.watch.upstream.str
import org.json.JSONArray
import org.json.JSONObject

internal class RecommendationResponseException(val category: String) :
    IllegalStateException(if (category == "empty") "推荐未返回可播放剧集" else "推荐数据格式已变化")

/** This endpoint also serves audio and books. Only tab 16 contains the video feed. */
internal object RecommendationPayload {
    private val idFormat = Regex("^[1-9][0-9]{5,29}$")

    fun parse(root: JSONObject, page: Int, offset: Int, session: String): CatalogPage {
        root.requireAppSuccess("推荐暂不可用")
        val tabs = root.optJSONObject("data")?.optJSONArray("tab_item")
            ?: throw RecommendationResponseException("schema_missing")
        val tab = (0 until tabs.length()).firstNotNullOfOrNull { index ->
            tabs.optJSONObject(index)?.takeIf { it.str("tab_type") == "16" }
        } ?: throw RecommendationResponseException("schema_missing")
        val unique = linkedMapOf<String, Series>()
        var raw = 0
        var lists = 0
        // Count server slots before dropping duplicate and unusable rows. Only descend through
        // the known card containers, never through recommendations nested in a video detail.
        fun collect(cell: JSONObject, depth: Int) {
            cell.optJSONArray("video_data")?.let { videos ->
                lists++
                raw += videos.length()
                for (n in 0 until videos.length()) {
                    val record = videos.optJSONObject(n) ?: continue
                    val row = series(record) ?: continue
                    if (row.id !in unique) unique[row.id] = row
                }
            }
            if (depth >= 2) return
            val children = cell.optJSONArray("cell_data") ?: return
            for (n in 0 until children.length()) children.optJSONObject(n)?.let { collect(it, depth + 1) }
        }
        collect(tab, 0)
        if (unique.isEmpty()) {
            throw RecommendationResponseException(when {
                raw > 0 -> "schema_invalid"
                lists > 0 || tab.optJSONArray("cell_data")?.length() == 0 -> "empty"
                else -> "schema_missing"
            })
        }
        return CatalogPage(
            items = unique.values.toList(), page = page,
            // Some non-empty feeds set has_more=false even when the next page is available.
            hasMore = page < 50, nextOffset = offset + raw, sessionId = tab.str("session_id").ifBlank { session },
        )
    }

    fun series(record: JSONObject): Series? {
        val row = record.optJSONObject("video_detail") ?: record
        val id = row.str("series_id_str").ifBlank { row.str("series_id") }.ifBlank { row.str("book_id") }
        if (!idFormat.matches(id)) return null
        val title = row.str("series_title").ifBlank { row.str("book_name") }.ifBlank { row.str("title") }
        if (title.isBlank()) return null
        val tags = linkedSetOf<String>()
        fun label(text: String) {
            if (tags.size < 12 && ViewingInterests.validLabel(text) && text.any { it.isLetter() }) tags += text
        }
        fun readTags(item: JSONObject) {
            VideoDetailParser.genreTagsFromSecondary(item).forEach(::label)
            item.optJSONObject("tag_info")?.str("text")?.let(::label)
            label(item.str("category_name"))
            val schema = when (val value = item.opt("category_schema")) {
                is JSONArray -> value
                is String -> if (value.startsWith('[') && value.length <= 4096) {
                    runCatching { JSONArray(value) }.getOrNull()
                } else null
                else -> null
            } ?: return
            for (i in 0 until minOf(12, schema.length())) {
                val data = schema.optJSONObject(i) ?: continue
                label(data.str("name").ifBlank { data.str("category_name") })
            }
        }
        readTags(row)
        if (row !== record) readTags(record)
        return Series(
            id = id,
            title = title,
            cover = CoverUrls.normalize(row.str("cover")
                .ifBlank { row.str("series_cover") }
                .ifBlank { row.str("cover_url") }
                .ifBlank { row.str("thumb_url") }),
            description = row.str("series_intro").ifBlank { row.str("video_desc") },
            episodeCount = row.optInt("episode_cnt").coerceAtLeast(0),
            tags = tags.toList(),
            source = SeriesSource.APP,
        )
    }
}
