// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.data.reader

import com.hongguo.watch.data.requireAppSuccess
import com.hongguo.watch.upstream.objects
import kotlinx.coroutines.CancellationException
import org.json.JSONObject

internal data class NovelCommentItem(
    val text: String,
    val userName: String,
    val diggCount: Long,
    val replyCount: Long,
)

internal data class NovelCommentDigest(
    val comments: List<NovelCommentItem>,
    val totalCount: Long,
    val hasMore: Boolean,
)

/**
 * 官方只读书评 / 章评摘要：`/reading/ugc/novel_comment/book/v1/` 与 `item/v1/`。
 * 只取前几条展示；不发布、不点赞、不回复，游客也可读取。
 */
internal class NovelCommentsApi(
    private val get: suspend (String, Map<String, String>) -> JSONObject,
) {
    suspend fun book(bookId: String, count: Int = 3): NovelCommentDigest {
        require(Novel.ID.matches(bookId))
        return fetch(
            paths = listOf("novel_comment/book/v1/", "novel_comment/book/v"),
            args = mapOf(
                "book_id" to bookId,
                "offset" to "0",
                "count" to count.coerceIn(1, 5).toString(),
                "sort" to "smart_hot",
            ),
            label = "书评暂时不可用",
            maxItems = count.coerceIn(1, 5),
        )
    }

    suspend fun item(bookId: String, itemId: String, count: Int = 3): NovelCommentDigest {
        require(Novel.ID.matches(bookId))
        require(Novel.ID.matches(itemId))
        return fetch(
            paths = listOf("novel_comment/item/v1/", "novel_comment/item/v"),
            args = mapOf(
                "book_id" to bookId,
                "item_id" to itemId,
                "offset" to "0",
                "count" to count.coerceIn(1, 5).toString(),
                "need_reply" to "false",
                "sort" to "smart_hot",
            ),
            label = "章评暂时不可用",
            maxItems = count.coerceIn(1, 5),
        )
    }

    private suspend fun fetch(
        paths: List<String>,
        args: Map<String, String>,
        label: String,
        maxItems: Int,
    ): NovelCommentDigest {
        var lastError: Exception? = null
        for (path in paths) {
            try {
                val root = get(path, args)
                root.requireAppSuccess(label)
                return NovelCommentParser.parse(root, maxItems)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                lastError = error
            }
        }
        throw lastError ?: IllegalStateException(label)
    }
}

internal object NovelCommentParser {
    private const val MAX_TEXT = 140L
    private val WHITESPACE = Regex("\\s+")

    fun parse(root: JSONObject, maxItems: Int = 3): NovelCommentDigest {
        val data = root.optJSONObject("data")
            ?: return NovelCommentDigest(emptyList(), 0L, false)
        val rows = data.optJSONArray("comment")?.objects().orEmpty()
        val comments = rows.asSequence().mapNotNull { row ->
            val text = row.optString("text").replace(WHITESPACE, " ").trim()
            if (text.isEmpty()) return@mapNotNull null
            val userInfo = row.optJSONObject("user_info")
            val userName = userInfo?.optString("user_name").orEmpty().trim()
                .ifBlank { row.optJSONObject("author_user_info")?.optString("user_name").orEmpty().trim() }
                .ifBlank { "书友" }
            NovelCommentItem(
                text = if (text.length > MAX_TEXT) text.take(MAX_TEXT.toInt()) + "…" else text,
                userName = userName,
                diggCount = row.optLong("digg_count", 0L).coerceAtLeast(0L),
                replyCount = row.optLong("reply_count", 0L).coerceAtLeast(0L),
            )
        }.take(maxItems.coerceAtLeast(1)).toList()
        val total = data.optLong("comment_cnt", rows.size.toLong()).coerceAtLeast(comments.size.toLong())
        return NovelCommentDigest(
            comments = comments,
            totalCount = total,
            hasMore = data.optBoolean("has_more", false),
        )
    }
}
