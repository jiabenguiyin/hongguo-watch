// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.data.reader

import com.hongguo.watch.data.CoverUrls
import com.hongguo.watch.upstream.str
import org.json.JSONArray
import org.json.JSONObject

/** A same-IP drama, a "raw book name" and a series' own ID are never proof of a source novel. */
internal object OriginalNovel {
    private const val OFFICIAL_APP_ID = "8662"

    fun resolve(seriesId: String, nodes: List<JSONObject>): Novel? {
        val linked = nodes.flatMap { node ->
            listOfNotNull(
                node.optJSONObject("video_relate_book")?.optJSONObject("book_info"),
                node.optJSONObject("video_origin_book")?.optJSONObject("base_info"),
                node.optJSONObject("related_info")
                    ?.optJSONObject("video_origin_book")
                    ?.optJSONObject("base_info"),
            )
        }
        val references = nodes.flatMap { item ->
            listOf(item.str("related_novel_book_id"), item.str("origin_novel_book_id"))
        }
        val declared = references.filter { it.isNotBlank() && it != "0" }
        if (declared.any { !Novel.ID.matches(it) }) return null
        val primaryKeys = (declared + linked.map { it.str("book_id") })
            .filter { Novel.ID.matches(it) }
            .distinct()
        val keys = primaryKeys.ifEmpty {
            nodes.flatMap(::relatedNovelBookIds).distinct()
        }
        val id = keys.singleOrNull()?.takeUnless { it == seriesId } ?: return null
        val metadata = linked.firstOrNull { it.str("book_id") == id }
        if (metadata != null && !isTextNovelMetadata(metadata)) {
            return null
        }
        return toNovel(id, metadata)
    }

    /**
     * Parses official 7.5.1.32 `POST /reading/distribution/book_pack_fields/series_detail_info/v1/`
     * response (`req_fields: ["video_origin_book"]`).
     */
    fun resolveFromBookPackFields(seriesId: String, root: JSONObject): Novel? {
        if (root.optInt("code", -1) != 0) return null
        val data = root.optJSONObject("data") ?: return null
        val row = data.optJSONObject(seriesId) ?: return null
        val baseInfo = row.optJSONObject("related_info")
            ?.optJSONObject("video_origin_book")
            ?.optJSONObject("base_info")
            ?: return null
        val id = baseInfo.str("book_id")
        if (!Novel.ID.matches(id) || id == seriesId) return null
        if (!isTextNovelMetadata(baseInfo)) return null
        return toNovel(id, baseInfo)
    }

    private fun isTextNovelMetadata(metadata: JSONObject): Boolean {
        if (metadata.optInt("book_type", 0) != 0) return false
        if (metadata.optInt("genre", 0) !in listOf(0, 6)) return false
        val genreType = metadata.opt("genre_type")?.toString()?.trim()?.toIntOrNull()
        if (genreType != null && genreType !in listOf(0, 6)) return false
        return true
    }

    /**
     * Extracts text-novel IDs from `multi-detail/v` `related_bookids` (e.g. `{"8662":{"0":[id]}}`).
     * Only trusts the Hongguo app slot (`8662`) and text-book bucket (`0`).
     */
    private fun relatedNovelBookIds(node: JSONObject): List<String> {
        val raw = node.opt("related_bookids") ?: return emptyList()
        val map = when (raw) {
            is JSONObject -> raw
            is String -> runCatching { if (raw.startsWith("{")) JSONObject(raw) else null }.getOrNull()
            else -> null
        } ?: return emptyList()
        val appSlot = map.optJSONObject(OFFICIAL_APP_ID) ?: return emptyList()
        val textBucket: JSONArray = appSlot.optJSONArray("0") ?: return emptyList()
        val out = ArrayList<String>(textBucket.length())
        for (i in 0 until textBucket.length()) {
            val id = textBucket.opt(i)?.toString()?.trim().orEmpty()
            if (Novel.ID.matches(id)) out += id
        }
        return out
    }

    private fun toNovel(id: String, metadata: JSONObject?): Novel {
        val title = metadata?.str("book_name").orEmpty()
            .ifBlank { metadata?.str("book_short_name").orEmpty() }
        return Novel(
            id = id,
            title = title.ifBlank { "查看原著" },
            cover = CoverUrls.candidates(
                metadata?.str("thumb_url").orEmpty(),
                metadata?.str("reputation_thumb_url").orEmpty(),
            ).firstOrNull().orEmpty(),
            author = metadata?.str("author").orEmpty(),
            summary = metadata?.str("abstract").orEmpty(),
            count = metadata?.optInt("serial_count", 0)?.coerceAtLeast(0) ?: 0,
        )
    }
}
