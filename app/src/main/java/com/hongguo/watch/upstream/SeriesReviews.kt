// SPDX-License-Identifier: GPL-3.0-only
// Watch-side series 剧评：匿名只读；contour 对齐分集评论 list，group_id=seriesId。
// 条目复用 [EpisodeComment]，UI 与分集评论同一套（头像/表情/附图/日期/登录后赞）。
package com.hongguo.watch.upstream

import org.json.JSONArray
import org.json.JSONObject

data class SeriesReviewPage(
    val seriesId: String,
    val total: Long,
    val items: List<EpisodeComment>,
    val nextCursor: String,
    val hasMore: Boolean,
    /** true=本页来自分集评论兜底（整剧页为空时）。 */
    val fromEpisodeFallback: Boolean = false,
)

/**
 * 匿名只读整剧剧评。
 *
 * 对齐红果官方剧评协议：
 * `comment_source=1`（NovelBookComment）/ `server_channel=34`（NovelPlayletCommentInnerList）
 * / `group_type=1`（UgcRelativeType.Book）/ `comment_type=2`（UgcCommentGroupTypeOutter.Book），
 * `group_id=seriesId`。不再静默兜底第 1 集分集评论。
 */
class SeriesReviews(
    private val identityProvider: () -> RegisteredCommentIdentity,
    private val transport: CommentListTransport,
    @Suppress("UNUSED_PARAMETER")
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
        @Suppress("UNUSED_PARAMETER")
        fallbackEpisodeId: String = "",
    ): SeriesReviewPage {
        val series = seriesId.trim()
        require(SERIES_ID.matches(series))
        EpisodeComments.validateCursor(cursor)
        val identity = identityProvider()
        val authed = identity.cookies.keys.any { it.equals("sessionid", ignoreCase = true) }
        val key =
            "$series/${cursor.ifBlank { "_" }}" +
                if (authed) "/auth" else ""
        if (!authed) {
            synchronized(cache) {
                cache[key]
                    ?.takeIf { clock() - it.first in 0 until (UpstreamRoutes.limit("commentsTtlSec", CACHE_TTL_MS / 1000L) * 1000L) }
                    ?.let { return it.second }
            }
        }
        val payload = buildPayload(series, cursor)
        val root = transport.post(series, payload, identity)
        val page = parse(root, series, cursor)
        if (!authed) {
            synchronized(cache) {
                cache[key] = clock() to page
                while (cache.size > CACHE_MAX) cache.remove(cache.keys.first())
            }
        }
        return page
    }

    companion object {
        private val SERIES_ID = Regex("^[1-9][0-9]{5,29}$")
        private const val CACHE_TTL_MS = 90_000L
        private const val CACHE_MAX = 32
        const val PAGE_SIZE = 20
        const val COMMENT_SOURCE = 1
        const val SERVER_CHANNEL = 34
        const val GROUP_TYPE = 1
        const val COMMENT_TYPE = 2

        fun buildPayload(seriesId: String, cursor: String = ""): JSONObject =
            JSONObject()
                .put("comment_source", COMMENT_SOURCE)
                .put("server_channel", SERVER_CHANNEL)
                .put("group_id", seriesId)
                .put("group_type", GROUP_TYPE)
                .put("comment_type", COMMENT_TYPE)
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
            val items = mutableListOf<EpisodeComment>()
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
                val contentObj = common.optJSONObject("content")
                val rawText = contentObj?.optString("text").orEmpty()
                val stickerOnly = EpisodeComments.isStickerOnlyText(rawText)
                val media = EpisodeComments.parseMedia(contentObj, stickerOnly)
                val content =
                    if (stickerOnly) "" else EpisodeComments.sanitizeText(rawText)
                if (id.isBlank() ||
                    (content.isBlank() && media.images.isEmpty() && media.stickers.isEmpty()) ||
                    !seen.add(id)
                ) {
                    continue
                }
                val user = common.optJSONObject("user_info")?.optJSONObject("base_info")
                val digg =
                    row.optJSONObject("stat")?.optLong("digg_count", 0)?.coerceAtLeast(0) ?: 0L
                val flags = EpisodeComments.parseUserDiggFlags(row, common)
                items += EpisodeComment(
                    id = id,
                    author = user?.optString("user_name").orEmpty().trim().take(200)
                        .ifBlank { "用户" },
                    content = content,
                    createdEpochSec = common.optLong("create_timestamp", 0).coerceAtLeast(0),
                    avatarUrl = EpisodeComments.parseAvatarUrl(user),
                    images = media.images,
                    stickers = media.stickers,
                    diggCount = digg,
                    userDigged = flags.digged,
                    userDisliked = flags.disliked,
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

        fun fakePage(seriesId: String = "1234567890123456789", page: Int = 0): SeriesReviewPage {
            val offset = page * PAGE_SIZE
            val items = (0 until PAGE_SIZE).map { i ->
                val n = offset + i + 1
                EpisodeComment(
                    id = "fake-review-$n",
                    author = "观众$n",
                    content = "这是第 $n 条测试剧评，用于手表列表密度与分页滚动量测。[笑哭]",
                    createdEpochSec = 1_700_000_000L - n * 3_600L,
                    diggCount = if (n % 4 == 0) n.toLong() else 0L,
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
