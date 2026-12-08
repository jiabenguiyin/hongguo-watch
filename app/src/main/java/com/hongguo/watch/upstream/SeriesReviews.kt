// SPDX-License-Identifier: GPL-3.0-only
// Watch-side series 剧评：匿名只读；contour 对齐分集评论 list，group_id=seriesId。
package com.hongguo.watch.upstream

import org.json.JSONArray
import org.json.JSONObject

/** 整剧剧评条目（只读；可带评分，无写接口）。 */
data class SeriesReview(
    val id: String,
    val author: String,
    val content: String,
    /** Unix 秒；0 表示未知。 */
    val createdEpochSec: Long,
    /** 1–10 评分；0=无。 */
    val rating: Double = 0.0,
    val avatarUrl: String = "",
)

data class SeriesReviewPage(
    val seriesId: String,
    val total: Long,
    val items: List<SeriesReview>,
    val nextCursor: String,
    val hasMore: Boolean,
    /** true=本页来自分集评论兜底（整剧页为空时）。 */
    val fromEpisodeFallback: Boolean = false,
)

/**
 * 匿名只读整剧剧评。
 *
 * 主路径：`comment_source=4` / `group_type=30` / `comment_type=4`，`group_id=seriesId`
 *（live 探针该 contour 返回 code=0；有内容时按同形解析）。
 * 无整剧条目且提供 [fallbackEpisodeId] 时，复用分集评论页作手表兜底浏览。
 */
class SeriesReviews(
    private val identityProvider: () -> RegisteredCommentIdentity,
    private val transport: CommentListTransport,
    private val episodeComments: EpisodeComments,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val cache = linkedMapOf<String, Pair<Long, SeriesReviewPage>>()

    fun clearCache() = synchronized(cache) { cache.clear() }

    fun clearSeries(seriesId: String) = synchronized(cache) {
        val prefix = "${seriesId.trim()}/"
        cache.keys.filter { it.startsWith(prefix) }.forEach { cache.remove(it) }
    }

    fun read(
        seriesId: String,
        cursor: String = "",
        fallbackEpisodeId: String = "",
    ): SeriesReviewPage {
        val series = seriesId.trim()
        require(SERIES_ID.matches(series))
        EpisodeComments.validateCursor(cursor)
        val key = "$series/${cursor.ifBlank { "_" }}/${fallbackEpisodeId.trim()}"
        synchronized(cache) {
            cache[key]
                ?.takeIf { clock() - it.first < CACHE_TTL_MS }
                ?.let { return it.second }
        }
        val identity = identityProvider()
        val payload = buildPayload(series, cursor)
        val root = transport.post(series, payload, identity)
        var page = parse(root, series, cursor)
        if (page.items.isEmpty() &&
            cursor.isBlank() &&
            SERIES_ID.matches(fallbackEpisodeId.trim())
        ) {
            val episodePage = episodeComments.read(series, fallbackEpisodeId.trim(), cursor = "")
            if (episodePage.items.isNotEmpty()) {
                // 手表兜底只展示首屏集评，避免与整剧游标混分页。
                page = SeriesReviewPage(
                    seriesId = series,
                    total = episodePage.total,
                    items = episodePage.items.map {
                        SeriesReview(
                            id = it.id,
                            author = it.author,
                            content = it.content,
                            createdEpochSec = it.createdEpochSec,
                            avatarUrl = it.avatarUrl,
                        )
                    },
                    nextCursor = "",
                    hasMore = false,
                    fromEpisodeFallback = true,
                )
            }
        }
        synchronized(cache) {
            cache[key] = clock() to page
            while (cache.size > CACHE_MAX) cache.remove(cache.keys.first())
        }
        return page
    }

    companion object {
        private val SERIES_ID = Regex("^[1-9][0-9]{5,29}$")
        private const val CACHE_TTL_MS = 90_000L
        private const val CACHE_MAX = 32
        const val PAGE_SIZE = 20
        const val COMMENT_SOURCE = 4
        const val SERVER_CHANNEL = 18

        fun buildPayload(seriesId: String, cursor: String = ""): JSONObject =
            JSONObject()
                .put("comment_source", COMMENT_SOURCE)
                .put("server_channel", SERVER_CHANNEL)
                .put("group_id", seriesId)
                .put("group_type", 30)
                .put("comment_type", 4)
                .put("sort", 1)
                .put("need_count", true)
                .put("count", PAGE_SIZE)
                .put("cursor", cursor)
                .put("aid", 8662)
                .put("compliance_status", 0)
                .put(
                    "business_param",
                    JSONObject().put("book_id", seriesId).put("req_type", 0),
                )

        fun parse(result: JSONObject, seriesId: String, cursor: String): SeriesReviewPage {
            require(result.optInt("code", -1) == 0) { "剧评接口未返回成功数据" }
            val previous = EpisodeComments.validateCursor(cursor)
            val data = result.getJSONObject("data")
            val info = data.getJSONObject("common_list_info")
            val more = info.getBoolean("has_more")
            val next = info.optString("cursor")
            if (more) {
                require(next != cursor && EpisodeComments.validateCursor(next) > previous) {
                    "剧评游标未推进"
                }
            }
            val rows = data.optJSONArray("data_list") ?: JSONArray()
            val items = mutableListOf<SeriesReview>()
            val seen = mutableSetOf<String>()
            for (i in 0 until minOf(rows.length(), 100)) {
                val row = rows.optJSONObject(i)?.optJSONObject("comment") ?: continue
                val common = row.optJSONObject("common") ?: continue
                val expand = row.optJSONObject("expand") ?: continue
                val groupOk = common.optString("group_id").let { it.isBlank() || it == seriesId }
                val bookOk = expand.optString("book_id").let { it.isBlank() || it == seriesId }
                if (!groupOk || !bookOk) continue
                if (common.optInt("status", -1) != 1) continue
                val id = row.optString("comment_id").take(120)
                val content = EpisodeComments.sanitizeText(
                    common.optJSONObject("content")?.optString("text").orEmpty(),
                )
                if (id.isBlank() || content.isBlank() || !seen.add(id)) continue
                val user = common.optJSONObject("user_info")?.optJSONObject("base_info")
                val rating = readRating(common, expand, row)
                items += SeriesReview(
                    id = id,
                    author = user?.optString("user_name").orEmpty().trim().take(200)
                        .ifBlank { "用户" },
                    content = content,
                    createdEpochSec = common.optLong("create_timestamp", 0).coerceAtLeast(0),
                    rating = rating,
                    avatarUrl = user?.optString("user_avatar").orEmpty()
                        .take(4_096)
                        .takeIf { it.startsWith("https://") }
                        .orEmpty(),
                )
                if (items.size >= PAGE_SIZE) break
            }
            return SeriesReviewPage(
                seriesId = seriesId,
                total = info.optLong("total", 0).coerceAtLeast(0),
                items = items,
                nextCursor = if (more) next else "",
                hasMore = more,
            )
        }

        private fun readRating(common: JSONObject, expand: JSONObject, row: JSONObject): Double {
            for (node in listOf(expand, common, row)) {
                for (key in listOf("score", "rating", "grade", "star_count", "comment_score")) {
                    val n = when (val raw = node.opt(key)) {
                        is Number -> raw.toDouble()
                        is String -> raw.toDoubleOrNull() ?: continue
                        else -> continue
                    }
                    if (n in 0.5..10.0) return n
                }
            }
            return 0.0
        }

        fun fakePage(seriesId: String = "1234567890123456789", page: Int = 0): SeriesReviewPage {
            val offset = page * PAGE_SIZE
            val items = (0 until PAGE_SIZE).map { i ->
                val n = offset + i + 1
                SeriesReview(
                    id = "fake-review-$n",
                    author = "观众$n",
                    content = "这是第 $n 条测试剧评，用于手表列表密度与分页滚动量测。",
                    createdEpochSec = 1_700_000_000L - n * 3_600L,
                    rating = if (n % 3 == 0) 9.0 else 0.0,
                )
            }
            val hasMore = page < 1
            return SeriesReviewPage(
                seriesId = seriesId,
                total = 28,
                items = items,
                nextCursor = if (hasMore) {
                    JSONObject()
                        .put("session_id", "fake-series-session")
                        .put("offset", offset + PAGE_SIZE)
                        .toString()
                } else {
                    ""
                },
                hasMore = hasMore,
            )
        }
    }
}
