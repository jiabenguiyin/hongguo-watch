// SPDX-License-Identifier: GPL-3.0-only
// Ported/adapted from N3urda/hongguoTV TimedComments (GPL-3.0-only). Watch-side: reuse
// registered device + Signer; anonymous read-only timeline comments (comment_source=601).
package com.hongguo.watch.upstream

import org.json.JSONArray
import org.json.JSONObject

/** 片内时间轴弹幕条目（只读）。 */
data class DanmakuItem(
    val id: String,
    val text: String,
    val timeMs: Long,
)

/** 一次窗口拉取结果。 */
data class DanmakuWindow(
    val seriesId: String,
    val episodeId: String,
    val startMs: Long,
    val nextMs: Long,
    val items: List<DanmakuItem>,
    val nextCursor: String,
    val hasMore: Boolean,
    val rawCount: Int = 0,
)

/** 登记身份不可用时，禁止退回固定占位设备发请求。 */
class DanmakuIdentityException(message: String) : IllegalStateException(message)

/**
 * 匿名只读时间轴弹幕。无账号、无写接口。
 *
 * [identityProvider] 必须返回已登记 `device_id`/`iid`（及可选 cookies）；失败应抛
 * [DanmakuIdentityException]，调用方不得静默降级到 VendorConstants 占位身份。
 */
class TimedComments(
    private val identityProvider: () -> RegisteredCommentIdentity,
    private val transport: CommentListTransport,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val cache = linkedMapOf<String, Pair<Long, DanmakuWindow>>()

    fun clearCache() = synchronized(cache) { cache.clear() }

    fun read(
        seriesId: String,
        episodeId: String,
        startMs: Long,
        durationMs: Long,
        cursor: String = "",
    ): DanmakuWindow {
        require(SERIES_ID.matches(seriesId) && SERIES_ID.matches(episodeId))
        require(startMs >= 0 && durationMs > startMs && durationMs <= 86_400_000)
        require(cursor.length <= 16_384)
        val key = "$seriesId/$episodeId/$startMs/$durationMs/$cursor"
        synchronized(cache) {
            cache[key]
                ?.takeIf { clock() - it.first in 0 until (UpstreamRoutes.limit("danmakuTtlSec", CACHE_TTL_MS / 1000L) * 1000L) }
                ?.let { return it.second }
        }
        val identity = identityProvider()
        val payload = buildPayload(seriesId, episodeId, startMs, durationMs, cursor)
        val root = transport.post(episodeId, payload, identity)
        val window = parse(root, seriesId, episodeId, startMs, durationMs)
        synchronized(cache) {
            cache[key] = clock() to window
            while (cache.size > CACHE_MAX) cache.remove(cache.keys.first())
        }
        return window
    }

    companion object {
        private val SERIES_ID = Regex("^[1-9][0-9]{5,29}$")
        private const val CACHE_TTL_MS = 60_000L
        private const val CACHE_MAX = 64
        internal const val WINDOW_ITEM_LIMIT = 90
        /** 手表绘制预算：单条文案上限（TV 180）。 */
        const val MAX_TEXT_LEN = 120
        const val COMMENT_SOURCE = 601
        const val SERVER_CHANNEL = 1000

        fun buildPayload(
            seriesId: String,
            episodeId: String,
            startMs: Long,
            durationMs: Long,
            cursor: String = "",
        ): JSONObject =
            JSONObject()
                .put("comment_source", COMMENT_SOURCE)
                .put("server_channel", SERVER_CHANNEL)
                .put("group_id", episodeId)
                .put("group_type", 30)
                .put("comment_type", 20)
                .put("sort", 1)
                .put("count", WINDOW_ITEM_LIMIT)
                .put("cursor", cursor)
                .put("aid", 8662)
                .put("compliance_status", 0)
                .put(
                    "business_param",
                    JSONObject()
                        .put("book_id", seriesId)
                        .put("start_offset_time", startMs)
                        .put("playlet_item_duration", durationMs)
                        .put("need_danmaku_guide_type", JSONArray(listOf(1, 3, 4, 2))),
                )

        fun parse(
            result: JSONObject,
            seriesId: String,
            episodeId: String,
            startMs: Long,
            durationMs: Long,
        ): DanmakuWindow {
            require(result.has("code") && result.getInt("code") == 0) { "弹幕接口未返回成功数据" }
            val data = result.getJSONObject("data")
            val next = data.getJSONObject("extra").getLong("next_query_danmaku_list_time")
            require(next > startMs && next <= 86_400_000) { "弹幕时间段无效" }
            val end = minOf(next, durationMs)
            val atEnd = next >= durationMs
            val items = mutableListOf<DanmakuItem>()
            val seen = mutableSetOf<String>()
            val rows = data.optJSONArray("data_list") ?: JSONArray()
            for (i in 0 until minOf(rows.length(), 300)) {
                val comment = rows.optJSONObject(i)?.optJSONObject("comment") ?: continue
                val common = comment.optJSONObject("common") ?: continue
                val expand = comment.optJSONObject("expand") ?: continue
                if (common.optString("group_id") != episodeId || common.optInt("status", -1) != 1) {
                    continue
                }
                val time = expand.optLong("offset_time", -1)
                if (time < startMs || time >= end) continue
                val id = comment.optString("comment_id").take(120)
                val text = sanitizeText(common.optJSONObject("content")?.optString("text").orEmpty())
                if (id.isBlank() || text.isBlank() || !seen.add(id)) continue
                items += DanmakuItem(id = id, text = text, timeMs = time)
                if (items.size >= WINDOW_ITEM_LIMIT) break
            }
            val continuation = data.optJSONObject("common_list_info")
            return DanmakuWindow(
                seriesId = seriesId,
                episodeId = episodeId,
                startMs = startMs,
                nextMs = end,
                items = items.sortedBy { it.timeMs },
                nextCursor = if (atEnd) "" else continuation?.optString("cursor").orEmpty(),
                hasMore = !atEnd && (continuation?.optBoolean("has_more", false) ?: false),
                rawCount = rows.length(),
            )
        }

        /**
         * 保留 `[笑哭]` 短码，交给弹幕 Overlay 的 [com.hongguo.watch.ui.CommentEmoji]
         * 渲官方贴图；不再提前展开成系统 Unicode（避免默认表情脸）。
         */
        fun sanitizeText(raw: String): String =
            raw.replace(Regex("[\\p{Cc}\\u2028\\u2029\\uFFFC]"), " ")
                .replace(Regex("\\s{2,}"), " ")
                .trim()
                .take(MAX_TEXT_LEN)
    }
}

/** 已登记匿名设备（弹幕读接口禁止占位身份）。 */
data class RegisteredCommentIdentity(
    val deviceId: String,
    val installId: String,
    val cookies: Map<String, String> = emptyMap(),
    val versionCode: String = ContentProfile.COMMENTS.current().versionCode,
    val versionName: String = ContentProfile.COMMENTS.current().versionName,
)

fun interface CommentListTransport {
    fun post(episodeId: String, payload: JSONObject, identity: RegisteredCommentIdentity): JSONObject
}

/** 按服务端实际覆盖区间补齐缺口，不假定固定 30s。 */
object TimedCommentWindows {
    /** 提前预取下一时间窗的余量（25s），减少切窗/弱网时弹幕迟到半路刷出。 */
    const val PREFETCH_AHEAD_MS = 25_000L

    fun next(pages: List<DanmakuWindow>, position: Long, duration: Long, speed: Float = 1f): Long? {
        // 续播或拖动时先覆盖当前进度，避免先等一个已经播完的窗口。
        val current = position.coerceAtLeast(0L)
        if (current >= duration) return null
        var cursor = current / 30_000 * 30_000
        for (page in pages) {
            if (page.startMs <= current && page.nextMs > cursor) cursor = page.nextMs
        }
        // 高倍速时也给弱网留出加载时间，最多预取 60 秒的视频内容。
        val ahead = (PREFETCH_AHEAD_MS * speed.coerceAtLeast(1f)).toLong().coerceAtMost(60_000L)
        val until = minOf(duration, current + ahead)
        while (cursor < until) {
            val start = cursor
            for (page in pages) {
                if (page.startMs <= cursor && page.nextMs > cursor) cursor = page.nextMs
            }
            if (start == cursor) return cursor
        }
        return null
    }
}
