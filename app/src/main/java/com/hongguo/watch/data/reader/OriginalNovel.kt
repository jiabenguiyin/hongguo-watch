// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.data.reader

import com.hongguo.watch.data.CoverUrls
import com.hongguo.watch.upstream.str
import org.json.JSONObject

/** A same-IP drama, a "raw book name" and a series' own ID are never proof of a source novel. */
internal object OriginalNovel {
    fun resolve(seriesId: String, nodes: List<JSONObject>): Novel? {
        val linked = nodes.mapNotNull { it.optJSONObject("video_relate_book")?.optJSONObject("book_info") }
        val references = nodes.flatMap { item ->
            listOf(item.str("related_novel_book_id"), item.str("origin_novel_book_id"))
        }
        val declared = references.filter { it.isNotBlank() && it != "0" }
        if (declared.any { !Novel.ID.matches(it) }) return null
        val keys = (declared + linked.map { it.str("book_id") }).filter { Novel.ID.matches(it) }.distinct()
        val id = keys.singleOrNull()?.takeUnless { it == seriesId } ?: return null
        val metadata = linked.firstOrNull { it.str("book_id") == id }
        if (metadata != null && (metadata.optInt("book_type", 0) != 0 || metadata.optInt("genre", 0) !in listOf(0, 6))) {
            return null
        }
        val title = metadata?.str("book_name").orEmpty().ifBlank { metadata?.str("book_short_name").orEmpty() }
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
