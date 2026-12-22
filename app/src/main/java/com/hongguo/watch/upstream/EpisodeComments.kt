// SPDX-License-Identifier: GPL-3.0-only
// Ported/adapted from N3urda/hongguoTV AppCommentPages (GPL-3.0-only). Watch-side:
// reuse registered device + Signer; anonymous read-only episode comments (comment_source=4).
package com.hongguo.watch.upstream

import org.json.JSONArray
import org.json.JSONObject

/** 评论附图：列表用缩略图，点按看原图/大图。 */
data class EpisodeCommentImage(
    val thumbUrl: String,
    val fullUrl: String,
)

/** 分集/剧评评论条目。赞/踩写入走登录态 `novel_comment/digg`。 */
data class EpisodeComment(
    val id: String,
    val author: String,
    val content: String,
    /** Unix 秒；0 表示未知。 */
    val createdEpochSec: Long,
    /** https 头像。 */
    val avatarUrl: String = "",
    /** 用户附图（非表情贴纸）；缩略图 + 点按全屏。 */
    val images: List<EpisodeCommentImage> = emptyList(),
    /** 官方 CDN 表情贴纸图（正文仅为 `[表情]` 时由 image_data_list 提供）。 */
    val stickers: List<EpisodeCommentImage> = emptyList(),
    /** 点赞数。 */
    val diggCount: Long = 0,
    /** 当前账号是否已赞（列表 `user_digged` / `user_digg`）。 */
    val userDigged: Boolean = false,
    /** 当前账号是否已踩（列表 `user_dislike`；无独立写接口时本地也可切换）。 */
    val userDisliked: Boolean = false,
)

/** 一页评论（默认 ≤20）。 */
data class EpisodeCommentPage(
    val seriesId: String,
    val episodeId: String,
    val total: Long,
    val items: List<EpisodeComment>,
    val nextCursor: String,
    val hasMore: Boolean,
)

/**
 * 匿名只读分集评论分页。无账号、无写接口。
 *
 * [identityProvider] 必须返回已登记 `device_id`/`iid`；失败抛 [DanmakuIdentityException]。
 */
class EpisodeComments(
    private val identityProvider: () -> RegisteredCommentIdentity,
    private val transport: CommentListTransport,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val cache = linkedMapOf<String, Pair<Long, EpisodeCommentPage>>()

    fun clearCache() = synchronized(cache) { cache.clear() }

    fun clearEpisode(seriesId: String, episodeId: String) = synchronized(cache) {
        val prefix = "${seriesId.trim()}/${episodeId.trim()}/"
        val keys = cache.keys.filter { it.startsWith(prefix) }
        keys.forEach { cache.remove(it) }
    }

    fun read(
        seriesId: String,
        episodeId: String,
        cursor: String = "",
    ): EpisodeCommentPage {
        val series = seriesId.trim()
        val episode = episodeId.trim()
        require(SERIES_ID.matches(series) && SERIES_ID.matches(episode))
        validateCursor(cursor)
        val identity = identityProvider()
        // 登录态列表带 user_digged：勿复用游客缓存。
        val authed = identity.cookies.keys.any { it.equals("sessionid", ignoreCase = true) }
        val key = "$series/$episode/$cursor" + if (authed) "/auth" else ""
        if (!authed) {
            synchronized(cache) {
                cache[key]
                    ?.takeIf { clock() - it.first in 0 until (UpstreamRoutes.limit("commentsTtlSec", CACHE_TTL_MS / 1000L) * 1000L) }
                    ?.let { return it.second }
            }
        }
        val payload = buildPayload(series, episode, cursor)
        val root = transport.post(episode, payload, identity)
        val page = parse(root, series, episode, cursor)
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
        private const val CACHE_MAX = 48
        const val MAX_TEXT_LEN = 2_000
        const val PAGE_SIZE = 20
        const val COMMENT_SOURCE = 4
        const val SERVER_CHANNEL = 18
        const val MAX_IMAGES_PER_COMMENT = 9
        private val STICKER_ONLY = Regex("""^(?:\[[^\[\]]+\])+$""")
        private val THUMB_KEYS =
            listOf(
                "thumb_url",
                "dynamic_url",
                "web_uri",
                "web_url",
                "expand_web_url",
                "url",
                "origin_url",
            )
        private val FULL_KEYS =
            listOf(
                "origin_url",
                "expand_web_url",
                "web_url",
                "url",
                "web_uri",
                "dynamic_url",
                "thumb_url",
            )

        fun buildPayload(
            seriesId: String,
            episodeId: String,
            cursor: String = "",
        ): JSONObject =
            JSONObject()
                .put("comment_source", COMMENT_SOURCE)
                .put("server_channel", SERVER_CHANNEL)
                .put("group_id", episodeId)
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

        fun validateCursor(cursor: String): Long {
            require(cursor.length <= 8_192)
            if (cursor.isBlank()) return 0
            val data = JSONObject(cursor)
            require(data.getString("session_id").length in 1..200)
            return data.getLong("offset").also { require(it >= 0 && it <= 10_000_000) }
        }

        fun parse(
            result: JSONObject,
            seriesId: String,
            episodeId: String,
            cursor: String,
        ): EpisodeCommentPage {
            require(result.optInt("code", -1) == 0) { "评论接口未返回成功数据" }
            val previous = validateCursor(cursor)
            val data = result.getJSONObject("data")
            val info = data.getJSONObject("common_list_info")
            val more = info.getBoolean("has_more")
            val next = info.optString("cursor")
            if (more) {
                require(next != cursor && validateCursor(next) > previous) { "评论游标未推进" }
            }
            val rows = data.optJSONArray("data_list") ?: JSONArray()
            val items = mutableListOf<EpisodeComment>()
            val seen = mutableSetOf<String>()
            for (i in 0 until minOf(rows.length(), 100)) {
                val row = rows.optJSONObject(i)?.optJSONObject("comment") ?: continue
                val common = row.optJSONObject("common") ?: continue
                val expand = row.optJSONObject("expand") ?: continue
                require(
                    common.optString("group_id") == episodeId &&
                        expand.optString("book_id") == seriesId,
                ) { "评论剧集或分集不匹配" }
                if (common.optInt("status", -1) != 1) continue
                val id = row.optString("comment_id").take(120)
                val contentObj = common.optJSONObject("content")
                val rawText = contentObj?.optString("text").orEmpty()
                val stickerOnly = isStickerOnlyText(rawText)
                val media = parseMedia(contentObj, stickerOnly)
                val content = if (stickerOnly) "" else sanitizeText(rawText)
                if (id.isBlank() ||
                    (content.isBlank() && media.images.isEmpty() && media.stickers.isEmpty()) ||
                    !seen.add(id)
                ) {
                    continue
                }
                val user = common.optJSONObject("user_info")?.optJSONObject("base_info")
                val avatar = parseAvatarUrl(user)
                val digg =
                    row.optJSONObject("stat")?.optLong("digg_count", 0)?.coerceAtLeast(0) ?: 0L
                val flags = parseUserDiggFlags(row, common)
                items += EpisodeComment(
                    id = id,
                    author = user?.optString("user_name").orEmpty().trim().take(200)
                        .ifBlank { "用户" },
                    content = content,
                    createdEpochSec = common.optLong("create_timestamp", 0).coerceAtLeast(0),
                    avatarUrl = avatar,
                    images = media.images,
                    stickers = media.stickers,
                    diggCount = digg,
                    userDigged = flags.digged,
                    userDisliked = flags.disliked,
                )
                if (items.size >= PAGE_SIZE) break
            }
            return EpisodeCommentPage(
                seriesId = seriesId,
                episodeId = episodeId,
                total = info.optLong("total", 0).coerceAtLeast(0),
                items = items,
                nextCursor = if (more) next else "",
                hasMore = more,
            )
        }

        /**
         * 保留 `[笑哭]` 短码给评论区 / 弹幕 [com.hongguo.watch.ui.CommentEmoji] 渲官方贴图；
         * 不做 Unicode 替换。
         */
        fun sanitizeText(raw: String): String =
            raw.replace(Regex("[\\p{Cc}\\u2028\\u2029\\uFFFC]"), " ")
                .replace(Regex("\\s{2,}"), " ")
                .trim()
                .take(MAX_TEXT_LEN)

        fun isStickerOnlyText(rawText: String): Boolean {
            val compact = rawText.replace(Regex("\\s+"), "")
            return compact.isNotEmpty() && STICKER_ONLY.matches(compact)
        }

        /**
         * 从 `comment.common.content.image_data_list` 取图。
         * 正文仅为 `[表情]` → 官方 CDN 贴纸；否则为用户附图。
         */
        fun parseMedia(
            content: JSONObject?,
            stickerOnly: Boolean,
        ): CommentMedia {
            if (content == null) return CommentMedia()
            val objs = imageObjects(content)
            if (objs.isEmpty()) return CommentMedia()
            val out = ArrayList<EpisodeCommentImage>(minOf(objs.size, MAX_IMAGES_PER_COMMENT))
            val seen = mutableSetOf<String>()
            for (obj in objs) {
                if (out.size >= MAX_IMAGES_PER_COMMENT) break
                val thumb = pickHttps(obj, THUMB_KEYS, preferNonHeic = true) ?: continue
                val full = pickHttps(obj, FULL_KEYS, preferNonHeic = true) ?: thumb
                val key = "$thumb|$full"
                if (!seen.add(key)) continue
                out += EpisodeCommentImage(thumbUrl = thumb, fullUrl = full)
            }
            return if (stickerOnly) {
                CommentMedia(stickers = out)
            } else {
                CommentMedia(images = out)
            }
        }

        /** @deprecated 用 [parseMedia]；保留给旧测。 */
        fun parseImages(content: JSONObject?, rawText: String): List<EpisodeCommentImage> =
            parseMedia(content, isStickerOnlyText(rawText)).images

        data class CommentMedia(
            val images: List<EpisodeCommentImage> = emptyList(),
            val stickers: List<EpisodeCommentImage> = emptyList(),
        )

        private fun imageObjects(content: JSONObject): List<JSONObject> {
            val list = content.opt("image_data_list") ?: return emptyList()
            val raw =
                when (list) {
                    is JSONArray -> list
                    is JSONObject -> {
                        val nested = list.opt("image_data")
                        when (nested) {
                            is JSONArray -> nested
                            else -> {
                                val values = JSONArray()
                                for (key in list.keys()) {
                                    list.optJSONObject(key)?.let { values.put(it) }
                                }
                                values
                            }
                        }
                    }
                    else -> return emptyList()
                }
            return (0 until minOf(raw.length(), 24)).mapNotNull { raw.optJSONObject(it) }
        }

        private fun pickHttps(
            obj: JSONObject,
            keys: List<String>,
            preferNonHeic: Boolean = false,
        ): String? {
            var heicFallback: String? = null
            fun consider(raw: String): String? {
                if (!raw.startsWith("https://")) return null
                if (!preferNonHeic || !looksHeic(raw)) return raw
                if (heicFallback == null) heicFallback = raw
                return null
            }
            for (key in keys) {
                consider(cleanUrl(obj.optString(key)).take(4_096))?.let { return it }
                val arr = obj.optJSONArray(key) ?: continue
                for (i in 0 until minOf(arr.length(), 8)) {
                    val nested = arr.optJSONObject(i)
                    val fromNested =
                        nested?.let {
                            cleanUrl(
                                it.optString("url")
                                    .ifBlank { it.optString("url_list") },
                            ).take(4_096)
                        }.orEmpty()
                    consider(fromNested)?.let { return it }
                    consider(cleanUrl(arr.optString(i)).take(4_096))?.let { return it }
                }
            }
            val urlList = obj.optJSONArray("url_list")
            if (urlList != null) {
                for (i in 0 until minOf(urlList.length(), 8)) {
                    consider(cleanUrl(urlList.optString(i)).take(4_096))?.let { return it }
                }
            }
            return heicFallback
        }

        private fun looksHeic(url: String): Boolean =
            url.contains(".heic", ignoreCase = true) ||
                url.contains(".heif", ignoreCase = true)

        /** 评论/剧评头像常返回 http:// 或 .heic；优先非 heic，并把 http:// 升成 https://。 */
        fun parseAvatarUrl(baseInfo: JSONObject?): String {
            if (baseInfo == null) return ""
            val candidates = listOf(
                baseInfo.optString("expand_user_avatar"),
                baseInfo.optString("user_avatar"),
            ).mapNotNull { raw ->
                val cleaned = cleanUrl(raw).take(4_096)
                when {
                    cleaned.startsWith("https://", ignoreCase = true) -> cleaned
                    cleaned.startsWith("http://", ignoreCase = true) ->
                        "https://" + cleaned.substring(7)
                    else -> null
                }
            }
            return candidates.firstOrNull { !looksHeic(it) }
                ?: candidates.firstOrNull().orEmpty()
        }

        data class UserDiggFlags(val digged: Boolean, val disliked: Boolean)

        /** 从 comment / common / user_action 宽松读出当前账号赞踩态。 */
        fun parseUserDiggFlags(row: JSONObject, common: JSONObject? = null): UserDiggFlags {
            val sources =
                listOfNotNull(
                    row,
                    common,
                    row.optJSONObject("stat"),
                    row.optJSONObject("user_action"),
                    common?.optJSONObject("user_action"),
                    row.optJSONObject("expand"),
                    common?.optJSONObject("expand"),
                )
            fun truthy(obj: JSONObject, vararg keys: String): Boolean {
                for (key in keys) {
                    if (!obj.has(key)) continue
                    when (val v = obj.opt(key)) {
                        is Boolean -> if (v) return true
                        is Number -> if (v.toInt() != 0) return true
                        is String -> {
                            val t = v.trim()
                            if (t == "1" || t.equals("true", ignoreCase = true)) return true
                        }
                    }
                }
                return false
            }
            var digged = false
            var disliked = false
            for (src in sources) {
                if (truthy(src, "user_digged", "user_digg", "has_digg", "is_digg")) digged = true
                if (truthy(src, "user_dislike", "user_disliked", "has_dislike", "is_dislike")) {
                    disliked = true
                }
            }
            return UserDiggFlags(digged = digged, disliked = disliked)
        }

        /** 布局量测 / 单测用假数据；不进 APK 密钥，不含真实身份。 */
        fun fakePage(
            seriesId: String = "1234567890123456789",
            episodeId: String = "2345678901234567890",
            page: Int = 0,
        ): EpisodeCommentPage {
            val offset = page * PAGE_SIZE
            val items = (0 until PAGE_SIZE).map { i ->
                val n = offset + i + 1
                val images =
                    if (n % 5 == 0) {
                        listOf(
                            EpisodeCommentImage(
                                thumbUrl = "https://p3-novel.byteimg.com/comment-thumb-$n.webp",
                                fullUrl = "https://p3-novel.byteimg.com/comment-full-$n.webp",
                            ),
                        )
                    } else {
                        emptyList()
                    }
                val stickers =
                    if (n % 7 == 0) {
                        listOf(
                            EpisodeCommentImage(
                                thumbUrl = "https://p3-novel.byteimg.com/sticker-$n.webp",
                                fullUrl = "https://p3-novel.byteimg.com/sticker-$n.webp",
                            ),
                        )
                    } else {
                        emptyList()
                    }
                EpisodeComment(
                    id = "fake-$n",
                    author = "观众$n",
                    content =
                        when {
                            stickers.isNotEmpty() -> ""
                            images.isEmpty() ->
                                "这是第 $n 条测试评论，用于手表列表密度与分页滚动量测。[笑哭]"
                            else -> "第 $n 条带附图的测试评论。[赞]"
                        }.let { if (stickers.isNotEmpty()) "" else sanitizeText(it) },
                    createdEpochSec = 1_700_000_000L - n * 3_600L,
                    avatarUrl =
                        if (n % 3 == 0) {
                            "https://p3-novel.byteimg.com/avatar-$n.webp"
                        } else {
                            ""
                        },
                    images = images,
                    stickers = stickers,
                    diggCount = if (n % 4 == 0) n.toLong() else 0L,
                )
            }
            val hasMore = page < 2
            return EpisodeCommentPage(
                seriesId = seriesId,
                episodeId = episodeId,
                total = 55,
                items = items,
                nextCursor = if (hasMore) {
                    JSONObject()
                        .put("session_id", "fake-session")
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

/** 相对时间 / 官方式日期文案（手表列表）；纯函数便于单测。 */
object RelativeCommentTime {
    fun format(epochSec: Long, nowMs: Long = System.currentTimeMillis()): String {
        if (epochSec <= 0L) return ""
        val diff = ((nowMs / 1_000L) - epochSec).coerceAtLeast(0L)
        return when {
            diff < 60L -> "刚刚"
            diff < 3_600L -> "${diff / 60L}分钟前"
            diff < 86_400L -> "${diff / 3_600L}小时前"
            diff < 86_400L * 30L -> "${diff / 86_400L}天前"
            else -> {
                val days = diff / 86_400L
                if (days < 365L) "${days / 30L}个月前" else "${days / 365L}年前"
            }
        }
    }

    /** 官方评论区常见 `MM-dd`（本地时区）。 */
    fun formatMonthDay(epochSec: Long): String {
        if (epochSec <= 0L) return ""
        val cal = java.util.Calendar.getInstance()
        cal.timeInMillis = epochSec * 1_000L
        val m = cal.get(java.util.Calendar.MONTH) + 1
        val d = cal.get(java.util.Calendar.DAY_OF_MONTH)
        return "%02d-%02d".format(m, d)
    }
}
