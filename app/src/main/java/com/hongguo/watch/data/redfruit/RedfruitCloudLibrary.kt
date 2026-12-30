// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.data.redfruit

import com.hongguo.watch.data.CoverUrls
import com.hongguo.watch.data.ViewingInterests
import com.hongguo.watch.data.ViewingInterestPage
import com.hongguo.watch.data.reader.Novel
import com.hongguo.watch.data.reader.ReadingCursor
import com.hongguo.watch.data.reader.ReadingSync
import com.hongguo.watch.upstream.objects
import com.hongguo.watch.data.db.FavoriteEntity
import com.hongguo.watch.data.db.WatchHistoryEntity
import com.hongguo.watch.data.model.SeriesSource
import com.hongguo.watch.upstream.Signer
import com.hongguo.watch.upstream.VendorConstants
import com.hongguo.watch.upstream.str
import java.io.IOException
import java.math.BigInteger
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Authenticator
import okhttp3.Call
import okhttp3.Callback
import okhttp3.CookieJar
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

internal data class RedfruitCloudProfile(
    val id: String,
    val name: String,
    internal val shelfUserId: String?,
    /** HTTPS 头像；空表示沿用品牌占位图。 */
    val avatarUrl: String = "",
)

/**
 * 官方追更条目（`chase_book/list` / `bookshelf/chase_book`）。
 * [episodeCount] 为当前总集；[lastSerialCount] 对齐官方本地 `last_serial_count`。
 */
internal data class RedfruitChaseBook(
    val seriesId: String,
    val seriesTitle: String,
    val cover: String,
    val episodeCount: Int,
    val lastSerialCount: Int,
    val isChasedUpdates: Boolean,
)

/** 官方「我的点赞」条目（`ugc/action/user/get`，action_type=Digg≈3）。 */
internal data class RedfruitLikedSeries(
    val seriesId: String,
    val seriesTitle: String,
    val cover: String,
    val episodeCount: Int,
    val likedAt: Long,
)

/**
 * 官方「预约」分页类别（DEX `SubscribeListTabType` + `MineReservationRepository`）。
 */
internal enum class RedfruitReservationTab(val tabType: Int, val isOnline: Boolean) {
    /** 我的预约 · 已上线（`MySubscribedClient=13, is_online=true`）。 */
    ONLINE(tabType = 13, isOnline = true),
    /** 我的预约 · 待上线（`MySubscribedClient=13, is_online=false`）。 */
    COMING(tabType = 13, isOnline = false),
    /** 新剧可预约广场（`NewSubscribable=2`）。 */
    DISCOVER(tabType = 2, isOnline = false),
    /** 精选可预约新剧（`EditorCanSubscribe=8`，广场空时降级）。 */
    EDITOR_DISCOVER(tabType = 8, isOnline = false),
    /** 我的页「新剧预约」红点未读摘要（`MySubscribeOnlineUnreadCount=11`）。 */
    ONLINE_UNREAD_SUMMARY(tabType = 11, isOnline = false),
}

/**
 * 官方「预约」条目（`GET /reading/user/subscribe/list/v1/`，`UserSubscribeItem`）。
 * [seriesId] 优先取上线后 `subscribe_data.series_id`，回退 `item_id`；
 * [subscribeItemId] 保留 `item_id` 供取消预约 / 删除记录接口使用。
 * [hotValue] / [hotText] 有真实字段才显示热度；[online] null 表示未知。
 */
internal data class RedfruitReservation(
    val seriesId: String,
    val seriesTitle: String,
    val cover: String,
    val episodeCount: Int,
    val hotValue: Long,
    val hotText: String,
    val online: Boolean?,
    val subscribedAt: Long,
    val subscribeItemId: String = seriesId,
    val itemType: Int = RedfruitCloudLibrary.DEFAULT_SUBSCRIBE_ITEM_TYPE,
    val hasSubscribed: Boolean = true,
    val description: String = "",
    val expectedPublishTimeSec: Long = 0L,
    val expectedText: String = "",
    val subInfo: String = "",
)

/**
 * 官方预约列表分页结果（`UserSubscribeData`）。
 */
internal data class RedfruitReservationPage(
    val items: List<RedfruitReservation>,
    val hasMore: Boolean,
    val nextOffset: Int,
    val sessionId: String,
    val onlineTotalCount: Int,
    val offlineTotalCount: Int,
    val onlineUnreadCountText: String,
    /** A page can be displayed even if a skipped row or broken cursor prevents proving absence. */
    val reliableForLookup: Boolean = true,
)

/**
 * 官方「收藏夹」（`/reading/distribution/bookshelf_folder/…`）。
 * 名称上限 15 个 UTF-16 码元；[published] 对齐 `is_publish`。
 */
internal data class RedfruitBookshelfFolder(
    val id: Long,
    val name: String,
    val itemCount: Int,
    val published: Boolean,
    val covers: List<String>,
)

/** 收藏夹内一条内容；短剧 [seriesId] 常与 [itemId] 相同。 */
internal data class RedfruitBookshelfFolderItem(
    val itemId: String,
    val seriesId: String,
    val title: String,
    val cover: String,
    val episodeCount: Int,
    val contentType: Int,
    val bookType: Int,
)

internal data class HistoryRead(
    val rows: List<WatchHistoryEntity>,
    val reported: Int,
    val received: Int,
    val pages: Int,
    val gaps: Boolean,
) {
    val partial get() = gaps || reported > received
}

internal class RedfruitCloudException(
    message: String,
    val authenticationRejected: Boolean = false,
    internal val httpStatus: Int? = null,
    internal val issue: SyncIssue? = null,
) : IOException(message)

/**
 * First-party account requests. The website's cookie jar and the playback client stay
 * separate. Account metadata follows the read API used by hongguo-drama and the list
 * shapes documented by hongguoTV and aston314/hongguo-tv. Writes are deliberately
 * single-shot; callers must verify a mutation with a later read before reporting it
 * as confirmed.
 */
internal class RedfruitCloudLibrary(
    client: OkHttpClient,
    private val device: suspend () -> Map<String, String>,
) {
    private val http = client.newBuilder()
        .cache(null)
        .cookieJar(CookieJar.NO_COOKIES)
        .followRedirects(false)
        .followSslRedirects(false)
        .authenticator(Authenticator.NONE)
        .proxyAuthenticator(Authenticator.NONE)
        .retryOnConnectionFailure(false)
        .callTimeout(18, TimeUnit.SECONDS)
        .build()

    private fun JSONObject.verifiedProfileId(): String {
        if (hasExplicitGuestState()) {
            throw RedfruitCloudException("红果账号会话已失效，请重新登录", authenticationRejected = true)
        }
        return validAccountId("biz_user_id")
            ?: validAccountId("user_id_str", "user_id", "uid")?.takeIf { confirmsLogin() }
            ?: throw RedfruitCloudException("红果尚未确认手机云端账号身份")
    }

    suspend fun profile(credentials: RedfruitCredentials): RedfruitCloudProfile {
        val data = request(credentials, "/reading/user/info/v1/").requireCloudData()
        val id = data.verifiedProfileId()
        val userId = data.validAccountId("user_id_str", "user_id", "uid")
        // user/info 实测字段优先 avatar_url / expand_avatar_url；basic_info 才是 user_avatar。
        var avatar = RedfruitProfileParser.avatarUrl(data)
        if (avatar.isBlank()) {
            val basic = runCatching {
                request(credentials, "/reading/user/basic_info/get/v1/").requireCloudData()
            }.getOrNull()
            if (basic != null) {
                avatar = RedfruitProfileParser.avatarUrl(basic)
            }
        }
        return RedfruitCloudProfile(
            id,
            data.firstText("user_name", "screen_name", "name").take(80).ifBlank { "红果用户" },
            userId ?: id,
            avatarUrl = avatar,
        )
    }

    /** Preference calls stay on the fixed account API, independent of the managed feed. */
    private suspend fun preferenceSnapshot(
        credentials: RedfruitCredentials, owner: String,
    ): Pair<JSONObject, ViewingInterests> {
        // The channel can change on the phone even while the watch session is still valid.
        require(owner.isNotBlank() && owner != "guest")
        val current = request(credentials, "/reading/user/info/v1/").requireCloudData()
        if (current.verifiedProfileId() != owner) {
            throw RedfruitCloudException("红果账号已变更，请重新登录")
        }
        val data = request(credentials, "/reading/user/preference/info/", CloudViewingInterests.query).requireCloudData()
        if (data.hasExplicitGuestState()) throw RedfruitCloudException("请重新登录红果账号")
        val value = CloudViewingInterests.parse(data, current.opt("gender")?.toString()?.toIntOrNull())
            ?: throw RedfruitCloudException("偏好数据暂时无法识别")
        return data to value
    }

    suspend fun viewingInterests(credentials: RedfruitCredentials, owner: String) =
        preferenceSnapshot(credentials, owner).second

    suspend fun viewingInterestPage(credentials: RedfruitCredentials, owner: String): ViewingInterestPage {
        val (data, value) = preferenceSnapshot(credentials, owner)
        return ViewingInterestPage(value, CloudViewingInterests.options(data))
    }

    suspend fun saveViewingInterests(
        credentials: RedfruitCredentials,
        owner: String,
        original: ViewingInterests,
        target: ViewingInterests,
        stillCurrent: suspend () -> Boolean,
    ): ViewingInterests {
        suspend fun checkOwner() {
            if (!stillCurrent()) throw kotlinx.coroutines.CancellationException("账号已切换")
        }
        checkOwner()
        val (data, before) = preferenceSnapshot(credentials, owner)
        if (!CloudViewingInterests.sameSelection(before, original)) {
            throw RedfruitCloudException("手机端偏好已更新，请先重新读取")
        }
        val labelsChanged = target.labels.keys != before.labels.keys || target.avoided != before.avoided
        val tags = if (labelsChanged) CloudViewingInterests.contentBody(data, target) else null
        checkOwner()
        // Neither operation is automatically retried. A partial write must be re-read.
        if (before.audience != target.audience) {
            request(credentials, "/reading/user/preference_settings/set_profile/v", emptyMap(),
                CloudViewingInterests.channelBody(target.audience).toString().toByteArray())
        }
        if (tags != null) {
            checkOwner()
            request(credentials, "/reading/user/preference/set/", emptyMap(), tags.toString().toByteArray())
        }
        repeat(3) { attempt ->
            if (attempt > 0) kotlinx.coroutines.delay(650L * attempt)
            checkOwner()
            val confirmed = viewingInterests(credentials, owner)
            checkOwner()
            if (CloudViewingInterests.sameSelection(confirmed, target)) return confirmed
        }
        throw RedfruitCloudException("云端尚未确认全部偏好，请重新读取")
    }

    suspend fun novelCatalog(credentials: RedfruitCredentials, path: String, params: Map<String, String>): JSONObject {
        require(path in setOf("search/tab/v", "directory/all_items/v", "bookmall/tab/v1/"))
        val args = if (path == "search/tab/v") params + ("user_is_login" to "1") else params
        return request(credentials, "/reading/bookapi/$path", args)
    }

    suspend fun deviceId(): String {
        val registered = device()
        return registered["device_id"]?.takeIf { it.isSeriesId() }
            ?: throw RedfruitCloudException("红果账号设备尚未注册")
    }

    /**
     * 通过官方 Passport 接口补查纯数字 64 位 `user_id`（`/reading/user/info/v1/` 返回的 `user_id`
     * 实际是 `encode_user_id` 编码串，不能直接用于 `/reading/crypt/registerkey`）。
     */
    suspend fun passportUserId(credentials: RedfruitCredentials): String? {
        val root = requestOnHost(
            credentials = credentials,
            origin = API_ORIGIN,
            host = API_HOST,
            path = PASSPORT_ACCOUNT_INFO_PATH,
            params = emptyMap(),
            body = null,
            validateCode = false,
        )
        if (root.optString("message") != "success") return null
        val data = root.optJSONObject("data") ?: return null
        val textId = data.optString("user_id_str").trim()
        val numericId = data.exactNumber("user_id").orEmpty()
        val resolved = textId.ifBlank { numericId }
        return resolved.takeIf { it.isSeriesId() }
    }

    suspend fun registerReaderKey(credentials: RedfruitCredentials, body: JSONObject): JSONObject =
        requestOnHost(
            credentials = credentials,
            origin = API_ORIGIN,
            host = API_HOST,
            path = READER_REGISTER_KEY_PATH,
            params = emptyMap(),
            body = body.toString().toByteArray(Charsets.UTF_8),
            validateCode = false,
        )

    suspend fun novelChapterFull(credentials: RedfruitCredentials, params: Map<String, String>): JSONObject =
        requestOnHost(
            credentials = credentials,
            origin = API_ORIGIN,
            host = API_HOST,
            path = READER_FULL_PATH,
            params = params,
            body = null,
            validateCode = false,
        )

    suspend fun readingProgress(credentials: RedfruitCredentials): List<ReadingCursor> {
        val root = request(credentials, "/reading/bookapi/read_progress/list/v1/",
            mapOf("book_types" to "0", "limit" to "50"))
        return ReadingSync.progress(root)
    }

    fun novelRecords(credentials: RedfruitCredentials) = NovelCloudRecords { path, params, body ->
        request(credentials, path, params, body)
    }

    suspend fun readingShelf(credentials: RedfruitCredentials): List<Novel> {
        val root = request(credentials, "/reading/bookapi/bookshelf/list/v1/", mapOf("server_time" to "0"))
        val ids = ReadingSync.textIds(root)
        val resolved = novelDetails(credentials, ids)
        return ids.map { id -> resolved[id] ?: Novel(id, "云端书籍 · " + id.takeLast(6)) }
    }

    suspend fun novelDetails(credentials: RedfruitCredentials, ids: List<String>): Map<String, Novel> {
        val resolved = linkedMapOf<String, Novel>()
        // Load the most recent covers only. Older items can still open their own catalog by ID.
        for (batch in ids.take(60).chunked(20)) {
            val details = try {
                request(credentials, "/reading/bookapi/multi-detail/v1/",
                    mapOf("book_id" to batch.joinToString(","), "book_type" to "0"))
            } catch (_: IOException) { break }
            for (row in details.optJSONArray("data")?.objects().orEmpty()) {
                val book = ReadingSync.parseBook(row) ?: continue
                if (book.id in batch) resolved[book.id] = book
            }
        }
        return resolved
    }

    suspend fun uploadReadingProgress(credentials: RedfruitCredentials, cursor: ReadingCursor) {
        request(credentials, "/reading/bookapi/read_progress/upload/v1/", emptyMap(), cursor.payload())
    }

    suspend fun addReadingBook(credentials: RedfruitCredentials, book: Novel) {
        require(Novel.ID.matches(book.id))
        val item = JSONObject().put("book_id", book.id).put("book_type", 0).put("book_name", book.title)
            .put("modify_time", System.currentTimeMillis()/1000)
        val payload = JSONObject().put("add_book_source", 0).put("book_id", JSONArray().put(book.id))
            .put("identify_data", JSONArray().put(item))
        val answer = request(credentials, "/reading/bookapi/bookshelf/add/v1/", emptyMap(), payload.toString().toByteArray())
        if ((answer.optJSONArray("retryable_identify_data")?.length() ?: 0) > 0) {
            throw RedfruitCloudException("红果书架暂未确认，请稍后重试")
        }
    }

    suspend fun history(credentials: RedfruitCredentials): List<WatchHistoryEntity> =
        historyRead(credentials).rows

    suspend fun historyRead(credentials: RedfruitCredentials): HistoryRead {
        var reported = 0
        var received = 0
        var gaps = false
        val rowsBySeries = linkedMapOf<String, WatchHistoryEntity>()
        val seenPages = mutableSetOf<List<String>>()
        var offset = 0
        repeat(MAX_HISTORY_PAGES) { pageIndex ->
            val data = requestVariants(
                credentials,
                listOf(
                    "/reading/bookapi/read_history/list/v1/",
                    "/reading/bookapi/read_history/list/v",
                ),
                mapOf(
                    "limit" to "0",
                    "offset" to offset.toString(),
                    "book_type" to "2",
                    "full_field" to "true",
                    "query_soft_deleted" to "false",
                    "last_min_read_timestamp_ms" to "0",
                    "is_first_load" to (offset == 0).toString(),
                ),
            ).requireCloudData()
            val page = data.requiredArray("data_list", "云端观看历史", PAGE_ROWS_LIMIT)
            val history = parseHistory(page)
            if (history.isNotEmpty() && !seenPages.add(history.map { it.seriesId })) {
                throw RedfruitCloudException("红果返回了重复的历史分页，请稍后重试")
            }
            for (row in history) {
                val previous = rowsBySeries[row.seriesId]
                if (previous == null || RedfruitSyncPolicy.compareProgress(row, previous) > 0) {
                    rowsBySeries[row.seriesId] = row
                }
            }
            val suggestedOffset = data.exactNumber("next_offset")?.toIntOrNull()
            val count = page.length()
            received += count
            reported = maxOf(reported, data.optInt("total", 0))
            // A rounded cursor on the last page alone doesn't imply lost rows if totals match.
            val more = data.booleanValue("has_more")
            val skipped = suggestedOffset != null && suggestedOffset.toLong() > offset.toLong() + count
            if (skipped && (more || reported == 0 || reported != received)) gaps = true
            if (!more) {
                return HistoryRead(rowsBySeries.values.sortedByDescending { it.updatedAt },
                    reported, received, pageIndex + 1, gaps)
            }
            if (count == 0) throw RedfruitCloudException("云端观看历史分页未完整返回")
            // Older history responses omit the next offset even when reporting more pages.
            offset = suggestedOffset?.takeIf { it > offset } ?: (offset + page.length())
        }
        throw RedfruitCloudException("云端观看历史超过本次读取范围")
    }

    suspend fun favorites(
        credentials: RedfruitCredentials,
        profile: RedfruitCloudProfile,
        fetchMissingDetails: Boolean = true,
    ): List<FavoriteEntity> {
        val shelfUserId = profile.shelfUserId ?: throw RedfruitCloudException("红果云端收藏账号未确认")
        val payload = try {
            requestVariants(
                credentials,
                listOf(
                    "/reading/bookapi/bookshelf/video/list/v1/",
                    "/reading/bookapi/bookshelf/video/list/v",
                ),
                mapOf("target_user_id" to shelfUserId),
            )
        } catch (error: RedfruitCloudException) {
            if (error.httpStatus != 404 && error.httpStatus != 405) throw error
            requestVariants(
                credentials,
                listOf(
                    "/reading/bookapi/bookshelf/video/info/v1/",
                    "/reading/bookapi/bookshelf/video/info/v",
                ),
            )
        }
        val rows = payload.requireCloudData()
            .requiredArray("video_shelf_info", "云端收藏", MAX_FAVORITE_ROWS, nullMeansEmpty = true)
        val favorites = parseFavorites(rows)
        if (!fetchMissingDetails) return favorites
        val missing = favorites.filter { it.seriesTitle.isBlank() }.take(MAX_FAVORITE_DETAILS)
        val details = favoriteDetails(credentials, missing.map { it.seriesId })
        return favorites.map { row ->
            val detail = details[row.seriesId]
            row.copy(
                seriesTitle = row.seriesTitle.ifBlank { detail?.title.orEmpty().ifBlank { "剧集 ${row.seriesId}" } },
                cover = row.cover.ifBlank { detail?.cover.orEmpty() },
                episodeCount = row.episodeCount.takeIf { it > 0 } ?: detail?.episodeCount ?: 0,
            )
        }
    }

    /**
     * 官方追更列表。优先 `chase_book/list`，404/405 再试 `bookshelf/chase_book`。
     * Schema 仅有 DEX 字段名证据，解析保持宽松；结构无效时抛错由调用方降级本地游标。
     */
    suspend fun chaseBooks(credentials: RedfruitCredentials): List<RedfruitChaseBook> {
        val payload = try {
            requestVariants(
                credentials,
                listOf(
                    "/reading/bookapi/chase_book/list/v1/",
                    "/reading/bookapi/chase_book/list/v",
                ),
            )
        } catch (error: RedfruitCloudException) {
            if (error.httpStatus != 404 && error.httpStatus != 405) throw error
            requestVariants(
                credentials,
                listOf(
                    "/reading/bookapi/bookshelf/chase_book/v1/",
                    "/reading/bookapi/bookshelf/chase_book/v",
                ),
            )
        }
        val data = payload.requireCloudData()
        val rows = firstPresentArray(
            data,
            "chase_book_data_list",
            "chase_book_info_list",
            "chase_book_data",
            "chase_books",
            "data_list",
            "video_shelf_info",
        ) ?: JSONArray()
        if (rows.length() > MAX_CHASE_ROWS) {
            throw RedfruitCloudException("云端追更超出本次读取范围")
        }
        return parseChaseBooks(rows)
    }

    /**
     * 官方「我的点赞」列表。`POST …/ugc/action/user/get/v1/`（DEX `MGetUserActionListRequest`）。
     * `action_type=3` 对齐 Digg / aston 对照；Schema 仅有字段名证据 → 宽松解析。
     */
    suspend fun likedSeries(credentials: RedfruitCredentials): List<RedfruitLikedSeries> {
        val body = JSONObject()
            .put("action_type", UGC_ACTION_TYPE_DIGG)
            .put("count", LIKES_PAGE_SIZE)
            .put("offset", 0)
            .put("cursor", "0")
            .toString()
            .toByteArray(Charsets.UTF_8)
        val payload = try {
            request(
                credentials,
                "/reading/ugc/action/user/get/v1/",
                params = emptyMap(),
                body = body,
            )
        } catch (error: RedfruitCloudException) {
            if (error.httpStatus != 404 && error.httpStatus != 405) throw error
            request(
                credentials,
                "/reading/ugc/action/user/get/v/",
                params = emptyMap(),
                body = body,
            )
        }
        val data = payload.requireCloudData()
        val rows = firstPresentArray(
            data,
            "user_action_list",
            "action_list",
            "action_result_list",
            "data_list",
            "digg_list",
            "my_digg",
            "item_list",
            "video_data",
        ) ?: JSONArray()
        if (rows.length() > MAX_LIKES_ROWS) {
            throw RedfruitCloudException("云端点赞超出本次读取范围")
        }
        val likes = parseLikedSeries(rows)
        val missing = likes.filter { it.seriesTitle.isBlank() || it.cover.isBlank() }
            .take(MAX_FAVORITE_DETAILS)
        if (missing.isEmpty()) return likes
        val details = favoriteDetails(credentials, missing.map { it.seriesId })
        return likes.map { row ->
            val detail = details[row.seriesId] ?: return@map row
            row.copy(
                seriesTitle = row.seriesTitle.ifBlank { detail.title.ifBlank { "剧集 ${row.seriesId}" } },
                cover = row.cover.ifBlank { detail.cover },
                episodeCount = row.episodeCount.takeIf { it > 0 } ?: detail.episodeCount,
            )
        }
    }

    /**
     * 官方预约列表（兼容旧调用：默认查「我的待上线预约」并透传服务端返回）。
     */
    suspend fun reservations(credentials: RedfruitCredentials): List<RedfruitReservation> =
        reservationsPage(credentials, tab = RedfruitReservationTab.COMING).items

    /**
     * 官方「我的 → 预约 / 新剧可预约广场」分页查询。
     * `GET /reading/user/subscribe/list/v1/`（DEX `GetUserSubscribeListRequest` + `MineReservationRepository`）。
     * 必带 `tab_type`、`is_online`、`offset`、`limit`、`version=1`。
     */
    suspend fun reservationsPage(
        credentials: RedfruitCredentials,
        tab: RedfruitReservationTab,
        offset: Int = 0,
        limit: Int = RESERVATIONS_PAGE_SIZE,
        sessionId: String = "",
    ): RedfruitReservationPage {
        val safeOffset = offset.coerceAtLeast(0)
        val safeLimit = limit.coerceIn(1, RESERVATIONS_PAGE_SIZE)
        val params = linkedMapOf(
            "offset" to safeOffset.toString(),
            "limit" to safeLimit.toString(),
            "is_online" to tab.isOnline.toString(),
            "tab_type" to tab.tabType.toString(),
            "version" to "1",
        )
        if (sessionId.isNotBlank()) {
            params["session_id"] = sessionId.trim()
        }
        val payload = requestVariants(
            credentials,
            listOf(
                SUBSCRIBE_LIST_PATH_V1,
                SUBSCRIBE_LIST_PATH_V,
            ),
            params,
        )
        val data = payload.requireCloudData()
        val unreadText = data.firstText("online_unread_count_text").trim()
        val onlineTotal = data.boundedNumber("online_total_count", max = 1_000_000).toInt()
        val offlineTotal = data.boundedNumber("offline_total_count", max = 1_000_000).toInt()
        val nextOffset = data.boundedNumber("next_offset", max = 1_000_000).toInt()
        val nextSession = data.firstText("session_id").trim()
        val hasMore = data.booleanValue("has_more")
        if (tab == RedfruitReservationTab.ONLINE_UNREAD_SUMMARY) {
            return RedfruitReservationPage(
                items = emptyList(),
                hasMore = false,
                nextOffset = 0,
                sessionId = nextSession,
                onlineTotalCount = onlineTotal,
                offlineTotalCount = offlineTotal,
                onlineUnreadCountText = unreadText,
            )
        }
        val payloadRows = firstPresentArray(
            data,
            "subscribe_items",
            "subscribe_item",
            "subscribe_data",
            "data_list",
            "item_list",
            "video_data",
        )
        val rows = payloadRows ?: JSONArray()
        if (rows.length() > MAX_RESERVATION_ROWS) {
            throw RedfruitCloudException("云端预约超出本次读取范围")
        }
        val defaultSubscribed = tab == RedfruitReservationTab.ONLINE || tab == RedfruitReservationTab.COMING
        val fallbackOnline = when (tab) {
            RedfruitReservationTab.ONLINE -> true
            RedfruitReservationTab.COMING,
            RedfruitReservationTab.DISCOVER,
            RedfruitReservationTab.EDITOR_DISCOVER,
            -> false
            RedfruitReservationTab.ONLINE_UNREAD_SUMMARY -> null
        }
        val parsed = parseReservations(
            rows = rows,
            defaultSubscribed = defaultSubscribed,
            fallbackOnline = fallbackOnline,
        )
        val missing = parsed.filter { it.seriesTitle.isBlank() || it.cover.isBlank() }
            .take(MAX_FAVORITE_DETAILS)
        val enriched = if (missing.isEmpty()) {
            parsed
        } else {
            val details = favoriteDetails(credentials, missing.map { it.seriesId })
            parsed.map { row ->
                val detail = details[row.seriesId] ?: return@map row
                row.copy(
                    seriesTitle = row.seriesTitle.ifBlank { detail.title.ifBlank { "剧集 ${row.seriesId}" } },
                    cover = row.cover.ifBlank { detail.cover },
                    episodeCount = row.episodeCount.takeIf { it > 0 } ?: detail.episodeCount,
                )
            }
        }
        val effectiveHasMore = hasMore && enriched.isNotEmpty() && nextOffset > safeOffset
        val totalKey = if (tab.isOnline) "online_total_count" else "offline_total_count"
        val reportedTotal = data.optInt(totalKey, -1)
        return RedfruitReservationPage(
            items = enriched,
            hasMore = effectiveHasMore,
            nextOffset = nextOffset,
            sessionId = nextSession,
            onlineTotalCount = onlineTotal,
            offlineTotalCount = offlineTotal,
            onlineUnreadCountText = unreadText,
            reliableForLookup = (payloadRows != null || reportedTotal == 0) &&
                enriched.size == rows.length() && (!hasMore || effectiveHasMore) &&
                (data.explicitBoolean("has_more") != null || reportedTotal >= 0),
        )
    }

    /**
     * 官方「新剧可预约广场」：优先 `NewSubscribable(2)`，首屏为空时降级 `EditorCanSubscribe(8)`。
     */
    suspend fun discoverReservations(
        credentials: RedfruitCredentials,
        offset: Int = 0,
        limit: Int = RESERVATIONS_DISCOVER_PAGE_SIZE,
        sessionId: String = "",
        useEditorFallback: Boolean = false,
    ): Pair<RedfruitReservationTab, RedfruitReservationPage> {
        val primaryTab = if (useEditorFallback) {
            RedfruitReservationTab.EDITOR_DISCOVER
        } else {
            RedfruitReservationTab.DISCOVER
        }
        val page = reservationsPage(credentials, primaryTab, offset = offset, limit = limit, sessionId = sessionId)
        if (!useEditorFallback && offset == 0 && page.items.isEmpty()) {
            val fallback = reservationsPage(
                credentials,
                RedfruitReservationTab.EDITOR_DISCOVER,
                offset = 0,
                limit = limit,
            )
            return RedfruitReservationTab.EDITOR_DISCOVER to fallback
        }
        return primaryTab to page
    }

    /**
     * 官方「我的」页预约入口红点摘要（`tab_type=11` -> `online_unread_count_text`）。
     */
    suspend fun reservationUnreadSummary(credentials: RedfruitCredentials): String =
        reservationsPage(
            credentials,
            tab = RedfruitReservationTab.ONLINE_UNREAD_SUMMARY,
            offset = 0,
            limit = 1,
        ).onlineUnreadCountText

    /**
     * 官方新剧预约 / 取消预约写接口。
     * `POST /reading/bookapi/search/uncover_subscribe/v1/`（DEX `SearchUncoverSubscribeRequest`）。
     * `op_type`: `1` = Subscribe，`2` = CancelSubscribe；短剧 `item_type` 默认 `18`。
     */
    suspend fun setReservation(
        credentials: RedfruitCredentials,
        seriesId: String,
        subscribe: Boolean,
        itemType: Int = DEFAULT_SUBSCRIBE_ITEM_TYPE,
    ) {
        val id = seriesId.trim()
        require(id.isSeriesId()) { "红果预约剧集编号无效" }
        val payload = JSONObject()
            .put("item_id", id.toLongOrNull() ?: 0L)
            .put("item_id_str", id)
            .put("item_type", itemType.takeIf { it > 0 } ?: DEFAULT_SUBSCRIBE_ITEM_TYPE)
            .put("op_type", if (subscribe) SUBSCRIBE_OP_SUBSCRIBE else SUBSCRIBE_OP_CANCEL)
            .toString()
            .toByteArray(Charsets.UTF_8)
        request(credentials, UNCOVER_SUBSCRIBE_PATH_V1, emptyMap(), payload)
    }

    /**
     * 官方删除预约记录写接口。
     * `POST /reading/user/subscribe/delete/v1/`（DEX `DelUserSubscribeItemRequest`）。
     */
    suspend fun deleteReservations(
        credentials: RedfruitCredentials,
        itemIds: List<String>,
        isOnline: Boolean,
        tabType: Int = RedfruitReservationTab.ONLINE.tabType,
    ) {
        val validIds = itemIds.map { it.trim() }.distinct()
        require(validIds.isNotEmpty()) { "未选择要删除的预约记录" }
        val idArray = JSONArray()
        for (id in validIds) {
            require(id.isSeriesId()) { "红果预约条目编号无效" }
            idArray.put(id)
        }
        val payload = JSONObject()
            .put("item_id", idArray)
            .put("all_select", false)
            .put("is_online", isOnline)
            .put("tab_type", tabType)
            .toString()
            .toByteArray(Charsets.UTF_8)
        request(credentials, SUBSCRIBE_DELETE_PATH_V1, emptyMap(), payload)
    }

    /**
     * Recent progress endpoint used by hongguoTV for account read-back. Keep this
     * bounded for routine player updates; the full history reader remains paginated.
     */
    suspend fun recentProgress(credentials: RedfruitCredentials): List<WatchHistoryEntity> {
        val data = request(
            credentials,
            "/reading/bookapi/read_progress/list/v1/",
            mapOf("book_types" to "2", "limit" to "50"),
        ).requireCloudData()
        return parseHistory(
            data.requiredArray("video_data", "云端观看进度", RECENT_PROGRESS_LIMIT, nullMeansEmpty = true),
        )
    }

    /** Single-page cloud read of recent watch history for assistant / quick-resume views. */
    suspend fun recentHistoryPage(credentials: RedfruitCredentials): List<WatchHistoryEntity> {
        val data = requestVariants(
            credentials,
            listOf(
                "/reading/bookapi/read_history/list/v1/",
                "/reading/bookapi/read_history/list/v",
            ),
            mapOf(
                "limit" to "0",
                "offset" to "0",
                "book_type" to "2",
                "full_field" to "true",
                "query_soft_deleted" to "false",
                "last_min_read_timestamp_ms" to "0",
                "is_first_load" to "true",
            ),
        ).requireCloudData()
        val page = data.requiredArray("data_list", "云端观看历史", PAGE_ROWS_LIMIT, nullMeansEmpty = true)
        return parseHistory(page)
    }

    /**
     * Upload the playback cursor. The phone's history list is a separate write,
     * [uploadWatchRecords] updates both and the manager verifies the history list.
     *
     * [WatchHistoryEntity.episodeNumber] is one-based throughout this app and is sent
     * as the official `vid_index` value. The cloud API accepts a zero episode count
     * when the player has not fetched the series total yet.
     */
    suspend fun uploadProgress(
        credentials: RedfruitCredentials,
        history: WatchHistoryEntity,
        episodeCount: Int = 0,
    ) {
        require(history.seriesId.isSeriesId()) { "红果进度剧集编号无效" }
        require(history.episodeId.isSeriesId()) { "红果进度分集编号无效" }
        require(history.episodeNumber in 1 until Int.MAX_VALUE) { "红果进度分集位置无效" }
        val duration = history.durationMs.coerceAtLeast(0L)
        val position = history.positionMs.coerceAtLeast(0L)
        val total = maxOf(episodeCount, history.episodeCount).coerceAtLeast(0)
        val entry = JSONObject()
            .put("book_id", history.seriesId)
            .put("item_id", history.episodeId)
            .put("vid_index", history.episodeNumber)
            .put("current_play_time", position)
            .put("current_total_time", duration)
            .put("episode_count", total)
            .put("read_timestamp_ms", history.updatedAt.coerceAtLeast(0L))
            .put("book_type", 2)
            .put(
                "progress_rate",
                if (duration > 0L) {
                    (position.toDouble() / duration).coerceIn(0.0, 1.0).toString()
                } else {
                    "0"
                },
            )
            .put("player_cumulative_total_duration", position)
        val body = JSONObject()
            .put("books", JSONArray().put(entry))
            .put("write_mode", 1)
            .toString()
            .toByteArray(Charsets.UTF_8)
        request(
            credentials,
            "/reading/bookapi/read_progress/upload/v1/",
            params = emptyMap(),
            body = body,
        )
    }

    /** Do not let a successful read_progress response stand in for a history entry. */
    suspend fun uploadWatchRecords(
        credentials: RedfruitCredentials,
        rows: List<WatchHistoryEntity>,
        remoteBySeries: Map<String, WatchHistoryEntity> = emptyMap(),
    ) {
        for (batch in RedfruitSyncPolicy.latestBySeries(rows).sortedBy { it.updatedAt }
            .chunked(HISTORY_UPDATE_BATCH_SIZE)
        ) {
            val updates = JSONArray()
            for (row in batch) {
                val bookId = row.seriesId.toLongOrNull()?.takeIf { it > 0 }
                    ?: throw RedfruitCloudException("红果观看历史剧集编号无效")
                val vid = row.episodeId.toLongOrNull()?.takeIf { it > 0 }
                    ?: throw RedfruitCloudException("红果观看历史分集编号无效")
                require(row.episodeNumber > 0 && row.updatedAt > 0 && row.source == "APP")
                val position = row.positionMs.coerceAtLeast(0L)
                // Preserve playback time. A merge of an older but further cursor is a new
                // update, otherwise a timestamp-ordered server may discard it as stale.
                val remote = remoteBySeries[row.seriesId]
                val updateTime = if (remote != null && remote.updatedAt >= row.updatedAt) {
                    maxOf(row.updatedAt, System.currentTimeMillis())
                } else row.updatedAt
                updates.put(
                    JSONObject()
                        .put("book_id", bookId)
                        .put("book_type", 2)
                        .put("is_delete", false)
                        .put("read_timestamp_ms", row.updatedAt)
                        .put("update_timestamp_ms", updateTime)
                        .put("vid", vid)
                        .put("vid_index", row.episodeNumber)
                        .put("current_play_position", position)
                        .put("current_total_time", row.durationMs.coerceAtLeast(0L))
                        .put("episode_cnt", maxOf(row.episodeCount, row.episodeNumber)),
                )
            }
            // Keep independent continuation and history requests in chronological order;
            // multi-row merges run progress writes with bounded concurrency to avoid minutes-long stalls.
            if (batch.size <= 1) {
                for (row in batch) uploadProgress(credentials, row, maxOf(row.episodeCount, row.episodeNumber))
            } else {
                for (window in batch.chunked(UPLOAD_CONCURRENCY)) {
                    coroutineScope {
                        window.map { row ->
                            async { uploadProgress(credentials, row, maxOf(row.episodeCount, row.episodeNumber)) }
                        }.awaitAll()
                    }
                }
            }
            updateHistory(credentials, updates)
        }
    }

    /**
     * 删除红果云端观看历史。
     * SoT：官方 DEX `VideoRecordImpl.deleteRemoteRecordAsync` / `doUploadVideoRecord` →
     * `POST /reading/bookapi/read_history/update/v1/`（404/405 退 `/v`），
     * `update_datas` 每条携带 `book_id`、`book_type=2`、`is_delete=true`、`update_timestamp_ms`，
     * 按 50 条分批；响应 `data.update_fail_datas` 命中本次剧集时抛错。
     */
    suspend fun deleteHistory(
        credentials: RedfruitCredentials,
        seriesDeletes: Map<String, Long>,
    ) {
        require(seriesDeletes.isNotEmpty()) { "未选择要删除的观看历史" }
        val normalized = seriesDeletes.entries.map { (id, deletedAtMs) ->
            require(id.isSeriesId()) { "红果历史剧集编号无效" }
            val bookIdLong = id.toLongOrNull()
                ?: throw RedfruitCloudException("红果历史剧集编号超出范围")
            Triple(id, bookIdLong, deletedAtMs.coerceAtLeast(1L))
        }
        for (chunk in normalized.chunked(HISTORY_UPDATE_BATCH_SIZE)) {
            val updateDatas = JSONArray()
            for ((_, bookIdLong, deletedAtMs) in chunk) {
                updateDatas.put(
                    JSONObject()
                        .put("book_id", bookIdLong)
                        .put("book_type", 2)
                        .put("is_delete", true)
                        .put("read_timestamp_ms", 0L)
                        .put("update_timestamp_ms", deletedAtMs),
                )
            }
            updateHistory(credentials, updateDatas)
        }
    }

    private suspend fun updateHistory(credentials: RedfruitCredentials, updates: JSONArray) {
        val body = JSONObject().put("update_datas", updates).toString().toByteArray(Charsets.UTF_8)
        val response = try {
            request(credentials, HISTORY_UPDATE_PATH_V1, params = emptyMap(), body = body)
        } catch (error: RedfruitCloudException) {
            // A timeout may already have committed. Only fall back when the route is absent.
            if (error.httpStatus != 404 && error.httpStatus != 405) throw error
            request(credentials, HISTORY_UPDATE_PATH_V, params = emptyMap(), body = body)
        }
        val failed = response.optJSONObject("data")?.optJSONArray("update_fail_datas") ?: return
        for (index in 0 until failed.length()) {
            val id = failed.optJSONObject(index)?.validSeriesId("book_id_str", "book_id")
            if (id == null || (0 until updates.length()).any { updates.getJSONObject(it).exactNumber("book_id") == id }) {
                throw RedfruitCloudException("红果云端未确认全部观看历史变更", issue = SyncIssue.HISTORY)
            }
        }
    }

    /**
     * 分集评论点赞/取消。SoT：官方 7.4.9.32 DEX `UgcApi_novelCommentDigg` /
     * `DiggRequest` + 调用点 `z37.c0.t(NovelComment, isDigg)` →
     * `POST /reading/ugc/novel_comment/digg/v1/`（account host sinfonlinea）。
     *
     * Body：`comment_id` / `book_id` / `target_type` / `digg_type`；
     * NovelComment 点赞官方 **不传** `service_id`。
     *
     * 剧评（playlet/series review）不要走此接口——官方用
     * [agreePlayletComment]（commentapi `do_action` Agree）。
     */
    suspend fun diggNovelComment(
        credentials: RedfruitCredentials,
        commentId: String,
        bookId: String,
        digg: Boolean,
        serviceId: Int? = null,
        targetType: Int = DIGG_TARGET_COMMENT,
    ) {
        val cid = commentId.trim()
        require(cid.isNotEmpty() && cid.length <= 120) { "评论编号无效" }
        require(bookId.isSeriesId()) { "剧集编号无效" }
        val bodyJson = JSONObject()
            .put("comment_id", cid)
            .put("book_id", bookId)
            .put("target_type", targetType)
            .put("digg_type", if (digg) DIGG_ACTION_DIGG else DIGG_ACTION_UNDIGG)
        if (serviceId != null) bodyJson.put("service_id", serviceId)
        val body = bodyJson.toString().toByteArray(Charsets.UTF_8)
        try {
            request(
                credentials,
                DIGG_COMMENT_PATH_V1,
                params = emptyMap(),
                body = body,
            )
        } catch (error: RedfruitCloudException) {
            if (error.httpStatus != 404 && error.httpStatus != 405) throw error
            request(
                credentials,
                DIGG_COMMENT_PATH_V,
                params = emptyMap(),
                body = body,
            )
        }
    }

    /**
     * 剧评点赞/取消。SoT：官方 KMP playlet → commentapi `do_action`
     *（`comment_type`=Outter.Book，shark=`playlet_comment`）。
     */
    suspend fun agreePlayletComment(
        credentials: RedfruitCredentials,
        commentId: String,
        agree: Boolean,
    ) = agreeComment(
        credentials = credentials,
        commentId = commentId,
        agree = agree,
        commentType = COMMENT_TYPE_OUTTER_BOOK,
        sharkCommentType = "playlet_comment",
    )

    /**
     * 分集评论点赞/取消。SoT：官方 KMP video comment → commentapi `do_action`
     *（`comment_type`=Outter.NewItem，shark=`video_comment`）。
     * 勿再走 `novel_comment/digg`（CD_Watch_A 上会 101013）。
     */
    suspend fun agreeVideoComment(
        credentials: RedfruitCredentials,
        commentId: String,
        agree: Boolean,
    ) = agreeComment(
        credentials = credentials,
        commentId = commentId,
        agree = agree,
        commentType = COMMENT_TYPE_OUTTER_NEW_ITEM,
        sharkCommentType = "video_comment",
    )

    /**
     * SaaS `DoActionRequest` Agree/CancelAgree。
     * `CommentApiERR.RepeatDiggError`=103010 视为已成功。
     */
    suspend fun agreeComment(
        credentials: RedfruitCredentials,
        commentId: String,
        agree: Boolean,
        commentType: Int,
        sharkCommentType: String,
    ) {
        val cid = commentId.trim()
        require(cid.isNotEmpty() && cid.length <= 120) { "评论编号无效" }
        val shark = sharkCommentType.trim()
        require(shark.isNotEmpty() && shark.length <= 64) { "评论类型无效" }
        val bodyJson = JSONObject()
            .put("object_id", cid)
            .put("object_type", UGC_ACTION_OBJECT_COMMENT)
            .put("action_type", if (agree) UGC_ACTION_AGREE else UGC_ACTION_CANCEL_AGREE)
            .put("comment_type", commentType)
            .put("aid", COMMENT_AID)
            .put(
                "business_param",
                JSONObject().put(
                    "shark_param",
                    JSONObject().put("comment_type", shark),
                ),
            )
        requestCommentApi(
            credentials,
            DO_ACTION_PATH_V1,
            bodyJson.toString().toByteArray(Charsets.UTF_8),
            acceptedCodes = setOf("0", COMMENT_API_REPEAT_DIGG.toString()),
        )
    }

    /**
     * Add or remove a video from the official account shelf.
     *
     * The endpoint acknowledges the operation but does not guarantee that the
     * shelf changed. Callers should read [favorites] afterwards and only then
     * present a confirmed result to the user.
     */
    suspend fun setFavorite(
        credentials: RedfruitCredentials,
        seriesId: String,
        add: Boolean,
    ) {
        require(seriesId.isSeriesId()) { "红果收藏剧集编号无效" }
        val entry = JSONObject()
            .put("book_id", seriesId)
            .put("book_type", 2)
            .put("modify_time", System.currentTimeMillis())
            .put("video_shelf_operate_type", if (add) 0 else 1)
        if (!add) entry.put("group_name", "")
        val body = JSONObject()
            .put("is_cancelled", false)
            .put("update_bookshelf_video_list", JSONArray().put(entry))
        if (add) {
            body.put(
                "shark_extra",
                JSONObject()
                    .put("enter_from", "MainFragmentActivity")
                    .put("previous_page", "")
                    .put("page_list", "MainFragmentActivity")
                    .put("is_active_behavior", "true")
                    .put("inactive_type", "0"),
            )
        }
        request(
            credentials,
            "/reading/bookapi/bookshelf/video/update/v1/",
            params = emptyMap(),
            body = body.toString().toByteArray(Charsets.UTF_8),
        )
    }

    /**
     * 官方收藏夹列表。
     * SoT：`POST /reading/distribution/bookshelf_folder/list/v1/`
     *（hongguo-desktop DistributionApiService / fqapp account_library）。
     */
    suspend fun bookshelfFolders(credentials: RedfruitCredentials): List<RedfruitBookshelfFolder> {
        val folders = ArrayList<RedfruitBookshelfFolder>()
        var offset = 0L
        repeat(MAX_FOLDER_PAGES) {
            val data = postFolderJson(
                credentials,
                FOLDER_LIST_PATH,
                JSONObject()
                    .put("offset", offset)
                    .put("count", FOLDER_PAGE_SIZE)
                    .put("preview_items_limit", FOLDER_PREVIEW_LIMIT)
                    .put("has_detail", true),
            ).requireCloudData()
            val rows = data.optJSONArray("folders") ?: JSONArray()
            if (rows.length() > MAX_FOLDER_ROWS) {
                throw RedfruitCloudException("云端收藏夹超出本次读取范围")
            }
            for (index in 0 until rows.length()) {
                val folder = parseBookshelfFolder(rows.optJSONObject(index) ?: continue) ?: continue
                folders.add(folder)
            }
            if (!data.booleanValue("has_more")) return folders
            val next = data.exactNumber("next_offset")?.toLongOrNull()
                ?.takeIf { it > offset }
                ?: throw RedfruitCloudException("云端收藏夹分页未完整返回")
            offset = next
        }
        throw RedfruitCloudException("云端收藏夹超过本次读取范围")
    }

    /** 收藏夹内容页。 */
    suspend fun bookshelfFolderItems(
        credentials: RedfruitCredentials,
        folderId: Long,
    ): Pair<RedfruitBookshelfFolder?, List<RedfruitBookshelfFolderItem>> {
        require(folderId > 0L) { "收藏夹编号无效" }
        val items = ArrayList<RedfruitBookshelfFolderItem>()
        var folder: RedfruitBookshelfFolder? = null
        var offset = 0L
        repeat(MAX_FOLDER_PAGES) {
            val data = postFolderJson(
                credentials,
                FOLDER_DETAIL_PATH,
                JSONObject()
                    .put("folder_id", folderId)
                    .put("offset", offset)
                    .put("limit", FOLDER_PAGE_SIZE)
                    .put("has_detail", true),
            ).requireCloudData()
            if (folder == null) {
                folder = parseBookshelfFolder(data)
                    ?: data.optJSONObject("folder")?.let(::parseBookshelfFolder)
            }
            val rows = data.optJSONArray("items") ?: JSONArray()
            if (rows.length() > MAX_FOLDER_ITEM_ROWS) {
                throw RedfruitCloudException("云端收藏夹内容超出本次读取范围")
            }
            for (index in 0 until rows.length()) {
                val item = parseBookshelfFolderItem(rows.optJSONObject(index) ?: continue) ?: continue
                items.add(item)
            }
            if (!data.booleanValue("has_more")) {
                return folder to items.distinctBy { it.itemId }
            }
            val next = data.exactNumber("next_offset")?.toLongOrNull()
                ?.takeIf { it > offset }
                ?: throw RedfruitCloudException("云端收藏夹内容分页未完整返回")
            offset = next
        }
        throw RedfruitCloudException("云端收藏夹内容超过本次读取范围")
    }

    /** 新建收藏夹：`operate_type=1`，名称 1–15。 */
    suspend fun createBookshelfFolder(
        credentials: RedfruitCredentials,
        name: String,
        publish: Boolean,
    ) {
        val folderName = validatedFolderName(name)
        postFolderJson(
            credentials,
            FOLDER_UPDATE_PATH,
            JSONObject().put(
                "operate_data",
                JSONArray().put(
                    JSONObject()
                        .put("operate_type", FOLDER_OP_CREATE)
                        .put("folder_name", folderName)
                        .put("is_publish", publish),
                ),
            ),
        )
    }

    /** 修改名称 / 公开性：`operate_type=3`。 */
    suspend fun updateBookshelfFolder(
        credentials: RedfruitCredentials,
        folderId: Long,
        name: String,
        publish: Boolean,
    ) {
        require(folderId > 0L) { "收藏夹编号无效" }
        val folderName = validatedFolderName(name)
        postFolderJson(
            credentials,
            FOLDER_UPDATE_PATH,
            JSONObject().put(
                "operate_data",
                JSONArray().put(
                    JSONObject()
                        .put("operate_type", FOLDER_OP_UPDATE)
                        .put("folder_id", folderId)
                        .put("folder_name", folderName)
                        .put("is_publish", publish),
                ),
            ),
        )
    }

    /** 删除收藏夹：`operate_type=2`。 */
    suspend fun deleteBookshelfFolder(credentials: RedfruitCredentials, folderId: Long) {
        require(folderId > 0L) { "收藏夹编号无效" }
        postFolderJson(
            credentials,
            FOLDER_UPDATE_PATH,
            JSONObject().put(
                "operate_data",
                JSONArray().put(
                    JSONObject()
                        .put("operate_type", FOLDER_OP_DELETE)
                        .put("folder_id", folderId),
                ),
            ),
        )
    }

    /**
     * 向收藏夹添加短剧条目。
     * `POST …/bookshelf_folder/item/update/v1/`，`operate_type=1`。
     */
    suspend fun addBookshelfFolderItems(
        credentials: RedfruitCredentials,
        folderId: Long,
        seriesIds: List<String>,
        contentType: Int = FOLDER_CONTENT_SHORT_SERIES,
    ) {
        require(folderId > 0L) { "收藏夹编号无效" }
        require(seriesIds.isNotEmpty()) { "未选择要添加的内容" }
        val operators = JSONArray()
        for (seriesId in seriesIds.distinct()) {
            require(seriesId.isSeriesId()) { "红果收藏剧集编号无效" }
            operators.put(
                folderItemOperator(
                    operateType = FOLDER_ITEM_OP_ADD,
                    itemId = seriesId,
                    folderId = folderId,
                    bookType = 2,
                    contentType = contentType.coerceAtLeast(1),
                ),
            )
        }
        postFolderJson(
            credentials,
            FOLDER_ITEM_UPDATE_PATH,
            JSONObject().put("operators", operators),
        )
    }

    /**
     * 从收藏夹移出条目（不删全部收藏）。
     * `POST …/bookshelf_folder/item/update/v1/`，`operate_type=2`。
     */
    suspend fun removeBookshelfFolderItems(
        credentials: RedfruitCredentials,
        folderId: Long,
        items: List<RedfruitBookshelfFolderItem>,
    ) {
        require(folderId > 0L) { "收藏夹编号无效" }
        require(items.isNotEmpty()) { "未选择要移除的内容" }
        val operators = JSONArray()
        for (item in items.distinctBy { it.itemId }) {
            require(item.itemId.isSeriesId()) { "红果收藏条目编号无效" }
            operators.put(
                folderItemOperator(
                    operateType = FOLDER_ITEM_OP_REMOVE,
                    itemId = item.itemId,
                    folderId = folderId,
                    bookType = item.bookType.takeIf { it > 0 } ?: 2,
                    contentType = item.contentType.coerceAtLeast(1),
                ),
            )
        }
        postFolderJson(
            credentials,
            FOLDER_ITEM_UPDATE_PATH,
            JSONObject().put("operators", operators),
        )
    }

    /**
     * 夹间移动条目：`operate_type=3`，带 `origin_folder_id`。
     */
    suspend fun moveBookshelfFolderItems(
        credentials: RedfruitCredentials,
        originFolderId: Long,
        targetFolderId: Long,
        items: List<RedfruitBookshelfFolderItem>,
    ) {
        require(originFolderId > 0L && targetFolderId > 0L) { "收藏夹编号无效" }
        require(originFolderId != targetFolderId) { "目标收藏夹与当前相同" }
        require(items.isNotEmpty()) { "未选择要移动的内容" }
        val modifyTime = System.currentTimeMillis()
        val operators = JSONArray()
        for (item in items.distinctBy { it.itemId }) {
            require(item.itemId.isSeriesId()) { "红果收藏条目编号无效" }
            operators.put(
                folderItemOperator(
                    operateType = FOLDER_ITEM_OP_MOVE,
                    itemId = item.itemId,
                    folderId = targetFolderId,
                    bookType = item.bookType.takeIf { it > 0 } ?: 2,
                    contentType = item.contentType.coerceAtLeast(1),
                )
                    .put("origin_folder_id", originFolderId)
                    .put("modify_time", modifyTime),
            )
        }
        postFolderJson(
            credentials,
            FOLDER_ITEM_UPDATE_PATH,
            JSONObject().put("operators", operators),
        )
    }

    private fun folderItemOperator(
        operateType: Int,
        itemId: String,
        folderId: Long,
        bookType: Int,
        contentType: Int,
    ): JSONObject = JSONObject()
        .put("operate_type", operateType)
        .put("item_id", itemId)
        .put("folder_id", folderId)
        .put("book_type", bookType)
        .put("content_type", contentType)

    private suspend fun postFolderJson(
        credentials: RedfruitCredentials,
        path: String,
        body: JSONObject,
    ): JSONObject = request(
        credentials,
        path,
        params = emptyMap(),
        body = body.toString().toByteArray(Charsets.UTF_8),
    )

    private data class FavoriteDetail(val title: String, val cover: String, val episodeCount: Int)

    private suspend fun favoriteDetails(
        credentials: RedfruitCredentials,
        seriesIds: List<String>,
    ): Map<String, FavoriteDetail> {
        val details = mutableMapOf<String, FavoriteDetail>()
        // Card metadata is optional. Never turn a valid favorites list into a
        // failed refresh just because enriching a card takes too long.
        withTimeoutOrNull(6_000) {
            for (batch in seriesIds.chunked(20)) {
                val data = try {
                    request(
                        credentials, "/reading/bookapi/multi-detail/v1/",
                        mapOf("book_id" to batch.joinToString(","), "book_type" to "2"),
                    ).optJSONArray("data")
                } catch (_: IOException) {
                    null
                } ?: break
                for (index in 0 until minOf(data.length(), 20)) {
                    val row = data.optJSONObject(index) ?: continue
                    val id = row.validSeriesId("book_id_str", "book_id", "series_id") ?: continue
                    if (id !in batch) continue
                    details[id] = FavoriteDetail(
                        row.firstText("book_name", "series_title", "title"),
                        safeCover(row.firstText("thumb_url", "series_cover_url", "cover_url")),
                        row.episodeCount(),
                    )
                }
            }
        }
        return details
    }

    private suspend fun request(
        credentials: RedfruitCredentials,
        path: String,
        params: Map<String, String> = emptyMap(),
    ): JSONObject = request(credentials, path, params, body = null)

    private suspend fun request(
        credentials: RedfruitCredentials,
        path: String,
        params: Map<String, String>,
        body: ByteArray?,
    ): JSONObject = requestOnHost(
        credentials = credentials,
        origin = API_ORIGIN,
        host = API_HOST,
        path = path,
        params = params,
        body = body,
    )

    /** commentapi 写路径（剧评 Agree 等）；host 为 sinfonlineb。 */
    private suspend fun requestCommentApi(
        credentials: RedfruitCredentials,
        path: String,
        body: ByteArray,
        acceptedCodes: Set<String> = setOf("0"),
    ): JSONObject = requestOnHost(
        credentials = credentials,
        origin = COMMENT_API_ORIGIN,
        host = COMMENT_API_HOST,
        path = path,
        params = emptyMap(),
        body = body,
        acceptedCodes = acceptedCodes,
        extraHeaders = mapOf(
            "Comment-Source" to COMMENT_SOURCE.toString(),
            "Server-Channel" to SERVER_CHANNEL.toString(),
        ),
    )

    private suspend fun requestOnHost(
        credentials: RedfruitCredentials,
        origin: String,
        host: String,
        path: String,
        params: Map<String, String>,
        body: ByteArray?,
        acceptedCodes: Set<String> = setOf("0"),
        extraHeaders: Map<String, String> = emptyMap(),
        validateCode: Boolean = true,
    ): JSONObject = read(
        accountRequest(credentials, origin, host, path, params, body, extraHeaders),
        acceptedCodes, validateCode,
    )

    suspend fun assistantRequest(
        credentials: RedfruitCredentials,
        route: com.hongguo.watch.upstream.XiaoguoRoute,
        params: Map<String, String>,
        body: ByteArray?,
    ): Request {
        require(route.post == (body != null))
        val headers = linkedMapOf(
            "X-SS-DP" to VendorConstants.device.getValue("aid"),
            "Accept-Language" to "zh-CN,zh;q=0.9",
            "passport-sdk-version" to "5051452",
            "User-Agent" to ASSISTANT_UA,
        )
        if (route == com.hongguo.watch.upstream.XiaoguoRoute.MESSAGE) {
            headers["Cache-Control"] = "no-cache"
        }
        return accountRequest(
            credentials = credentials,
            origin = API_ORIGIN,
            host = API_HOST,
            path = route.path,
            params = params,
            body = body,
            extraHeaders = headers,
            version = ASSISTANT_VERSION,
            omitEmptyRequestTag = credentials.token.isNotBlank(),
        )
    }

    private suspend fun accountRequest(
        credentials: RedfruitCredentials,
        origin: String,
        host: String,
        path: String,
        params: Map<String, String>,
        body: ByteArray?,
        extraHeaders: Map<String, String>,
        version: Map<String, String> = ACCOUNT_VERSION,
        omitEmptyRequestTag: Boolean = false,
    ): Request {
        val cookie = credentials.cookie
        val token = credentials.token
        if ((!cookie.isSafeHeader() || !token.isSafeHeader()) || (cookie.isBlank() && token.isBlank())) {
            throw RedfruitCloudException("红果账号会话无效，请重新登录", authenticationRejected = true)
        }
        val registered = device()
        if (registered["device_id"]?.isSeriesId() != true || registered["iid"]?.isSeriesId() != true) {
            throw RedfruitCloudException("红果账号设备尚未注册")
        }
        val signingDevice = registered.filterKeys { it in SIGNING_DEVICE_KEYS }
        val identity = VendorConstants.device + signingDevice + version
        val signer = Signer(device = identity, profileAware = false)
        val signed = signer.sign(
            "${origin}${path}",
            identity + params,
            body = body,
            identity = identity,
        )
        val url = signed.url.toHttpUrlOrNull()
            ?.takeIf { it.isHttps && it.host == host && it.port == 443 && it.encodedPath == path }
            ?: throw RedfruitCloudException("红果账号请求地址无效")
        val request = Request.Builder().url(url).apply {
            signed.headers.forEach { (name, value) ->
                if (!omitEmptyRequestTag || !name.equals("x-tt-request-tag", ignoreCase = true)) {
                    header(name, value)
                }
            }
            extraHeaders.forEach { (name, value) -> header(name, value) }
            val deviceCookies = registered.entries
                .filter { it.key.startsWith("cookie_") }
                .map { "${it.key.removePrefix("cookie_")}=${it.value}" }
                .toMutableList()
            if (registered["iid"] != null && cookie.substringBefore(';')
                    .trim().substringBefore('=').trim() != "install_id"
            ) {
                deviceCookies += "install_id=${registered.getValue("iid")}"
            }
            val cookieHeader = listOf(cookie, deviceCookies.joinToString("; "))
                .filter(String::isNotBlank)
                .joinToString("; ")
            if (cookieHeader.isNotBlank()) header("Cookie", cookieHeader)
            if (token.isNotBlank()) header("X-Tt-Token", token)
            if (body == null) get()
            else post(body.toRequestBody(JSON_MEDIA_TYPE))
        }.build()
        return request
    }

    private suspend fun requestVariants(
        credentials: RedfruitCredentials,
        paths: List<String>,
        params: Map<String, String> = emptyMap(),
    ): JSONObject {
        var last: RedfruitCloudException? = null
        for (path in paths) {
            try {
                return request(credentials, path, params)
            } catch (error: RedfruitCloudException) {
                if (error.httpStatus != 404 && error.httpStatus != 405) throw error
                last = error
            }
        }
        throw last ?: RedfruitCloudException("红果账号请求地址无效")
    }

    private suspend fun read(
        request: Request,
        acceptedCodes: Set<String> = setOf("0"),
        validateCode: Boolean = true,
    ): JSONObject = suspendCancellableCoroutine { continuation ->
        val call = http.newCall(request)
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                continuation.resumeWith(Result.failure(RedfruitCloudException("红果账号服务连接失败", issue = SyncIssue.classify(e))))
            }

            override fun onResponse(call: Call, response: Response) {
                continuation.resumeWith(
                    runCatching { response.use { it.readCloudJson(acceptedCodes, validateCode) } },
                )
            }
        })
    }

    private fun Response.readCloudJson(
        acceptedCodes: Set<String> = setOf("0"),
        validateCode: Boolean = true,
    ): JSONObject {
        if (!isSuccessful) {
            val message = when (code) {
                401 -> "红果账号会话已失效，请重新登录"
                429 -> "红果账号请求过于频繁，请稍后再试"
                else -> "红果账号读取失败（HTTP $code）"
            }
            throw RedfruitCloudException(message, authenticationRejected = code == 401, httpStatus = code)
        }
        val jsonBody = body ?: throw RedfruitCloudException("红果账号响应为空")
        val source = jsonBody.source()
        if (jsonBody.contentLength() > MAX_RESPONSE_BYTES || source.request(MAX_RESPONSE_BYTES + 1)) {
            throw RedfruitCloudException("红果账号响应超过大小限制")
        }
        val raw = source.readUtf8()
        val json = try {
            JSONObject(raw)
        } catch (_: JSONException) {
            throw RedfruitCloudException("红果账号返回的数据格式无效")
        }
        if (!validateCode) return json
        val code = json.exactNumber("code")
        val innerCode = json.optJSONObject("data")?.exactNumber("error_code")
        val codeOk = code != null && code in acceptedCodes
        val innerOk = innerCode == null || innerCode == "0" || innerCode in acceptedCodes
        if (!codeOk || !innerOk) {
            val safeCode = (innerCode?.takeUnless { it == "0" || it in acceptedCodes } ?: code)
                ?.takeIf { it.length <= 10 }
            val hint = if (safeCode == null) "" else "（$safeCode）"
            throw RedfruitCloudException("红果账号服务未确认读取成功$hint")
        }
        return json
    }

    internal companion object {
        const val DEFAULT_SUBSCRIBE_ITEM_TYPE = 18
        const val SUBSCRIBE_OP_SUBSCRIBE = 1
        const val SUBSCRIBE_OP_CANCEL = 2
        const val SUBSCRIBE_LIST_PATH_V1 = "/reading/user/subscribe/list/v1/"
        const val SUBSCRIBE_LIST_PATH_V = "/reading/user/subscribe/list/v"
        const val UNCOVER_SUBSCRIBE_PATH_V1 = "/reading/bookapi/search/uncover_subscribe/v1/"
        const val SUBSCRIBE_DELETE_PATH_V1 = "/reading/user/subscribe/delete/v1/"
        const val READER_REGISTER_KEY_PATH = "/reading/crypt/registerkey"
        const val READER_FULL_PATH = "/reading/reader/full/v"
        const val PASSPORT_ACCOUNT_INFO_PATH = "/passport/account/info/v2/"
        const val RESERVATIONS_DISCOVER_PAGE_SIZE = 20
        private const val API_ORIGIN = "https://api5-normal-sinfonlinea.fqnovel.com"
        val API_HOST = API_ORIGIN.toHttpUrl().host
        /** 剧评/commentapi 与列表同 host（sinfonlineb）。 */
        const val COMMENT_API_ORIGIN = "https://api5-normal-sinfonlineb.fqnovel.com"
        val COMMENT_API_HOST = COMMENT_API_ORIGIN.toHttpUrl().host
        val ACCOUNT_VERSION = mapOf(
            "version_code" to "72232",
            "manifest_version_code" to "72232",
            "update_version_code" to "72232",
            "pv_player" to "72232",
            "version_name" to "7.2.2.32",
        )
        // Assistant requests stay on the fixed first-party origin and the APK's built-in
        // content version. Never forward account credentials based on a remote manifest.
        private val ASSISTANT_VERSION = ACCOUNT_VERSION.mapValues { (key, _) ->
            if (key == "version_name") com.hongguo.watch.upstream.ContentProfile.VERSION_NAME
            else com.hongguo.watch.upstream.ContentProfile.VERSION_CODE
        }
        private val ASSISTANT_UA =
            "com.phoenix.read/${com.hongguo.watch.upstream.ContentProfile.VERSION_CODE} " +
                "(Linux; U; Android 16; zh_CN; 25053RT47C; Build/BP2A.250605.031.A3; " +
                "Cronet/TTNetVersion:04657795 2026-01-23 QuicVersion:c67e9834 2025-09-08)"
        const val MAX_RESPONSE_BYTES = 4L * 1024 * 1024
        const val MAX_HISTORY_PAGES = 24
        private const val UPLOAD_CONCURRENCY = 4
        const val HISTORY_UPDATE_BATCH_SIZE = 50
        const val HISTORY_UPDATE_PATH_V1 = "/reading/bookapi/read_history/update/v1/"
        const val HISTORY_UPDATE_PATH_V = "/reading/bookapi/read_history/update/v"
        const val PAGE_ROWS_LIMIT = 1000
        const val MAX_FAVORITE_ROWS = 12_000
        const val MAX_FAVORITE_DETAILS = 200
        const val MAX_CHASE_ROWS = 2_000
        const val MAX_LIKES_ROWS = 2_000
        const val MAX_RESERVATION_ROWS = 2_000
        const val LIKES_PAGE_SIZE = 100
        const val RESERVATIONS_PAGE_SIZE = 100
        /** DEX / aston：点赞 Digg ≈ 3（`UgcActionType` / DiggAction）。 */
        const val UGC_ACTION_TYPE_DIGG = 3
        /** DEX `DiggActionType.Digg` value。 */
        const val DIGG_ACTION_DIGG = 1
        /** DEX `DiggActionType.UnDigg` value（中间跳过 2）。 */
        const val DIGG_ACTION_UNDIGG = 3
        /** DEX `DiggTargetType.Comment`：NovelComment / 分集评论点赞。 */
        const val DIGG_TARGET_COMMENT = 1
        /** DEX `DiggTargetType.PlayletComment`：legacy Digg 枚举；剧评实际走 do_action。 */
        const val DIGG_TARGET_PLAYLET_COMMENT = 5
        const val DIGG_COMMENT_PATH_V1 = "/reading/ugc/novel_comment/digg/v1/"
        const val DIGG_COMMENT_PATH_V = "/reading/ugc/novel_comment/digg/v/"
        /** SaaS `CommentApiService` 剧评 Agree / CancelAgree。 */
        const val DO_ACTION_PATH_V1 = "/novel/commentapi/comment/do_action/v1/"
        /** `UgcActionObjectType.Comment`。 */
        const val UGC_ACTION_OBJECT_COMMENT = 2
        /** `UgcActionType.Agree` / `CancelAgree`。 */
        const val UGC_ACTION_AGREE = 8
        const val UGC_ACTION_CANCEL_AGREE = 9
        /** `UgcCommentGroupTypeOutter.Book`（剧评 serviceId）。 */
        const val COMMENT_TYPE_OUTTER_BOOK = 2
        /** `UgcCommentGroupTypeOutter.NewItem`（分集视频评论 serviceId）。 */
        const val COMMENT_TYPE_OUTTER_NEW_ITEM = 4
        /** 与 SeriesReviews / VendorConstants 一致。 */
        const val COMMENT_AID = 8662
        const val COMMENT_SOURCE = 4
        const val SERVER_CHANNEL = 18
        /** `CommentApiERR.RepeatDiggError`：重复点赞当作成功。 */
        const val COMMENT_API_REPEAT_DIGG = 103010
        const val FOLDER_LIST_PATH = "/reading/distribution/bookshelf_folder/list/v1/"
        const val FOLDER_DETAIL_PATH = "/reading/distribution/bookshelf_folder/detail/v1/"
        const val FOLDER_UPDATE_PATH = "/reading/distribution/bookshelf_folder/update/v1/"
        const val FOLDER_ITEM_UPDATE_PATH = "/reading/distribution/bookshelf_folder/item/update/v1/"
        const val FOLDER_OP_CREATE = 1L
        const val FOLDER_OP_DELETE = 2L
        const val FOLDER_OP_UPDATE = 3L
        const val FOLDER_ITEM_OP_ADD = 1
        const val FOLDER_ITEM_OP_REMOVE = 2
        const val FOLDER_ITEM_OP_MOVE = 3
        const val FOLDER_CONTENT_SHORT_SERIES = 1
        const val FOLDER_PAGE_SIZE = 20
        const val FOLDER_PREVIEW_LIMIT = 4
        const val MAX_FOLDER_PAGES = 50
        const val MAX_FOLDER_ROWS = 2_000
        const val MAX_FOLDER_ITEM_ROWS = 5_000
        const val FOLDER_NAME_MAX_UNITS = 15
        const val RECENT_PROGRESS_LIMIT = 50
        val JSON_MEDIA_TYPE = "application/json; charset=UTF-8".toMediaType()
        val SIGNING_DEVICE_KEYS = setOf("device_id", "iid", "cdid", "openudid")
    }
}

internal fun validatedFolderName(name: String): String {
    val trimmed = name.trim()
    // Kotlin String.length == UTF-16 code units（官方上限 15）
    if (trimmed.isEmpty() || trimmed.length > 15) {
        throw RedfruitCloudException("收藏夹名称需为 1 至 15 个字符")
    }
    return trimmed
}

internal fun parseBookshelfFolder(row: JSONObject): RedfruitBookshelfFolder? {
    val id = row.exactNumber("folder_id")?.toLongOrNull()?.takeIf { it > 0 } ?: return null
    val name = row.firstText("folder_name", "name").trim()
    if (name.isEmpty()) return null
    val covers = ArrayList<String>(4)
    val preview = row.optJSONArray("items")
    if (preview != null) {
        for (index in 0 until minOf(preview.length(), 4)) {
            val item = preview.optJSONObject(index) ?: continue
            val cover = folderItemCover(item)
            if (cover.isNotBlank()) covers.add(cover)
        }
    }
    val coverField = safeCover(row.firstText("folder_cover", "cover", "cover_url"))
    if (covers.isEmpty() && coverField.isNotBlank()) covers.add(coverField)
    return RedfruitBookshelfFolder(
        id = id,
        name = name,
        itemCount = row.boundedNumber("item_count", "count", max = 100_000).toInt(),
        published = when {
            row.has("is_publish") && !row.isNull("is_publish") -> row.optBoolean("is_publish")
            row.has("published") && !row.isNull("published") -> row.optBoolean("published")
            else -> row.booleanValue("is_publish") || row.booleanValue("published")
        },
        covers = covers,
    )
}

internal fun parseBookshelfFolderItem(row: JSONObject): RedfruitBookshelfFolderItem? {
    val video = row.optJSONObject("video_detail")
    val videoData = video?.optJSONObject("video_data")
    val itemId = row.validSeriesId("item_id", "item_id_str", "book_id_str", "book_id", "series_id_str", "series_id")
        ?: video?.validSeriesId("item_id", "book_id_str", "book_id", "series_id_str", "series_id")
        ?: videoData?.validSeriesId("series_id_str", "series_id", "book_id_str", "book_id")
        ?: return null
    val bookType = row.boundedNumber("book_type", max = 100).toInt()
        .takeIf { it > 0 }
        ?: video?.boundedNumber("book_type", max = 100)?.toInt()
        ?: 2
    val seriesId = videoData?.validSeriesId("series_id_str", "series_id", "book_id_str", "book_id")
        ?: video?.validSeriesId("series_id_str", "series_id", "book_id_str", "book_id")
        ?: row.validSeriesId("series_id_str", "series_id", "book_id_str", "book_id")
        ?: itemId.takeIf { bookType == 2 }
        ?: return null
    val title = row.firstText("series_title", "book_name", "title")
        .ifBlank { video?.firstText("series_title", "book_name", "title").orEmpty() }
        .ifBlank { videoData?.firstText("title", "book_name", "series_title").orEmpty() }
        .ifBlank { "剧集 $seriesId" }
    val contentType = row.boundedNumber("content_type", max = 10_000).toInt()
        .takeIf { it > 0 }
        ?: video?.boundedNumber("content_type", max = 10_000)?.toInt()
        ?: videoData?.boundedNumber("content_type", max = 10_000)?.toInt()
        ?: 1
    return RedfruitBookshelfFolderItem(
        itemId = itemId,
        seriesId = seriesId,
        title = title,
        cover = folderItemCover(row),
        episodeCount = maxOf(
            row.episodeCount(),
            video?.episodeCount() ?: 0,
            videoData?.episodeCount() ?: 0,
        ),
        contentType = contentType,
        bookType = bookType,
    )
}

private fun folderItemCover(row: JSONObject): String {
    val video = row.optJSONObject("video_detail")
    val videoData = video?.optJSONObject("video_data")
    return safeCover(
        row.firstText("series_cover_url", "thumb_url", "cover_url", "cover", "folder_cover")
            .ifBlank { video?.firstText("series_cover_url", "thumb_url", "cover_url", "cover").orEmpty() }
            .ifBlank { videoData?.firstText("cover", "cover_url", "thumb_url").orEmpty() },
    )
}

internal fun parseHistory(rows: JSONArray): List<WatchHistoryEntity> {
    val result = ArrayList<WatchHistoryEntity>(rows.length())
    for (index in 0 until rows.length()) {
        val row = rows.optJSONObject(index)
            ?: throw RedfruitCloudException("红果观看历史条目格式无效")
        if (row.booleanValue("is_delete")) continue
        val seriesId = row.validSeriesId("book_id_str", "series_id_str", "book_id", "series_id")
            ?: throw RedfruitCloudException("红果观看历史剧集编号无效")
        val video = row.optJSONObject("video_data") ?: row.optJSONObject("book_data")
        val count = maxOf(row.episodeCount(), video?.episodeCount() ?: 0)
        // /read_history/list can report the combined runtime of every episode as
        // "duration". Only a per-episode time is suitable for the progress bar.
        val singleDuration = row.boundedNumber("current_total_time", max = 86_400_000)
            .takeIf { it > 0 } ?: if (count <= 1) row.boundedNumber("duration", max = 86_400_000) else 0L
        result.add(
            WatchHistoryEntity(
                seriesId = seriesId,
                seriesTitle = row.firstText("book_name", "series_title", "title").ifBlank { "剧集 $seriesId" },
                cover = safeCover(row.firstText("thumb_url", "series_cover_url", "cover_url")),
                episodeId = row.validSeriesId("vid_str", "item_id_str", "vid", "item_id").orEmpty(),
                episodeNumber = row.boundedNumber("vid_index", "episode_number", max = 100_000).toInt(),
                positionMs = row.boundedNumber("current_play_position", "current_play_time", max = 86_400_000),
                durationMs = singleDuration,
                updatedAt = row.epochMillis("read_timestamp_ms", "last_watch_time"),
                source = SeriesSource.APP.name,
                episodeCount = count,
            ),
        )
    }
    return result
}

internal fun parseFavorites(rows: JSONArray): List<FavoriteEntity> {
    val result = linkedMapOf<String, FavoriteEntity>()
    for (index in 0 until rows.length()) {
        val row = rows.optJSONObject(index)
            ?: throw RedfruitCloudException("红果云端收藏条目格式无效")
        val video = row.optJSONObject("video_data") ?: row
        val seriesId = row.validSeriesId("series_id_str", "book_id_str", "series_id", "book_id")
            ?: video.validSeriesId("series_id_str", "book_id_str", "series_id", "book_id")
            ?: throw RedfruitCloudException("红果收藏剧集编号无效")
        val favorite = FavoriteEntity(
            seriesId = seriesId,
            seriesTitle = row.firstText("series_title", "book_name", "title")
                .ifBlank { video.firstText("title", "book_name", "series_title") },
            cover = safeCover(
                row.firstText("series_cover_url", "thumb_url", "cover_url", "cover")
                    .ifBlank { video.firstText("cover", "cover_url", "thumb_url") },
            ),
            source = SeriesSource.APP.name,
            episodeCount = maxOf(row.episodeCount(), video.episodeCount()),
            updatedAt = row.epochMillis("collect_time"),
        )
        val previous = result[seriesId]
        if (previous == null || previous.updatedAt < favorite.updatedAt) result[seriesId] = favorite
    }
    return result.values.sortedByDescending { it.updatedAt }
}

internal fun parseChaseBooks(rows: JSONArray): List<RedfruitChaseBook> {
    val result = linkedMapOf<String, RedfruitChaseBook>()
    for (index in 0 until rows.length()) {
        val row = rows.optJSONObject(index) ?: continue
        val nested = row.optJSONObject("video_data")
            ?: row.optJSONObject("book_data")
            ?: row.optJSONObject("chase_book_data")
            ?: row
        val seriesId = row.validSeriesId("series_id_str", "book_id_str", "series_id", "book_id")
            ?: nested.validSeriesId("series_id_str", "book_id_str", "series_id", "book_id")
            ?: continue
        val episodeCount = maxOf(row.episodeCount(), nested.episodeCount())
        val lastSerial = row.boundedNumber("last_serial_count", "last_episode_cnt", max = 100_000).toInt()
            .takeIf { it > 0 }
            ?: nested.boundedNumber("last_serial_count", "last_episode_cnt", max = 100_000).toInt()
        val chased = row.booleanValue("is_chased_updates") ||
            nested.booleanValue("is_chased_updates") ||
            row.booleanValue("is_chase_book") ||
            nested.booleanValue("is_chase_book") ||
            (episodeCount > 0 && lastSerial > 0 && episodeCount > lastSerial)
        val item = RedfruitChaseBook(
            seriesId = seriesId,
            seriesTitle = row.firstText("series_title", "book_name", "title")
                .ifBlank { nested.firstText("title", "book_name", "series_title") }
                .ifBlank { "剧集 $seriesId" },
            cover = safeCover(
                row.firstText("series_cover_url", "thumb_url", "cover_url", "cover")
                    .ifBlank { nested.firstText("cover", "cover_url", "thumb_url") },
            ),
            episodeCount = episodeCount,
            lastSerialCount = lastSerial,
            isChasedUpdates = chased,
        )
        result[seriesId] = item
    }
    return result.values.toList()
}

internal fun parseLikedSeries(rows: JSONArray): List<RedfruitLikedSeries> {
    val result = linkedMapOf<String, RedfruitLikedSeries>()
    for (index in 0 until rows.length()) {
        val row = rows.optJSONObject(index) ?: continue
        val nested = row.optJSONObject("video_data")
            ?: row.optJSONObject("book_data")
            ?: row.optJSONObject("object_data")
            ?: row.optJSONObject("action_data")
            ?: row.optJSONObject("item")
            ?: row
        val seriesId = row.validSeriesId(
            "series_id_str", "book_id_str", "object_id_str", "object_id",
            "series_id", "book_id", "item_id_str", "item_id",
        ) ?: nested.validSeriesId(
            "series_id_str", "book_id_str", "object_id_str", "object_id",
            "series_id", "book_id", "item_id_str", "item_id",
        ) ?: continue
        val likedAt = row.epochMillis("action_time", "digg_time", "create_time", "modify_time")
            .takeIf { it > 0 }
            ?: nested.epochMillis("action_time", "digg_time", "create_time", "modify_time")
        val item = RedfruitLikedSeries(
            seriesId = seriesId,
            seriesTitle = row.firstText("series_title", "book_name", "title", "object_name")
                .ifBlank { nested.firstText("title", "book_name", "series_title", "object_name") },
            cover = safeCover(
                row.firstText("series_cover_url", "thumb_url", "cover_url", "cover")
                    .ifBlank { nested.firstText("cover", "cover_url", "thumb_url") },
            ),
            episodeCount = maxOf(row.episodeCount(), nested.episodeCount()),
            likedAt = likedAt,
        )
        val previous = result[seriesId]
        if (previous == null || previous.likedAt < item.likedAt) result[seriesId] = item
    }
    return result.values.sortedByDescending { it.likedAt }
}

internal fun parseReservations(
    rows: JSONArray,
    defaultSubscribed: Boolean = true,
    fallbackOnline: Boolean? = null,
): List<RedfruitReservation> {
    val result = linkedMapOf<String, RedfruitReservation>()
    for (index in 0 until rows.length()) {
        val row = rows.optJSONObject(index) ?: continue
        val nested = row.optJSONObject("subscribe_data")
            ?: row.optJSONObject("video_data")
            ?: row.optJSONObject("book_data")
            ?: row.optJSONObject("subscribe_item")
            ?: row.optJSONObject("item")
            ?: row
        val online = reservationOnline(row, nested) ?: fallbackOnline
        val subscribeItemId = row.validSeriesId(
            "item_id_str", "item_id", "subscribe_item_id", "series_id_str",
            "book_id_str", "object_id_str", "series_id", "book_id", "object_id",
        )
        val nestedSeriesId = nested.validSeriesId(
            "series_id_str", "series_id", "book_id_str", "book_id",
            "subscribe_item_id", "object_id_str", "object_id", "item_id_str", "item_id",
        )
        val seriesId = if (online == true) {
            nestedSeriesId ?: subscribeItemId
        } else {
            row.validSeriesId(
                "series_id_str", "book_id_str", "subscribe_item_id", "object_id_str",
                "series_id", "book_id", "object_id", "item_id_str", "item_id",
            ) ?: nestedSeriesId
        } ?: continue
        val hotText = reservationHotText(row, nested)
        val hotValue = row.boundedNumber("hot_value", "hot_score", "hot_val", max = 9_999_999_999_999)
            .takeIf { it > 0 }
            ?: nested.boundedNumber("hot_value", "hot_score", "hot_val", max = 9_999_999_999_999)
        val subscribedAt = row.epochMillis("subscribe_time", "create_time", "modify_time")
            .takeIf { it > 0 }
            ?: nested.epochMillis("subscribe_time", "create_time", "modify_time")
        val title = if (online == true) {
            nested.firstText("title", "book_name", "series_title", "name")
                .ifBlank { row.firstText("name", "series_title", "book_name", "title") }
        } else {
            row.firstText("name", "series_title", "book_name", "title")
                .ifBlank { nested.firstText("title", "book_name", "series_title", "name") }
        }
        val cover = safeCover(
            row.firstText("cover", "series_cover_url", "thumb_url", "cover_url")
                .ifBlank { nested.firstText("cover", "cover_url", "thumb_url", "series_cover_url") },
        )
        val itemType = row.boundedNumber("item_type", max = 10_000).toInt()
            .takeIf { it > 0 } ?: RedfruitCloudLibrary.DEFAULT_SUBSCRIBE_ITEM_TYPE
        val hasSubscribed = row.explicitBoolean("has_subscribed")
            ?: nested.explicitBoolean("has_subscribed")
            ?: defaultSubscribed
        val expectedPublishTimeSec = row.boundedNumber(
            "expected_publish_time", "schedule_publish_time",
            max = 99_999_999_999_999L,
        ).let { if (it > 9_999_999_999L) it / 1_000L else it }
        val expectedText = row.firstText("expected_rec_text")
            .ifBlank { row.optJSONObject("rec_text_item")?.firstText("recommend_text", "text").orEmpty() }
            .ifBlank { nested.optJSONObject("rec_text_item")?.firstText("recommend_text", "text").orEmpty() }
            .ifBlank { row.optJSONObject("tag_info")?.firstText("text").orEmpty() }
            .trim()
        val subInfo = row.firstText("sub_info", "recommend_reason")
            .ifBlank { reservationSubTitle(row, nested, exclude = hotText) }
            .trim()
        val description = row.firstText("item_desc", "video_desc", "abstract")
            .ifBlank { nested.firstText("video_desc", "item_desc", "abstract") }
            .trim()
        val item = RedfruitReservation(
            seriesId = seriesId,
            seriesTitle = title,
            cover = cover,
            episodeCount = maxOf(row.episodeCount(), nested.episodeCount()),
            hotValue = hotValue,
            hotText = hotText,
            online = online,
            subscribedAt = subscribedAt,
            subscribeItemId = subscribeItemId ?: seriesId,
            itemType = itemType,
            hasSubscribed = hasSubscribed,
            description = description,
            expectedPublishTimeSec = expectedPublishTimeSec,
            expectedText = expectedText,
            subInfo = subInfo,
        )
        val previous = result[seriesId]
        if (previous == null || previous.subscribedAt < item.subscribedAt) result[seriesId] = item
    }
    return result.values.sortedByDescending { it.subscribedAt }
}

private fun reservationHotText(row: JSONObject, nested: JSONObject): String {
    val direct = row.firstText("hot_score_text", "hot_text")
        .ifBlank { nested.firstText("hot_score_text", "hot_text") }
        .trim()
    if (direct.isNotBlank()) return direct
    val lists = listOfNotNull(
        row.optJSONArray("sub_title_list"),
        row.optJSONArray("secondary_info_list"),
        nested.optJSONObject("video_detail")?.optJSONArray("sub_title_list"),
        nested.optJSONArray("sub_title_list"),
        nested.optJSONArray("secondary_info_list"),
    )
    for (secondary in lists) {
        for (i in 0 until secondary.length()) {
            val content = secondary.optJSONObject(i)?.firstText("content", "text", "title")
                ?.trim()
                .orEmpty()
            if (content.contains("热度") || content.contains("预约")) return content
        }
    }
    return ""
}

private fun reservationSubTitle(row: JSONObject, nested: JSONObject, exclude: String): String {
    val lists = listOfNotNull(
        row.optJSONArray("sub_title_list"),
        nested.optJSONObject("video_detail")?.optJSONArray("sub_title_list"),
        row.optJSONArray("secondary_info_list"),
        nested.optJSONArray("secondary_info_list"),
    )
    val parts = LinkedHashSet<String>()
    for (list in lists) {
        for (i in 0 until list.length()) {
            val text = list.optJSONObject(i)?.firstText("content", "text", "title")?.trim().orEmpty()
            if (text.isNotBlank() && text != exclude) parts += text
            if (parts.size >= 2) break
        }
        if (parts.isNotEmpty()) break
    }
    return parts.joinToString(" · ")
}

private fun reservationOnline(row: JSONObject, nested: JSONObject): Boolean? {
    row.explicitBoolean("is_online")?.let { return it }
    nested.explicitBoolean("is_online")?.let { return it }
    when {
        row.booleanValue("already_online") || nested.booleanValue("already_online") -> return true
        row.booleanValue("to_be_online") || nested.booleanValue("to_be_online") -> return false
        row.booleanValue("not_online") || nested.booleanValue("not_online") -> return false
    }
    val status = row.firstText("online_status", "subscribe_status", "status")
        .ifBlank { nested.firstText("online_status", "subscribe_status", "status") }
        .lowercase()
    return when {
        status.contains("online") && !status.contains("not") -> true
        status.contains("offline") || status.contains("待上线") -> false
        status.contains("已上线") -> true
        else -> null
    }
}

private fun JSONObject.explicitBoolean(key: String): Boolean? {
    if (!has(key) || isNull(key)) return null
    val raw = opt(key)
    if (raw is Boolean) return raw
    val text = raw?.toString()?.trim().orEmpty()
    return when {
        text == "1" || text.equals("true", ignoreCase = true) -> true
        text == "0" || text.equals("false", ignoreCase = true) -> false
        else -> null
    }
}

private fun firstPresentArray(data: JSONObject, vararg keys: String): JSONArray? {
    for (key in keys) {
        if (!data.has(key) || data.isNull(key)) continue
        val value = data.opt(key)
        when (value) {
            is JSONArray -> return value
            is JSONObject -> {
                // 单对象包一层，便于宽松兼容
                val wrapped = JSONArray()
                wrapped.put(value)
                return wrapped
            }
        }
    }
    return null
}

private fun JSONObject.requireCloudData(): JSONObject =
    optJSONObject("data") ?: throw RedfruitCloudException("红果账号响应缺少数据")

private fun JSONObject.requiredArray(
    key: String,
    label: String,
    max: Int,
    nullMeansEmpty: Boolean = false,
): JSONArray {
    if (nullMeansEmpty && has(key) && isNull(key)) return JSONArray()
    val rows = optJSONArray(key) ?: throw RedfruitCloudException("红果响应缺少$label")
    if (rows.length() > max) throw RedfruitCloudException("${label}超出本次读取范围")
    return rows
}

/** Android's JSON parser can return a Double for an out-of-range integer. Never round an ID. */
private fun JSONObject.exactNumber(key: String): String? = when (val value = opt(key)) {
    is Int, is Long, is BigInteger -> value.toString()
    is String -> value.trim().takeIf { it.matches(decimalPattern) }
    else -> null
}

private fun JSONObject.validSeriesId(vararg keys: String): String? =
    keys.firstNotNullOfOrNull { exactNumber(it)?.takeIf(String::isSeriesId) }

private fun JSONObject.validAccountId(vararg keys: String): String? = keys.firstNotNullOfOrNull { key ->
    val value = opt(key)
    val text = if (value is String) value.trim() else exactNumber(key)
    text?.takeIf { it.matches(accountIdPattern) && it.any { char -> char != '0' } }
}

private fun JSONObject.firstText(vararg keys: String): String =
    keys.firstNotNullOfOrNull { str(it).takeIf(String::isNotBlank) }.orEmpty()

private fun JSONObject.boundedNumber(vararg keys: String, max: Long): Long =
    keys.firstNotNullOfOrNull { exactNumber(it)?.toLongOrNull()?.takeIf { value -> value in 0..max } } ?: 0

private fun JSONObject.epochMillis(vararg keys: String): Long =
    boundedNumber(*keys, max = 99_999_999_999_999).let { if (it in 1..9_999_999_999) it * 1_000 else it }

private fun JSONObject.episodeCount(): Int =
    boundedNumber("episode_cnt", "episode_count", "drama_chapter_number", max = 100_000).toInt()

private fun JSONObject.booleanValue(key: String): Boolean = str(key).let { it == "1" || it.equals("true", true) }

private fun JSONObject.hasExplicitGuestState(): Boolean =
    booleanValue("is_guest") || listOf("is_login", "has_login").any { key ->
        str(key).let { it == "0" || it.equals("false", true) }
    }

private fun JSONObject.confirmsLogin(): Boolean = booleanValue("is_login") || booleanValue("has_login")

private fun String.isSafeHeader(): Boolean = length <= 24_000 && all { it in ' '..'~' }

private fun String.isSeriesId(): Boolean = length in 1..30 && all { it in '0'..'9' } && any { it != '0' }

private val decimalPattern = Regex("-?[0-9]{1,30}")
private val accountIdPattern = Regex("[A-Za-z0-9_+./=:#-]{1,160}")

private fun safeCover(raw: String): String {
    val normalized = CoverUrls.normalize(raw).toHttpUrlOrNull() ?: return ""
    if (!normalized.isHttps || normalized.username.isNotEmpty() || normalized.password.isNotEmpty()) return ""
    return normalized.toString()
}

/**
 * 账号资料字段解析（纯函数，便于单测）。
 * 头像不用 [CoverUrls]（那是剧封 HEIC 改写），只要安全 HTTPS URL。
 */
internal object RedfruitProfileParser {
    fun avatarUrl(data: JSONObject): String {
        val raw = data.firstText(
            "avatar_url",
            "expand_avatar_url",
            "user_avatar",
            "large_avatar",
            "thumb_avatar",
            "user_image",
            "avatar",
        )
        return safeAvatarUrl(raw)
    }

    fun safeAvatarUrl(raw: String): String {
        val cleaned = com.hongguo.watch.upstream.cleanUrl(raw)
        if (cleaned.isBlank()) return ""
        val withScheme = when {
            cleaned.startsWith("https://", ignoreCase = true) -> cleaned
            cleaned.startsWith("http://", ignoreCase = true) -> "https://" + cleaned.substring(7)
            cleaned.startsWith("//") -> "https:$cleaned"
            else -> return ""
        }
        val url = withScheme.toHttpUrlOrNull() ?: return ""
        if (!url.isHttps || url.username.isNotEmpty() || url.password.isNotEmpty()) return ""
        if (url.host.isBlank()) return ""
        return url.toString()
    }
}
