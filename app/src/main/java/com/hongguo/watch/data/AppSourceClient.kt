package com.hongguo.watch.data

import android.content.Context
import android.os.Process
import android.os.SystemClock
import com.hongguo.watch.data.model.AiRecommendedSeries
import com.hongguo.watch.data.model.AiSearchState
import com.hongguo.watch.data.model.Audiobook
import com.hongguo.watch.data.model.AudiobookChapter
import com.hongguo.watch.data.model.AudiobookDetail
import com.hongguo.watch.data.model.AudiobookPage
import com.hongguo.watch.data.model.AudiobookStream
import com.hongguo.watch.data.model.CatalogPage
import com.hongguo.watch.data.model.HomeCategory
import com.hongguo.watch.data.model.RelatedWork
import com.hongguo.watch.data.model.SearchPage
import com.hongguo.watch.data.model.Series
import com.hongguo.watch.data.model.SeriesDetail
import com.hongguo.watch.data.model.SeriesSource
import com.hongguo.watch.data.model.StreamInfo
import com.hongguo.watch.player.PlayerDiagLog
import com.hongguo.watch.player.deviceByteVc2Policy
import com.hongguo.watch.upstream.AiSearchParser
import com.hongguo.watch.upstream.AiSearchPhase
import com.hongguo.watch.upstream.AiSearchSnapshot
import com.hongguo.watch.upstream.AudiobookParser
import com.hongguo.watch.upstream.ByteVc2Policy
import com.hongguo.watch.upstream.DanmakuIdentityException
import com.hongguo.watch.upstream.DanmakuWindow
import com.hongguo.watch.upstream.DeviceRegister
import com.hongguo.watch.upstream.EmptyPlaybackResponseException
import com.hongguo.watch.upstream.EpisodeCommentPage
import com.hongguo.watch.upstream.EpisodeComments
import com.hongguo.watch.upstream.HevcSearch
import com.hongguo.watch.upstream.SeriesReviewPage
import com.hongguo.watch.upstream.SeriesReviews
import com.hongguo.watch.upstream.LadderParseResult
import com.hongguo.watch.upstream.MetaSecPlayback
import com.hongguo.watch.upstream.MobilePlayback
import com.hongguo.watch.upstream.PlaybackProxyClient
import com.hongguo.watch.upstream.PlaybackSourceException
import com.hongguo.watch.upstream.RegisteredCommentIdentity
import com.hongguo.watch.upstream.Rendition
import com.hongguo.watch.upstream.RequestScope
import com.hongguo.watch.upstream.Signer
import com.hongguo.watch.upstream.StreamFailover
import com.hongguo.watch.upstream.StreamLadder
import com.hongguo.watch.upstream.TimedComments
import com.hongguo.watch.upstream.VendorConstants
import com.hongguo.watch.upstream.objects
import com.hongguo.watch.upstream.str
import okhttp3.CookieJar
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.ConcurrentHashMap

/**
 * 默认片源：开源 App 族上游（对照 N3urda/hongguoTV Signer / DeviceRegister / MobilePlayback，
 * 以及 jackotom/hongguo-drama 的 App 分集 preload）。
 *
 * 不依赖本地 Node 桥。
 */
class AppSourceClient(
    context: Context,
    private val client: OkHttpClient = defaultClient(),
    /**
     * 登录后把账号 Cookie/Token 并入评论列表，才能带回 `user_digged`。
     * 返回 `cookieHeader` to `token`；游客为 null。
     */
    private val commentListAuthProvider: () -> Pair<String, String>? = { null },
) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val signer = Signer()
    private val clock: () -> Long = System::currentTimeMillis
    private val relatedCache = ConcurrentHashMap<String, List<RelatedWork>>()
    private val sameIpCache = ConcurrentHashMap<String, List<RelatedWork>>()
    private val playbackIdentityRefreshLock = Any()
    private var lastPlaybackIdentityRefreshAtMs: Long? = null
    private val timedComments by lazy {
        TimedComments(
            identityProvider = ::requireCommentIdentity,
            transport = { episodeId, payload, identity ->
                postCommentList(
                    episodeId = episodeId,
                    payload = payload,
                    identity = identity,
                    commentSource = TimedComments.COMMENT_SOURCE,
                    serverChannel = TimedComments.SERVER_CHANNEL,
                )
            },
        )
    }
    private val episodeComments by lazy {
        EpisodeComments(
            identityProvider = ::requireCommentIdentity,
            transport = { episodeId, payload, identity ->
                postCommentList(
                    episodeId = episodeId,
                    payload = payload,
                    identity = identity,
                    commentSource = EpisodeComments.COMMENT_SOURCE,
                    serverChannel = EpisodeComments.SERVER_CHANNEL,
                )
            },
        )
    }
    private val seriesReviews by lazy {
        SeriesReviews(
            identityProvider = ::requireCommentIdentity,
            transport = { seriesId, payload, identity ->
                postCommentList(
                    episodeId = seriesId,
                    payload = payload,
                    identity = identity,
                    commentSource = SeriesReviews.COMMENT_SOURCE,
                    serverChannel = SeriesReviews.SERVER_CHANNEL,
                )
            },
            episodeComments = episodeComments,
        )
    }

    fun search(query: String, page: Int = 1): SearchPage {
        val keyword = query.trim()
        require(keyword.isNotEmpty()) { "请输入搜索词" }
        ensureDevice()

        val values = VendorConstants.device.toMutableMap()
        for (k in listOf("version_code", "manifest_version_code", "update_version_code", "pv_player")) {
            values[k] = "72232"
        }
        values["version_name"] = "7.2.2.32"
        values["device_id"] = prefs.getString(KEY_DEVICE_ID, "").orEmpty()
        values["iid"] = prefs.getString(KEY_IID, "").orEmpty()
        values["cdid"] = prefs.getString(KEY_CDID, "").orEmpty()
        values.putAll(
            linkedMapOf(
                "query" to keyword,
                "count" to "20",
                "offset" to ((page - 1) * 20).toString(),
                "tab_type" to "11",
                "bookshelf_search_plan" to "4",
                "use_correct" to "true",
                "user_is_login" to "0",
            ),
        )

        val signed = signer.sign(
            "https://api5-normal-sinfonlinea.fqnovel.com/reading/bookapi/search/tab/v",
            values,
        )
        val data = JSONObject(execute(signed))
        if (data.optInt("code", -1) != 0) throw IllegalStateException("App 搜索暂不可用")
        val tabs = data.optJSONArray("search_tabs")
            ?: data.optJSONObject("data")?.optJSONArray("search_tabs")
            ?: throw IllegalStateException("搜索格式异常")
        val tab = tabs.objects().firstOrNull { it.optInt("tab_type") == 11 }
            ?: throw IllegalStateException("短剧搜索暂不可用")

        val items = mutableListOf<Series>()
        val seen = HashSet<String>()
        for (cell in (tab.optJSONArray("data") ?: JSONArray()).objects()) {
            val cells = mutableListOf(cell)
            runCatching { JSONObject(cell.str("lynx_data")).optJSONArray("cell_data")?.objects() }
                .getOrNull()
                ?.let { cells.addAll(it) }
            for (row in cells) {
                val video = row.optJSONArray("video_data")?.objects()?.firstOrNull() ?: continue
                val id = video.str("series_id").ifEmpty {
                    row.str("book_id").ifEmpty { row.str("search_result_id") }
                }
                if (!SERIES_ID.matches(id) || !seen.add(id)) continue
                val title = row.optJSONObject("search_high_light")
                    ?.optJSONObject("title")
                    ?.str("text")
                    .orEmpty()
                    .ifEmpty { video.str("title").ifEmpty { row.str("cell_name") } }
                if (title.isBlank()) continue
                val count = video.optInt("episode_cnt")
                items += Series(
                    id = id,
                    title = title,
                    cover = safeCover(video.str("cover").ifEmpty { video.str("cover_url") }),
                    description = video.str("video_desc"),
                    episodeCount = count,
                    tags = emptyList(),
                    source = SeriesSource.APP,
                )
            }
        }
        return SearchPage(
            items = items,
            page = page.coerceAtLeast(1),
            hasMore = tab.optBoolean("has_more", false) && page < 100,
        )
    }

    /** 书城听书推荐流：`GET .../reading/bookapi/bookmall/tab/v1/`（`bottom_tab_type=0, tab_type=5`）。 */
    fun fetchAudiobookFeed(
        offset: Int = 0,
        sessionId: String = "",
    ): AudiobookPage {
        require(offset in 0..100_000)
        ensureDevice()
        val values = audioIdentity().toMutableMap()
        values.putAll(
            linkedMapOf(
                "tab_type" to "5",
                "bottom_tab_type" to "0",
                "landing_bottom_tab_type" to "0",
                "offset" to offset.toString(),
                "client_req_type" to if (offset == 0) "1" else "2",
            ),
        )
        if (sessionId.isNotBlank()) values["session_id"] = sessionId
        val cookies = registerCookies()
        var last: Exception? = null
        for (host in FEED_HOSTS) {
            try {
                val signed = signer.sign("https://$host/reading/bookapi/bookmall/tab/v1/", values)
                val root = JSONObject(execute(signed, cookies))
                root.requireAppSuccess("听书推荐暂不可用")
                val page = AudiobookParser.parseBookmallFeed(root, offset, ::safeCover)
                if (page.items.isNotEmpty()) return page
                throw IllegalStateException("听书推荐未返回内容")
            } catch (e: Exception) {
                last = e
            }
        }
        throw IllegalStateException(last?.message ?: "听书推荐暂时无法加载", last)
    }

    /** 听书搜索：`GET .../reading/bookapi/search/tab/v`（`tab_type=2`, `72232`）。 */
    fun searchAudiobooks(query: String, page: Int = 1): AudiobookPage {
        val keyword = query.trim()
        require(keyword.isNotEmpty()) { "请输入听书关键词" }
        ensureDevice()
        val offset = ((page - 1).coerceAtLeast(0)) * 12
        val values = VendorConstants.device.toMutableMap()
        for (k in listOf("version_code", "manifest_version_code", "update_version_code", "pv_player")) {
            values[k] = "72232"
        }
        values["version_name"] = "7.2.2.32"
        values["device_id"] = prefs.getString(KEY_DEVICE_ID, "").orEmpty()
        values["iid"] = prefs.getString(KEY_IID, "").orEmpty()
        values["cdid"] = prefs.getString(KEY_CDID, "").orEmpty()
        values.putAll(
            linkedMapOf(
                "query" to keyword,
                "count" to "12",
                "offset" to offset.toString(),
                "tab_type" to "2",
                "bookshelf_search_plan" to "4",
                "use_correct" to "true",
                "user_is_login" to "0",
            ),
        )
        val cookies = registerCookies()
        val signed = signer.sign(
            "https://api5-normal-sinfonlinea.fqnovel.com/reading/bookapi/search/tab/v",
            values,
        )
        val root = JSONObject(execute(signed, cookies))
        if (root.optInt("code", -1) != 0) throw IllegalStateException("听书搜索暂不可用")
        return AudiobookParser.parseSearchTab(root, offset, ::safeCover)
    }

    /** 听书详情 + 音色列表 + 全部章节目录（匿名零登录）。 */
    fun fetchAudiobookDetail(bookId: String, knownBook: Audiobook? = null): AudiobookDetail {
        val id = bookId.trim()
        require(SERIES_ID.matches(id)) { "无效有声书 ID" }
        ensureDevice()
        val cookies = registerCookies()

        fun getOnFeedHost(path: String, extra: Map<String, String>): JSONObject {
            val values = audioIdentity().toMutableMap().apply { putAll(extra) }
            var last: Exception? = null
            for (host in FEED_HOSTS) {
                try {
                    val signed = signer.sign("https://$host$path", values)
                    val root = JSONObject(execute(signed, cookies))
                    if (root.optInt("code", 0) == 0) return root
                    last = IllegalStateException(root.str("message").ifBlank { "上游错误 ${root.optInt("code")}" })
                } catch (e: Exception) {
                    last = e
                }
            }
            throw IllegalStateException(last?.message ?: "听书数据获取失败", last)
        }

        val detailRoot = runCatching {
            getOnFeedHost("/reading/bookapi/audio/detail/", mapOf("book_id" to id))
        }.getOrNull()
        val detailData = detailRoot?.optJSONObject("data")

        val toneRoot = runCatching {
            getOnFeedHost("/reading/bookapi/audio/toneinfo/", mapOf("book_id" to id))
        }.getOrNull()
        val toneData = toneRoot?.optJSONObject("data")
        val (tones, defaultToneId) = if (toneData != null) {
            AudiobookParser.parseTones(toneData)
        } else {
            emptyList<com.hongguo.watch.data.model.AudiobookTone>() to 0L
        }

        val dirRootPrimary = runCatching {
            getOnFeedHost(
                "/reading/bookapi/directory/all_items/v",
                mapOf("book_id" to id, "need_version" to "true", "book_type" to "1"),
            )
        }.getOrNull()
        val dirDataPrimary = dirRootPrimary?.optJSONObject("data")
        var chapters: List<AudiobookChapter> =
            if (dirDataPrimary != null) AudiobookParser.parseDirectory(dirDataPrimary, id) else emptyList()
        var dirBookInfo = dirDataPrimary?.optJSONObject("book_info")

        if (chapters.isEmpty()) {
            val dirRootFallback = runCatching {
                getOnFeedHost(
                    "/reading/bookapi/directory/all_items/v",
                    mapOf("book_id" to id, "need_version" to "true", "book_type" to "0"),
                )
            }.getOrNull()
            val dirDataFallback = dirRootFallback?.optJSONObject("data")
            if (dirDataFallback != null) {
                chapters = AudiobookParser.parseDirectory(dirDataFallback, id)
                if (dirBookInfo == null) dirBookInfo = dirDataFallback.optJSONObject("book_info")
            }
        }
        if (chapters.isEmpty()) {
            throw IllegalStateException("该有声书暂无可播放章节")
        }

        val toneBookObj = toneData?.optJSONArray("book_infos")?.optJSONObject(0)
        val parsedBook = listOfNotNull(detailData, toneBookObj, dirBookInfo)
            .firstNotNullOfOrNull { AudiobookParser.parseBook(it, ::safeCover) }

        val mergedBook = when {
            parsedBook != null && knownBook != null -> parsedBook.copy(
                title = parsedBook.title.ifBlank { knownBook.title },
                cover = parsedBook.cover.ifBlank { knownBook.cover },
                author = parsedBook.author.ifBlank { knownBook.author },
                abstractText = parsedBook.abstractText.ifBlank { knownBook.abstractText },
                chapterCount = maxOf(parsedBook.chapterCount, chapters.size),
                score = parsedBook.score.ifBlank { knownBook.score },
                listenCountText = parsedBook.listenCountText.ifBlank { knownBook.listenCountText },
                tags = parsedBook.tags.ifEmpty { knownBook.tags },
                isHumanNarrated = tones.any { it.isHuman } || parsedBook.isHumanNarrated,
            )
            parsedBook != null -> parsedBook.copy(
                chapterCount = maxOf(parsedBook.chapterCount, chapters.size),
                isHumanNarrated = tones.any { it.isHuman } || parsedBook.isHumanNarrated,
            )
            knownBook != null -> knownBook.copy(
                chapterCount = maxOf(knownBook.chapterCount, chapters.size),
                isHumanNarrated = tones.any { it.isHuman } || knownBook.isHumanNarrated,
            )
            else -> Audiobook(
                id = id,
                title = "有声书",
                chapterCount = chapters.size,
                isHumanNarrated = tones.any { it.isHuman },
            )
        }

        return AudiobookDetail(
            book = mergedBook,
            tones = tones,
            defaultToneId = defaultToneId,
            chapters = chapters,
        )
    }

    /**
     * 获取单章音频流（含 `MediaCrypto.deriveKey` 派生密钥）。
     * 优先 `GET /reading/reader/audio/playinfo/`，失败回退 `POST /reading/bookapi/audio/playurl/`；
     * 若命中 `NO_THIS_TONE`（真人/AI 音色不匹配），自动试探备选 tone_id。
     */
    fun fetchAudiobookStream(
        bookId: String,
        chapterId: String,
        toneId: Long,
    ): AudiobookStream {
        val bid = bookId.trim()
        val cid = chapterId.trim()
        require(SERIES_ID.matches(bid) && SERIES_ID.matches(cid)) { "无效章节参数" }
        ensureDevice()
        val cookies = registerCookies()
        val tonesToTry = buildList {
            add(toneId)
            if (toneId != 0L) add(0L)
            if (toneId != 1L) add(1L)
            if (toneId != 74L) add(74L)
        }

        var lastError: Exception? = null
        for (candidateTone in tonesToTry) {
            var noSuchTone = false
            for (host in FEED_HOSTS) {
                // 1) GET /reading/reader/audio/playinfo/
                try {
                    val values = audioIdentity().toMutableMap().apply {
                        put("book_id", bid)
                        put("item_ids", cid)
                        put("tone_id", candidateTone.toString())
                    }
                    val signed = signer.sign("https://$host/reading/reader/audio/playinfo/", values)
                    val root = JSONObject(execute(signed, cookies))
                    val code = root.optInt("code", 0)
                    val msg = root.str("message")
                    if (AudiobookParser.isNoSuchToneError(code, msg)) {
                        noSuchTone = true
                        break
                    }
                    AudiobookParser.parsePlayStream(root, candidateTone)?.let { return it }
                } catch (e: Exception) {
                    lastError = e
                }
                // 2) Fallback: POST /reading/bookapi/audio/playurl/ (numeric IDs)
                val bidNum = bid.toLongOrNull()
                val cidNum = cid.toLongOrNull()
                if (bidNum != null && cidNum != null) {
                    try {
                        val bodyBytes = JSONObject()
                            .put("book_id", bidNum)
                            .put("item_id", cidNum)
                            .put("tone_id", candidateTone)
                            .toString()
                            .toByteArray(Charsets.UTF_8)
                        val signed = signer.sign(
                            "https://$host/reading/bookapi/audio/playurl/",
                            audioIdentity(),
                            body = bodyBytes,
                        )
                        val root = JSONObject(execute(signed, cookies))
                        val code = root.optInt("code", 0)
                        val msg = root.str("message")
                        if (AudiobookParser.isNoSuchToneError(code, msg)) {
                            noSuchTone = true
                            break
                        }
                        AudiobookParser.parsePlayStream(root, candidateTone)?.let { return it }
                    } catch (e: Exception) {
                        lastError = e
                    }
                }
            }
            if (!noSuchTone && lastError == null) {
                // 非音色错误且未拿到流，继续试下一个备选音色
                continue
            }
        }
        throw IllegalStateException(lastError?.message ?: "本章音频暂时无法获取", lastError)
    }

    private fun audioIdentity(): Map<String, String> {
        val base = identityQuery().toMutableMap()
        for (k in listOf("version_code", "manifest_version_code", "update_version_code", "pv_player")) {
            base[k] = "74532"
        }
        base["version_name"] = "7.4.5.32"
        return base
    }

    /**
     * AI 搜剧零登录流式检索：`POST .../reading/ai_answer_card_stream/v`（SSE）。
     * 逐帧解析摘要与带推荐理由的短剧/漫剧卡片，按 [FEED_HOSTS] 顺序容灾。
     */
    fun streamAiSearch(
        query: String,
        onUpdate: (AiSearchState) -> Unit,
    ): AiSearchState {
        val keyword = query.trim()
        require(keyword.isNotEmpty()) { "请输入剧情描述或关键词" }
        ensureDevice()
        val body = JSONObject()
            .put("query", keyword)
            .put("conv_app_id", 1000)
            .put("ai_answer_card_scene", 1)
            .put("scene", "search")
            .put("event", "user_query")
            .toString()
            .toByteArray(Charsets.UTF_8)
        val values = feedIdentity()
        val cookies = registerCookies()
        val streamClient = client.newBuilder()
            .readTimeout(40, TimeUnit.SECONDS)
            .callTimeout(45, TimeUnit.SECONDS)
            .build()
        var lastError: Exception? = null
        for (host in FEED_HOSTS) {
            var emittedUseful = false
            try {
                val signed = signer.sign(
                    "https://$host/reading/ai_answer_card_stream/v",
                    values,
                    body = body,
                )
                val builder = Request.Builder()
                    .url(signed.url)
                    .header("User-Agent", VendorConstants.VIDEO_UA)
                    .header("Accept", "text/event-stream")
                    .header("Accept-Language", "zh-CN,zh;q=0.9")
                    .post(body.toRequestBody("application/json; charset=utf-8".toMediaType()))
                signed.headers.forEach { (k, v) -> builder.header(k, v) }
                if (cookies.isNotEmpty()) {
                    builder.header(
                        "Cookie",
                        cookies.entries.joinToString("; ") { "${it.key}=${it.value}" },
                    )
                }
                val accumulator = AiSearchParser.SseAccumulator(keyword)
                val finalState = RequestScope.execute(streamClient.newCall(builder.build())) { response ->
                    if (!response.isSuccessful) {
                        throw IllegalStateException("HTTP ${response.code}")
                    }
                    val respBody = response.body ?: throw IllegalStateException("AI 搜剧空响应")
                    respBody.charStream().buffered().use { reader ->
                        while (true) {
                            val line = reader.readLine() ?: break
                            val changed = accumulator.feedLine(line) ?: continue
                            val mapped = mapAiSnapshot(changed)
                            if (mapped.summary.isNotBlank() || mapped.items.isNotEmpty()) {
                                emittedUseful = true
                            }
                            onUpdate(mapped)
                        }
                    }
                    mapAiSnapshot(accumulator.finish())
                }
                if (finalState.phase == AiSearchPhase.FAILED && !emittedUseful) {
                    throw IllegalStateException(finalState.errorMessage.ifBlank { "AI 搜剧暂不可用" })
                }
                onUpdate(finalState)
                return finalState
            } catch (e: java.util.concurrent.CancellationException) {
                throw e
            } catch (e: Exception) {
                lastError = e
                if (emittedUseful) {
                    throw e
                }
            }
        }
        throw IllegalStateException(lastError?.message ?: "AI 搜剧暂时不可用", lastError)
    }

    private fun mapAiSnapshot(snapshot: AiSearchSnapshot): AiSearchState = AiSearchState(
        query = snapshot.query,
        phase = snapshot.phase,
        summary = snapshot.summary,
        items = snapshot.items.map { item ->
            AiRecommendedSeries(
                series = Series(
                    id = item.seriesId,
                    title = item.title,
                    cover = safeCover(item.cover),
                    description = item.description,
                    episodeCount = item.episodeCount,
                    tags = item.tags,
                    source = SeriesSource.APP,
                    collectCount = item.collectCount,
                    ratingText = item.ratingText,
                    heatText = item.heatText,
                ),
                reason = item.reason,
            )
        },
        errorMessage = snapshot.errorMessage,
    )

    /**
     * 书城推荐流。对照 hongguoTV `RecommendationFeed`：
     * `GET .../reading/bookapi/bookmall/tab/v1/`，`tab_type=16`。
     * 用服务端 offset + session_id 续页（has_more 常不可信，有新片就继续）。
     */
    fun fetchRecommend(
        page: Int = 1,
        offset: Int = 0,
        sessionId: String = "",
    ): CatalogPage {
        require(page in 1..50)
        require(offset in 0..1_000_000)
        ensureDevice()
        val values = feedIdentity().toMutableMap()
        values.putAll(
            linkedMapOf(
                "tab_type" to "16",
                "bottom_tab_type" to "7",
                "landing_bottom_tab_type" to "7",
                "offset" to offset.toString(),
                "client_req_type" to if (offset == 0) "1" else "2",
            ),
        )
        if (sessionId.isNotBlank()) values["session_id"] = sessionId
        var last: Exception? = null
        for (host in FEED_HOSTS) {
            try {
                val signed = signer.sign("https://$host/reading/bookapi/bookmall/tab/v1/", values)
                val root = JSONObject(execute(signed))
                root.requireAppSuccess("推荐暂不可用")
                val tab = root.optJSONObject("data")?.optJSONArray("tab_item")?.objects()
                    ?.firstOrNull { it.str("tab_type") == "16" || it.optInt("tab_type") == 16 }
                    ?: throw IllegalStateException("推荐数据格式已变化")
                val items = parseBookmallTab(root)
                if (items.isEmpty()) throw IllegalStateException("推荐未返回可播放剧集")
                val rawCount = rawBookmallVideoCount(root).coerceAtLeast(items.size)
                val nextOffset = offset + maxOf(1, rawCount)
                val nextSession = tab.str("session_id").ifBlank { sessionId }
                // 官方 feed 的 has_more 常为 false 仍有新片；有内容且未触顶就允许续页
                val hasMore = page < 50 && items.isNotEmpty()
                return CatalogPage(
                    items = items,
                    page = page,
                    hasMore = hasMore,
                    nextOffset = nextOffset,
                    sessionId = nextSession,
                )
            } catch (e: Exception) {
                last = e
            }
        }
        throw IllegalStateException(last?.message ?: "推荐暂时无法加载", last)
    }

    /**
     * App 热播榜。对照 jackotom/hongguo-drama `hongguo-app-catalog.js`：
     * `GET .../reading/bookapi/bookmall/cell/change/v`，
     * 支持 offset / session_id 续页。
     */
    fun fetchRank(
        rankKey: String,
        page: Int = 1,
        offset: Int = 0,
        sessionId: String = "",
    ): CatalogPage {
        require(page in 1..50)
        require(offset in 0..1_000_000)
        val selectors = RANK_SELECTORS[rankKey]
            ?: throw IllegalArgumentException("未知榜单：$rankKey")
        ensureDevice()
        val values = feedIdentity().toMutableMap()
        values.putAll(
            linkedMapOf(
                "tab_type" to if (offset == 0) "26" else "18",
                "client_req_type" to "2",
                "client_template" to "2",
                "background_selected_items" to "",
                "category_id" to "0",
                "limit" to "20",
                "cell_sub_id" to "0",
                "gender" to "2",
                "cell_id" to RANK_CELL_ID,
                "selected_items" to selectors.first,
                "sub_selected_items" to selectors.second,
                "panel_selected_items" to "",
                "offset" to offset.toString(),
                "session_id" to sessionId,
                "filter_ids" to "",
                "unlimited_selector_change_type" to "0",
            ),
        )
        var last: Exception? = null
        for (host in FEED_HOSTS) {
            for (path in RANK_PATHS) {
                try {
                    val signed = signer.sign("https://$host$path", values)
                    val root = JSONObject(execute(signed))
                    root.requireAppSuccess("榜单暂不可用")
                    val data = root.optJSONObject("data")
                        ?: throw IllegalStateException("榜单数据缺失")
                    val items = parseRankCellView(data, selectors)
                    if (items.isEmpty()) throw IllegalStateException("榜单未返回可播放剧集")
                    val view = data.optJSONObject("cell_view")
                    val nextOffset = when {
                        data.has("next_offset") -> data.optInt("next_offset", offset + items.size)
                        view != null && view.has("next_offset") ->
                            view.optInt("next_offset", offset + items.size)
                        else -> offset + items.size
                    }
                    val nextSession = data.str("session_id")
                        .ifBlank { view?.str("session_id").orEmpty() }
                        .ifBlank { sessionId }
                    val moreFlag = data.optBoolean("has_more", view?.optBoolean("has_more", false) ?: false)
                    val hasMore = page < 50 && items.isNotEmpty() &&
                        (moreFlag || nextOffset > offset)
                    return CatalogPage(
                        items = items,
                        page = page,
                        hasMore = hasMore,
                        nextOffset = nextOffset.coerceAtLeast(offset + 1),
                        sessionId = nextSession,
                    )
                } catch (e: Exception) {
                    last = e
                }
            }
        }
        throw IllegalStateException(last?.message ?: "榜单暂时无法加载", last)
    }

    /**
     * 分类落地页。对照 hongguoTV `DiscoverySelection` / `filteredDiscovery`：
     * `POST .../reading/distribution/category/landpage/v/`。
     * `need_selector_panel=true` 时解析 `selector_rows` 作为首页分类 Tab。
     */
    fun fetchCategory(
        filters: Map<String, String> = emptyMap(),
        offset: Int = 0,
        sessionId: String = "",
        withSelector: Boolean = offset == 0,
    ): CatalogPage {
        require(offset in 0..200_000)
        ensureDevice()
        val selected = JSONObject()
        for (key in CategoryFilterPolicy.SELECTOR_KEYS) {
            selected.put(key, JSONArray().apply {
                filters[key]?.takeIf { it.isNotBlank() }?.let { put(it) }
            })
        }
        val bodyObj = JSONObject()
            .put("offset", offset)
            .put("limit", 24)
            .put("need_selector_panel", withSelector)
            .put("select_items", selected)
            .put("session_id", sessionId)
            .put("req_type", if (offset == 0) "default" else "only_content")
            .put("client_req_type", 3)
            .put("filter_ids", "")
            .put("req_scene", CategoryFilterPolicy.reqSceneFor(filters))
        val body = bodyObj.toString().toByteArray(Charsets.UTF_8)
        val values = feedIdentity()
        var last: Exception? = null
        for (host in FEED_HOSTS) {
            try {
                val signed = signer.sign(
                    "https://$host/reading/distribution/category/landpage/v/",
                    values,
                    body = body,
                )
                val root = JSONObject(execute(signed))
                root.requireAppSuccess("分类暂不可用")
                val data = root.optJSONObject("data")
                    ?: throw IllegalStateException("分类数据缺失")
                val items = parseLandpageVideos(data)
                val categories = if (withSelector) parseSelectorCategories(data) else emptyList()
                val selectorGroups = if (withSelector) CategoryFilterPolicy.parseSelectorGroups(data) else emptyList()
                if (items.isEmpty() && categories.isEmpty() && selectorGroups.isEmpty()) {
                    throw IllegalStateException("分类未返回内容")
                }
                val nextOffset = data.optInt("next_offset", offset + items.size)
                val nextSession = data.str("session_id").ifBlank { sessionId }
                return CatalogPage(
                    items = items,
                    page = if (offset == 0) 1 else (offset / 24) + 1,
                    hasMore = data.optBoolean("has_more", false) && items.isNotEmpty(),
                    categories = categories,
                    selectorGroups = selectorGroups,
                    nextOffset = nextOffset.coerceAtLeast(offset + items.size.coerceAtLeast(1)),
                    sessionId = nextSession,
                )
            } catch (e: Exception) {
                last = e
            }
        }
        throw IllegalStateException(last?.message ?: "分类暂时无法加载", last)
    }

    fun fetchDetail(seriesId: String): SeriesDetail =
        RequestScope.withDeadline(System.nanoTime() + TimeUnit.SECONDS.toNanos(12)) {
            fetchDetailWithinBudget(seriesId)
        }

    // Detail hosts, fallback directory and optional metadata share a deadline.
    // In particular, a stalled first host must not use the generic 30s call timeout.
    private fun executeDetail(signed: Signer.Request, cookies: Map<String, String> = emptyMap()): String =
        RequestScope.withDeadline(System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(2_500)) {
            RequestScope.ensureWithinDeadline()
            execute(signed, cookies)
        }

    private fun fetchDetailWithinBudget(seriesId: String): SeriesDetail {
        val id = seriesId.trim()
        require(SERIES_ID.matches(id)) { "无效剧集 ID" }
        ensureDevice()
        RequestScope.ensureWithinDeadline()
        // 主路径：video_detail/v1（2026-12-07 探针同身份下稳定有分集体；preload 全空）
        val detail = try {
            fetchDetailFromVideoDetail(id)
        } catch (primary: Exception) {
            RequestScope.ensureWithinDeadline()
            if (!BookapiDirectoryDetailParser.shouldUseDirectoryFallback(primary)) throw primary
            PlayerDiagLog.w("video_detail unavailable → bookapi directory (${primary.message})")
            return try {
                fetchDetailFromBookapiDirectory(id)
            } catch (directory: Exception) {
                RequestScope.ensureWithinDeadline()
                // 末位廉价再试旧 preload；不作为主路径
                PlayerDiagLog.w(
                    "bookapi directory failed → multi_video_detail/preload last try (${directory.message})",
                )
                try {
                    fetchDetailFromMultiVideo(id)
                } catch (preload: Exception) {
                    directory.addSuppressed(primary)
                    directory.addSuppressed(preload)
                    throw directory
                }
            }
        }
        val resolved = if (!BookapiDirectoryDetailParser.needsFullDirectory(detail)) {
            detail
        } else {
            val directory = try {
                RequestScope.withDeadline(System.nanoTime() + TimeUnit.SECONDS.toNanos(4)) {
                    fetchDetailFromBookapiDirectory(id, knownSeries = detail.series)
                }
            } catch (error: Exception) {
                if (error is java.util.concurrent.CancellationException) throw error
                PlayerDiagLog.w(
                    "episode directory unavailable " +
                        "episodes=${detail.episodes.size} expected=${detail.series.episodeCount}",
                )
                null
            }
            if (directory != null) {
                val merged = BookapiDirectoryDetailParser.preferFullDirectory(detail, directory)
                PlayerDiagLog.i(
                    "episode directory check primary=${detail.episodes.size} " +
                        "first=${detail.episodes.firstOrNull()?.number} " +
                        "directory=${directory.episodes.size} adopted=${merged !== detail}",
                )
                merged
            } else {
                detail
            }
        }
        return enrichRatingIfNeeded(resolved, id)
    }

    /**
     * `video_detail/v1` 通常不带官方评分（`score` / `final_score_v2`），
     * 用轻量 `multi-detail/v` 补齐评分与缺失次级信息；失败不阻塞详情展示。
     */
    private fun enrichRatingIfNeeded(detail: SeriesDetail, id: String): SeriesDetail {
        if (detail.series.ratingText.isNotBlank()) return detail
        val meta = try {
            RequestScope.withDeadline(System.nanoTime() + TimeUnit.SECONDS.toNanos(2)) {
                fetchBookapiMultiDetailMeta(id, registerCookies())
            }
        } catch (e: Exception) {
            if (e is java.util.concurrent.CancellationException) throw e
            null
        } ?: return detail
        val s = detail.series
        val updated = s.copy(
            ratingText = s.ratingText.ifBlank { meta.ratingText },
            heatText = s.heatText.ifBlank { meta.heatText },
            description = s.description.ifBlank { meta.description },
            collectCount = if (s.collectCount > 0L) s.collectCount else meta.collectCount,
        )
        return if (updated == s) detail else detail.copy(series = updated)
    }

    /**
     * 详情主路径：`POST …/novel/player/video_detail/v1/`。
     * Body 对齐 openhongguo `SeriesBody`（series_id + biz_param.source=4）；沿用现有 Signer，不嵌 AAR。
     */
    private fun fetchDetailFromVideoDetail(id: String): SeriesDetail {
        val body = JSONObject()
            .put("series_id", id)
            .put(
                "biz_param",
                JSONObject()
                    .put("caller_scene", "single_col")
                    .put("detail_page_version", 0)
                    .put("from_video_id", "")
                    .put("need_all_video_definition", false)
                    .put("need_mp4_align", false)
                    .put("source", 4)
                    .put("video_id_type", 1),
            )
            .toString()
            .toByteArray(Charsets.UTF_8)

        var last: Exception? = null
        for (host in FEED_HOSTS) {
            RequestScope.ensureWithinDeadline()
            try {
                val signed = signer.sign(
                    "https://$host/novel/player/video_detail/v1/",
                    identityQuery(),
                    body = body,
                )
                val text = executeDetail(signed)
                val root = JSONObject(text)
                val detail = VideoDetailParser.parseSingle(root, id)
                PlayerDiagLog.i(
                    "video_detail ok host=$host bodyLen=${text.length} " +
                        "episodes=${detail.episodes.size}",
                )
                return detail
            } catch (e: Exception) {
                last = e
                PlayerDiagLog.w(
                    "video_detail failed host=$host " +
                        "store-region=${storeRegionLabel()} err=${e.message}",
                )
            }
        }
        throw IllegalStateException(last?.message ?: "分集暂时无法加载", last)
    }

    /**
     * 末位兜底：`POST …/novel/player/multi_video_detail/preload/v1`。
     * 2026-12-03 起上游常对匿名客户端整端点 HTTP 200 / 0B；不再作主路径。
     */
    private fun fetchDetailFromMultiVideo(id: String): SeriesDetail {
        val body = JSONObject()
            .put(
                "biz_param",
                JSONObject()
                    .put("detail_page_version", 0)
                    .put("disable_digg_stat", false)
                    .put("need_all_video_definition", false)
                    .put("need_mp4_align", false)
                    .put("source", 7)
                    .put("use_os_player", false)
                    .put("use_server_dns", false),
            )
            .put("dr_scene", "preload")
            .put("series_id", id)
            .toString()
            .toByteArray(Charsets.UTF_8)

        val values = identityQuery()
        val signed = signer.sign(
            "https://api5-normal-sinfonlineb.fqnovel.com/novel/player/multi_video_detail/preload/v1",
            values,
            body = body,
        )
        return VideoDetailParser.parseKeyed(JSONObject(executeDetail(signed)), id)
    }

    /**
     * bookapi 目录次兜底：multi-detail 元数据 + directory/all_items 选集。
     * live：`item_data_list[].item_id` 可直接取模播放。
     */
    private fun fetchDetailFromBookapiDirectory(id: String, knownSeries: Series? = null): SeriesDetail {
        val cookies = registerCookies()
        val meta = if (knownSeries == null) {
            runCatching {
                RequestScope.withDeadline(System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(1_500)) {
                    fetchBookapiMultiDetailMeta(id, cookies)
                }
            }.getOrNull()
        } else {
            null
        }
        var last: Exception? = null
        for (host in FEED_HOSTS) {
            RequestScope.ensureWithinDeadline()
            try {
                val values = identityQuery().toMutableMap()
                values["book_id"] = id
                values["series_id"] = id
                val signed = signer.sign(
                    "https://$host/reading/bookapi/directory/all_items/v/",
                    values,
                )
                val root = JSONObject(executeDetail(signed, cookies))
                val code = root.optInt("code", -1)
                val message = root.str("message").ifBlank { root.str("msg") }
                if (code != 0) {
                    PlayerDiagLog.w(
                        "bookapi directory failed code=$code message=${message.ifBlank { "-" }} " +
                            "host=$host store-region=${storeRegionLabel(cookies)}",
                    )
                    throw IllegalStateException(
                        "目录接口暂不可用（code=$code message=${message.ifBlank { "-" }}）",
                    )
                }
                val title = knownSeries?.title ?: meta?.title ?: "未命名短剧"
                val cover = knownSeries?.cover ?: meta?.cover.orEmpty()
                val episodes = BookapiDirectoryDetailParser.parseEpisodes(
                    root = root,
                    seriesId = id,
                    seriesTitle = title,
                    cover = cover,
                    declaredEpisodeCount = knownSeries?.episodeCount ?: meta?.declaredEpisodeCount ?: 0,
                )
                if (episodes.isEmpty()) {
                    PlayerDiagLog.w(
                        "bookapi directory failed code=$code message=分集列表为空 " +
                            "host=$host store-region=${storeRegionLabel(cookies)}",
                    )
                    throw IllegalStateException("分集列表为空")
                }
                return if (knownSeries == null) {
                    BookapiDirectoryDetailParser.toSeriesDetail(id, meta, episodes)
                } else {
                    SeriesDetail(knownSeries, episodes)
                }
            } catch (e: Exception) {
                if (e.message?.startsWith("目录接口暂不可用") != true &&
                    e.message != "分集列表为空"
                ) {
                    PlayerDiagLog.w(
                        "bookapi directory failed code=- message=${e.message ?: "-"} " +
                            "host=$host store-region=${storeRegionLabel(cookies)}",
                    )
                }
                last = e
            }
        }
        throw IllegalStateException(last?.message ?: "分集目录暂时无法加载", last)
    }

    /** 登记游客 Cookie 中的 store-region，便于对照空包 / 101104。 */
    private fun storeRegionLabel(cookies: Map<String, String> = registerCookies()): String {
        return cookies["store-region"].orEmpty().ifBlank { "-" }
    }

    private fun fetchBookapiMultiDetailMeta(
        id: String,
        cookies: Map<String, String>,
    ): BookapiDirectoryDetailParser.Meta? {
        var last: Exception? = null
        val paths = listOf("/reading/bookapi/multi-detail/v", "/reading/bookapi/multi-detail/v1/")
        for (host in FEED_HOSTS) {
            for (path in paths) {
                RequestScope.ensureWithinDeadline()
                try {
                    val values = identityQuery().toMutableMap()
                    values["book_id"] = id
                    val signed = signer.sign(
                        "https://$host$path",
                        values,
                    )
                    val root = JSONObject(executeDetail(signed, cookies))
                    root.requireAppSuccess("multi-detail")
                    return BookapiDirectoryDetailParser.parseMeta(root, id)
                        ?: throw IllegalStateException("multi-detail 无匹配剧集")
                } catch (e: Exception) {
                    if (e is java.util.concurrent.CancellationException) throw e
                    last = e
                }
            }
        }
        if (last != null) {
            PlayerDiagLog.w("bookapi multi-detail meta skipped (${last.message})")
        }
        return null
    }

    /**
     * 相关作品（详情展示）。对照 hongguoTV：
     * `GET .../reading/bookapi/plan/v:version/` + `scene=10` + `from=detail_page_more_related`。
     * **不要**单独用它做自动续季：会混入跨工作室同题材推荐。
     */
    fun fetchRelated(seriesId: String, force: Boolean = false): List<RelatedWork> {
        val id = seriesId.trim()
        require(SERIES_ID.matches(id)) { "无效剧集 ID" }
        if (!force) relatedCache[id]?.let { return it }
        ensureDevice()
        val values = planQuery(id, from = "detail_page_more_related")
        var lastError: Exception? = null
        for (host in RELATED_HOSTS) {
            try {
                val signed = signer.sign("https://$host/reading/bookapi/plan/v:version/", values)
                val raw = execute(signed)
                if (raw.isBlank()) {
                    lastError = IllegalStateException("相关作品接口暂无响应")
                    continue
                }
                val rows = RelatedWorks.parse(raw, id)
                relatedCache[id] = rows
                return rows
            } catch (e: Exception) {
                lastError = e
            }
        }
        throw IllegalStateException(
            lastError?.message ?: "相关作品暂时无法加载",
            lastError,
        )
    }

    /**
     * 官方同 IP 完整季表（含当前季）。对照 aston314 `SeriesSeasons`：
     * `from=single_col_same_ip_series` + `filter_ids=<book_id>`。
     * 自动续季只认这条通路的 `season_index + 1`。
     */
    fun fetchSameIpSeries(seriesId: String, force: Boolean = false): List<RelatedWork> {
        val id = seriesId.trim()
        require(SERIES_ID.matches(id)) { "无效剧集 ID" }
        if (!force) sameIpCache[id]?.let { return it }
        ensureDevice()
        val values = planQuery(id, from = "single_col_same_ip_series").toMutableMap()
        values["filter_ids"] = id
        values["total_chapter_num"] = "0"
        values["current_chapter_num"] = "0"
        values["post_id"] = "0"
        var lastError: Exception? = null
        for (host in RELATED_HOSTS) {
            try {
                val signed = signer.sign("https://$host/reading/bookapi/plan/v:version/", values)
                val raw = execute(signed)
                if (raw.isBlank()) {
                    lastError = IllegalStateException("同系列季表接口暂无响应")
                    continue
                }
                val rows = RelatedWorks.parseSameIpSeries(raw, id)
                if (rows.isNotEmpty()) {
                    sameIpCache[id] = rows
                    return rows
                }
                lastError = IllegalStateException("同系列季表为空")
            } catch (e: Exception) {
                lastError = e
            }
        }
        throw IllegalStateException(
            lastError?.message ?: "同系列季表暂时无法加载",
            lastError,
        )
    }

    private fun planQuery(bookId: String, from: String): MutableMap<String, String> {
        val values = identityQuery().toMutableMap()
        for (k in listOf("version_code", "manifest_version_code", "update_version_code", "pv_player")) {
            values[k] = "72232"
        }
        values["version_name"] = "7.2.2.32"
        values.putAll(
            mapOf(
                "scene" to "10",
                "from" to from,
                "book_id" to bookId,
                "new_search_middle_page" to "false",
                "bookstore_tab_type" to "0",
                "query_history_removed" to "false",
                "user_is_login" to "0",
                "bookstore_tab" to "0",
                "search_middle_page_version" to "0",
                "pad_column_detail" to "0",
                "hot_word_exchange" to "false",
                "device_level" to "3",
                "limit" to "0",
                "offset" to "0",
                "is_horizontal_screen" to "false",
                "reader_single_col_from_ip_strategy" to "false",
            ),
        )
        return values
    }

    /**
     * 时间轴弹幕窗口（只读，`comment_source=601`）。
     * 复用已登记 `device_id`/`iid`/register cookies + Signer；登记失败直接抛错，不退回占位身份。
     */
    fun readDanmakuWindow(
        seriesId: String,
        episodeId: String,
        startMs: Long,
        durationMs: Long,
        cursor: String = "",
    ): DanmakuWindow = timedComments.read(
        seriesId = seriesId.trim(),
        episodeId = episodeId.trim(),
        startMs = startMs,
        durationMs = durationMs,
        cursor = cursor,
    )

    fun clearDanmakuCache() = timedComments.clearCache()

    /**
     * 分集普通评论分页（只读，`comment_source=4`）。
     * 低优先级 IO；禁止与起播抢线程。调用方须在用户打开评论 sheet 后再请求。
     */
    fun readEpisodeComments(
        seriesId: String,
        episodeId: String,
        cursor: String = "",
    ): EpisodeCommentPage {
        val previous = Process.getThreadPriority(Process.myTid())
        Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
        return try {
            episodeComments.read(
                seriesId = seriesId.trim(),
                episodeId = episodeId.trim(),
                cursor = cursor,
            )
        } finally {
            Process.setThreadPriority(previous)
        }
    }

    fun clearEpisodeCommentsCache() = episodeComments.clearCache()

    fun clearEpisodeCommentsFor(seriesId: String, episodeId: String) =
        episodeComments.clearEpisode(seriesId, episodeId)

    /**
     * 整剧剧评分页（只读）。用户打开详情「剧评」后再请求；可带首集 id 作空页兜底。
     */
    fun readSeriesReviews(
        seriesId: String,
        cursor: String = "",
        fallbackEpisodeId: String = "",
    ): SeriesReviewPage {
        val previous = Process.getThreadPriority(Process.myTid())
        Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
        return try {
            seriesReviews.read(
                seriesId = seriesId.trim(),
                cursor = cursor,
                fallbackEpisodeId = fallbackEpisodeId,
            )
        } finally {
            Process.setThreadPriority(previous)
        }
    }

    fun clearSeriesReviewsCache() = seriesReviews.clearCache()

    fun clearSeriesReviewsFor(seriesId: String) = seriesReviews.clearSeries(seriesId)

    /**
     * 取流 + 完整阶梯（供播放失败自动切流复用，避免每次重拉）。
     */
    fun fetchStreamSelection(
        seriesId: String,
        episodeId: String,
        maxHeight: Int,
        preferAvc: Boolean = true,
        avcOnly: Boolean = false,
        excludeKeys: Set<String> = emptySet(),
        routePreference: PlaybackRoutePreference = PlaybackRoutePreference.AUTO,
        playbackProxyBaseUrl: String? = null,
        playbackProxyToken: String? = null,
        metasecExperimental: Boolean = false,
        allowAboveCap: Boolean = false,
        allowByteVc2: Boolean = false,
        hevcSearch: HevcSearch = HevcSearch.FULL,
    ): StreamSelection {
        require(SERIES_ID.matches(seriesId.trim())) { "无效剧集 ID" }
        val vid = episodeId.trim()
        require(SERIES_ID.matches(vid)) { "无效分集 ID" }

        // Optional experimental signing proxy: stream URL only; video plays direct from CDN.
        PlaybackProxyClient.fromConfigOrNull(
            baseUrl = playbackProxyBaseUrl,
            token = playbackProxyToken,
            client = client,
        )?.let { proxy ->
            PlayerDiagLog.i("playback via experimental proxy")
            return fetchViaPlaybackProxy(
                proxy, vid, maxHeight, preferAvc, avcOnly, excludeKeys, allowAboveCap,
            )
        }

        val capped = maxHeight.coerceIn(240, 1080)
        // 有 cap 时：某源低清全 DROP、只剩更高 rung → MobilePlayback 继续换线路要 ≤cap
        val ladder = RequestScope.withDeadline(
            System.nanoTime() + TimeUnit.SECONDS.toNanos(12),
        ) {
            fetchMobileLadder(
                vid,
                routePreference,
                preferMaxQuality = capped,
                preferAvc = preferAvc,
                avcOnly = avcOnly,
                excludeKeys = excludeKeys,
                metasecExperimental = metasecExperimental,
                allowByteVc2 = allowByteVc2,
                hevcSearch = hevcSearch,
            )
        }
        val parse = ladder.parseResult().let {
            if (it.diag.isEmpty() && ladder.renditions.isNotEmpty()) {
                LadderParseResult(ladder.renditions, emptyList())
            } else {
                it
            }
        }
        PlayerDiagLog.logLadder(parse, capped, preferAvc = preferAvc, avcOnly = avcOnly)
        if (!ladder.hasPreferredPlayable(capped) && ladder.hasPlayableAtOrBelow(capped)) {
            PlayerDiagLog.w(
                "preferred ${capped}p not exact; bestSelectable=" +
                    "${ladder.bestSelectableQuality(capped)}p after route hunt",
            )
        }
        if (!ladder.hasPlayableAtOrBelow(capped)) {
            PlayerDiagLog.w(
                "all routes exhausted without ≤${capped}p playable " +
                    "(keep=${ladder.renditions.size} allowAboveCap=$allowAboveCap)",
            )
        }
        return selectFromLadder(
            renditions = ladder.renditions,
            maxHeight = capped,
            preferAvc = preferAvc,
            avcOnly = avcOnly,
            excludeKeys = excludeKeys,
            allowAboveCap = allowAboveCap,
            offeredQualities = ladder.offeredQualities().sorted(),
        )
    }

    private fun fetchViaPlaybackProxy(
        proxy: PlaybackProxyClient,
        episodeId: String,
        maxHeight: Int,
        preferAvc: Boolean,
        avcOnly: Boolean,
        excludeKeys: Set<String>,
        allowAboveCap: Boolean,
    ): StreamSelection {
        val qualityHint = when {
            maxHeight >= 1080 -> "1080p"
            maxHeight >= 720 -> "720p"
            maxHeight >= 480 -> "480p"
            else -> "auto"
        }
        val proxied = proxy.fetchStream(episodeId, qualityHint)
        val renditions = proxied.renditions.map { r ->
            val height = r.quality.lowercase().removeSuffix("p").toIntOrNull() ?: 0
            Rendition(
                quality = height,
                codec = r.codec.orEmpty(),
                width = null,
                height = height.takeIf { it > 0 },
                url = r.url,
                key = null,
            )
        }
        if (renditions.isEmpty()) {
            throw EmptyPlaybackResponseException("stage=playback-proxy empty renditions")
        }
        return selectFromLadder(
            renditions = renditions,
            maxHeight = maxHeight.coerceIn(240, 1080),
            preferAvc = preferAvc,
            avcOnly = avcOnly,
            excludeKeys = excludeKeys,
            allowAboveCap = allowAboveCap,
        )
    }

    fun fetchStream(
        seriesId: String,
        episodeId: String,
        maxHeight: Int,
        preferAvc: Boolean = true,
        avcOnly: Boolean = false,
        routePreference: PlaybackRoutePreference = PlaybackRoutePreference.AUTO,
        allowAboveCap: Boolean = false,
    ): StreamInfo = fetchStreamSelection(
        seriesId = seriesId,
        episodeId = episodeId,
        maxHeight = maxHeight,
        preferAvc = preferAvc,
        avcOnly = avcOnly,
        routePreference = routePreference,
        allowAboveCap = allowAboveCap,
    ).stream

    /** 已有阶梯时本地再选一档（失败切流，不重新请求）。 */
    fun selectFromLadder(
        renditions: List<Rendition>,
        maxHeight: Int,
        preferAvc: Boolean = true,
        avcOnly: Boolean = false,
        excludeKeys: Set<String> = emptySet(),
        allowAboveCap: Boolean = false,
        offeredQualities: List<Int> = emptyList(),
    ): StreamSelection {
        val capped = maxHeight.coerceIn(240, 1080)
        val selected = StreamFailover.pick(
            renditions = renditions,
            maxQuality = capped,
            excludeKeys = excludeKeys,
            preferAvc = preferAvc,
            avcOnly = avcOnly,
            allowAboveCap = allowAboveCap,
        ) ?: run {
            val hasOverCap = renditions.any { it.quality > capped }
            val msg = when {
                avcOnly ->
                    "没有可用的 AVC/H.264 清晰度（上限 ${capped}p，已拒绝 HEVC/bytevc1）"
                !allowAboveCap && hasOverCap ->
                    "没有可用的 ≤${capped}p 片源（低清档编码不支持，已拒绝越级软解）"
                else ->
                    "没有可播放清晰度（上限 ${capped}p）"
            }
            PlayerDiagLog.e("fetchStream select failed: $msg")
            throw NoPlayableRenditionException(
                msg,
                renditions,
                offeredQualities.ifEmpty {
                    renditions.map { it.quality }.filter { it > 0 }.distinct().sorted()
                },
            )
        }

        if (avcOnly && !selected.isAvc) {
            PlayerDiagLog.e(
                "avcOnly 选流异常：codec=${selected.codec.ifBlank { "?" }} q=${selected.quality}",
            )
            throw IllegalStateException(
                "avcOnly 选流异常：codec=${selected.codec.ifBlank { "?" }} q=${selected.quality}",
            )
        }

        // 标签只跟实播清晰度；禁止再贴「（兼容）」——越级只能靠用户知情抬 cap 后落在上限内
        val qualityLabel = if (selected.quality > 0) {
            "${selected.quality}p"
        } else {
            "auto"
        }
        if (selected.quality > capped) {
            PlayerDiagLog.w(
                "stream pick over cap q=${selected.quality}p capped=${capped}p " +
                    "allowAboveCap=$allowAboveCap (label stays ${selected.quality}p, no 兼容)",
            )
        }
        val offered = offeredQualities.ifEmpty {
            renditions.map { it.quality }.filter { it > 0 }.distinct().sorted()
        }
        PlayerDiagLog.i(
            "stream pick codec=${selected.codec.ifBlank { "?" }} " +
                "q=${qualityLabel} avcOnly=$avcOnly preferAvc=$preferAvc " +
                "allowAboveCap=$allowAboveCap ladder=${renditions.size} " +
                "cdnBackups=${selected.backupUrls.size} " +
                "avcRungs=${renditions.count { it.isAvc }} " +
                "offered=${offered.joinToString(",")} " +
                "excluded=${excludeKeys.size}",
        )
        return StreamSelection(
            stream = StreamInfo(
                url = selected.url,
                quality = qualityLabel,
                isPreview = false,
                referer = VIDEO_REFERER,
                userAgent = VendorConstants.PLAYER_UA,
                decryptionKey = selected.key,
                codec = selected.codec,
                isCdnBackup = selected.isCdnBackup,
            ),
            renditions = renditions,
            selectedKey = StreamFailover.key(selected),
            offeredQualities = offered,
        )
    }

    /**
     * 取流：优先实验 MetaSec（若开启），否则 Medusa V5 mobile-model。
     * MetaSec 整轮空响应时回落 V5（包名/证书不匹配时服务端常 200/0B）；
     * V5 仍空则有界刷新一次匿名设备身份后再试。
     */
    private fun fetchMobileLadder(
        vid: String,
        preference: PlaybackRoutePreference,
        preferMaxQuality: Int = 0,
        preferAvc: Boolean = true,
        avcOnly: Boolean = false,
        excludeKeys: Set<String> = emptySet(),
        metasecExperimental: Boolean = false,
        allowByteVc2: Boolean = false,
        hevcSearch: HevcSearch = HevcSearch.FULL,
    ): StreamLadder {
        ensureDevice()
        MetaSecPlayback.setExperimentalEnabled(metasecExperimental)
        var usingMetaSec = false
        var signer = if (metasecExperimental && MetaSecPlayback.isExperimentalEnabled()) {
            MetaSecPlayback.signerOrNull(identityQuery())?.also {
                usingMetaSec = true
                PlayerDiagLog.i("playback signer=metasec-experimental")
            } ?: MobilePlayback.signer.also {
                PlayerDiagLog.w(
                    "metasec experimental unavailable (${MetaSecPlayback.lastError() ?: "unknown"}); fallback V5",
                )
            }
        } else {
            MobilePlayback.signer
        }
        val byteVc2 = if (allowByteVc2) deviceByteVc2Policy else ByteVc2Policy.DISABLED
        fun requestLadder(round: Int) =
            MobilePlayback.ladder(
                vid,
                identityQuery(),
                client,
                signer,
                clock(),
                preference,
                registerCookies = registerCookies(),
                preferMaxQuality = preferMaxQuality,
                preferAvc = preferAvc,
                avcOnly = avcOnly,
                excludeKeys = excludeKeys,
                hevcSearch = hevcSearch,
                byteVc2 = byteVc2,
                onAttempt = { attempt ->
                    PlayerDiagLog.i(
                        "playback attempt round=$round preference=${preference.name} route=${attempt.route} " +
                            "result=${attempt.outcome} ms=${attempt.elapsedMs} leftMs=${attempt.remainingMs ?: "-"} " +
                            "code=${attempt.code ?: "-"}" +
                            (attempt.modelIssue?.let { " modelIssue=${it.name}" } ?: "") +
                            (attempt.drops?.let { " ${it.summary()} bvc2Policy=$byteVc2" } ?: ""),
                    )
                },
                onRoute = { route ->
                    val label =
                        if (preference == PlaybackRoutePreference.AUTO && route != "preload") "fallback" else "route"
                    PlayerDiagLog.i("playback model $label=$route preference=${preference.name}")
                },
            )
        return try {
            requestLadder(1)
        } catch (empty: EmptyPlaybackResponseException) {
            if (!empty.allCompatibilityModelsEmpty) throw empty
            var failure = empty
            // MetaSec 已出签但仍整阶梯空包 → 包名/证书被拒的预期结果；切回默认 Medusa V5。
            if (MetaSecPlayback.shouldFallbackToV5OnEmpty(usingMetaSec, empty)) {
                PlayerDiagLog.w(
                    "metasec experimental empty → fallback Medusa V5 (${empty.detail})",
                )
                signer = MobilePlayback.signer
                PlayerDiagLog.i("playback signer=medusa-v5-fallback")
                try {
                    return requestLadder(1)
                } catch (v5Empty: EmptyPlaybackResponseException) {
                    if (!v5Empty.allCompatibilityModelsEmpty) throw v5Empty
                    v5Empty.addSuppressed(empty)
                    failure = v5Empty
                }
            }
            RequestScope.ensureWithinDeadline()
            if (RequestScope.remainingNanos() < TimeUnit.SECONDS.toNanos(5)) {
                PlayerDiagLog.w("playback identity refresh skipped (budget)")
                throw failure
            }
            if (!claimPlaybackIdentityRefresh()) {
                PlayerDiagLog.w("playback identity refresh skipped (cooldown)")
                throw failure
            }
            // ladder() 已扫完候选 host；再换发一次匿名身份后重试整轮（此时已是 V5）。
            PlayerDiagLog.w("mobile-model empty → refresh device once (${failure.detail})")
            try {
                RequestScope.withDeadline(System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(1500)) {
                    refreshDevice()
                }
            } catch (registration: Exception) {
                RequestScope.ensureActive()
                failure.addSuppressed(registration)
                throw failure
            }
            RequestScope.ensureActive()
            try {
                requestLadder(2)
            } catch (again: IOException) {
                RequestScope.ensureActive()
                again.addSuppressed(failure)
                throw again
            }
        }
    }

    private fun claimPlaybackIdentityRefresh(): Boolean = synchronized(playbackIdentityRefreshLock) {
        val now = SystemClock.elapsedRealtime()
        val previous = lastPlaybackIdentityRefreshAtMs
        if (previous != null && now - previous < PLAYBACK_IDENTITY_REFRESH_COOLDOWN_MS) {
            false
        } else {
            lastPlaybackIdentityRefreshAtMs = now
            true
        }
    }

    @Synchronized
    private fun ensureDevice() {
        val existingId = prefs.getString(KEY_DEVICE_ID, "").orEmpty()
        val existingIid = prefs.getString(KEY_IID, "").orEmpty()
        if (DEVICE_ID.matches(existingId) && DEVICE_ID.matches(existingIid)) {
            if (prefs.getString(KEY_CDID, "").isNullOrBlank()) {
                prefs.edit().putString(KEY_CDID, UUID.randomUUID().toString()).apply()
            }
            // Official play flow needs register cookies on video_tab / multi_video_model.
            // Refresh once when upgraded installs lack store-region / install_id / ttreq.
            if (registerCookies().isEmpty()) {
                runCatching { registerDeviceLocked() }
            }
            return
        }
        registerDeviceLocked()
    }

    /** 只有登记成功才覆盖旧身份；失败时保留原身份供后续请求。 */
    @Synchronized
    private fun refreshDevice() {
        registerDeviceLocked()
        PlayerDiagLog.i("playback device refreshed")
    }

    @Synchronized
    private fun registerDeviceLocked() {
        val body = DeviceRegister.payload(VendorConstants.device)
        val request = Request.Builder().url(DeviceRegister.url())
        DeviceRegister.headers(body, VendorConstants.device).forEach { (k, v) -> request.header(k, v) }
        request.post(body.toRequestBody("application/octet-stream".toMediaType()))
        val transport = client.newBuilder().cookieJar(CookieJar.NO_COOKIES).build()
        val registered = RequestScope.execute(transport.newCall(request.build())) { response ->
            if (!response.isSuccessful) {
                throw IllegalStateException("设备登记失败（HTTP ${response.code}）")
            }
            val text = response.body?.string().orEmpty()
            DeviceRegister.parse(text, response.headers("Set-Cookie"))
                ?: throw IllegalStateException("设备登记响应无效")
        }
        RequestScope.ensureActive()
        val cookieJson = JSONObject().apply {
            registered.cookies.forEach { (name, value) ->
                if (name.isNotBlank() && value.isNotBlank()) put(name, value)
            }
        }.toString()
        prefs.edit()
            .putString(KEY_DEVICE_ID, registered.deviceId)
            .putString(KEY_IID, registered.installId)
            .putString(KEY_CDID, UUID.randomUUID().toString())
            .putString(KEY_REGISTER_COOKIES, cookieJson)
            .apply()
    }

    private fun identityQuery(): Map<String, String> {
        ensureDevice()
        return VendorConstants.device + mapOf(
            "device_id" to prefs.getString(KEY_DEVICE_ID, "").orEmpty(),
            "iid" to prefs.getString(KEY_IID, "").orEmpty(),
            "cdid" to prefs.getString(KEY_CDID, "").orEmpty(),
        )
    }

    /** 弹幕：必须已登记；失败抛 [DanmakuIdentityException]，禁止占位身份。 */
    private fun requireCommentIdentity(): RegisteredCommentIdentity {
        try {
            ensureDevice()
        } catch (e: Exception) {
            throw DanmakuIdentityException(e.message ?: "设备登记失败")
        }
        val deviceId = prefs.getString(KEY_DEVICE_ID, "").orEmpty()
        val iid = prefs.getString(KEY_IID, "").orEmpty()
        if (!DEVICE_ID.matches(deviceId) || !DEVICE_ID.matches(iid)) {
            throw DanmakuIdentityException("设备未登记，无法读取弹幕")
        }
        val cookies = registerCookies().toMutableMap()
        val accountAuth = commentListAuthProvider()
        if (accountAuth != null) {
            // 账号 sessionid=… 等；覆盖同名设备 cookie，保证列表带回 user_digged。
            for (part in accountAuth.first.split(';')) {
                val piece = part.trim()
                val eq = piece.indexOf('=')
                if (eq <= 0) continue
                val name = piece.substring(0, eq).trim()
                val value = piece.substring(eq + 1).trim()
                if (name.isNotEmpty() && value.isNotEmpty()) cookies[name] = value
            }
        }
        return RegisteredCommentIdentity(
            deviceId = deviceId,
            installId = iid,
            cookies = cookies,
        )
    }

    private fun postCommentList(
        episodeId: String,
        payload: JSONObject,
        identity: RegisteredCommentIdentity,
        commentSource: Int,
        serverChannel: Int,
    ): JSONObject {
        val body = payload.toString().toByteArray(Charsets.UTF_8)
        val values = VendorConstants.device.toMutableMap()
        for (k in listOf("version_code", "manifest_version_code", "update_version_code", "pv_player")) {
            values[k] = identity.versionCode
        }
        values["version_name"] = identity.versionName
        values["device_id"] = identity.deviceId
        values["iid"] = identity.installId
        values["cdid"] = prefs.getString(KEY_CDID, "").orEmpty().ifBlank {
            UUID.randomUUID().toString()
        }
        val base =
            "https://api5-normal-sinfonlineb.fqnovel.com/novel/commentapi/comment/list/$episodeId/v1/"
        val signed = signer.sign(base, values, body = body, identity = values)
        val builder = Request.Builder()
            .url(signed.url)
            .header("Accept", "application/json")
            .header("Accept-Language", "zh-CN,zh;q=0.9")
            .header("Comment-Source", commentSource.toString())
            .header("Server-Channel", serverChannel.toString())
        signed.headers.forEach { (k, v) -> builder.header(k, v) }
        // 对齐 TV：评论/弹幕 UA 带登记版本码
        builder.header(
            "User-Agent",
            "com.phoenix.read/${identity.versionCode} (Linux; U; Android 16; zh_CN; 25053RT47C; Build/BP2A.250605.031.A3)",
        )
        if (identity.cookies.isNotEmpty()) {
            builder.header(
                "Cookie",
                identity.cookies.entries.joinToString("; ") { "${it.key}=${it.value}" },
            )
        }
        val accountToken = commentListAuthProvider()?.second.orEmpty()
        if (accountToken.isNotBlank()) {
            builder.header("X-Tt-Token", accountToken)
        }
        builder.post(body.toRequestBody("application/json; charset=utf-8".toMediaType()))
        val text = RequestScope.execute(client.newCall(builder.build())) { response ->
            if (!response.isSuccessful) {
                throw IOException("评论读取失败（HTTP ${response.code}）")
            }
            response.body?.string().orEmpty().ifBlank {
                throw IOException("评论响应为空")
            }
        }
        return JSONObject(text)
    }

    /** Anonymous device-register cookies only (never account session cookies). */
    private fun registerCookies(): Map<String, String> {
        val raw = prefs.getString(KEY_REGISTER_COOKIES, null) ?: return emptyMap()
        return try {
            val json = JSONObject(raw)
            json.keys().asSequence()
                .map { it to json.optString(it) }
                .filter { (name, value) -> name.isNotBlank() && value.isNotBlank() }
                .toMap()
        } catch (_: Exception) {
            emptyMap()
        }
    }

    /** 推荐 / 分类用 73532 版本组合（对照 hongguoTV RecommendationFeed 游客态）。 */
    private fun feedIdentity(): Map<String, String> {
        val base = identityQuery().toMutableMap()
        for (k in listOf("version_code", "manifest_version_code", "update_version_code", "pv_player")) {
            base[k] = "73532"
        }
        base["version_name"] = "7.3.5.32"
        return base
    }

    private fun parseBookmallTab(root: JSONObject): List<Series> {
        val tab = root.optJSONObject("data")?.optJSONArray("tab_item")?.objects()
            ?.firstOrNull { it.str("tab_type") == "16" || it.optInt("tab_type") == 16 }
            ?: throw IllegalStateException("推荐数据格式已变化")
        val rows = tab.optJSONArray("cell_data")?.objects().orEmpty().flatMap { cell ->
            cell.optJSONArray("cell_data")?.objects().orEmpty().flatMap { card ->
                card.optJSONArray("video_data")?.objects().orEmpty().map {
                    it.optJSONObject("video_detail") ?: it
                }
            }
        }
        return rows.mapNotNull { row -> seriesFromFeedRow(row) }.distinctBy { it.id }
    }

    /** 推荐响应里实际视频条数，用于推进服务端按条 offset。 */
    private fun rawBookmallVideoCount(root: JSONObject): Int {
        val tab = root.optJSONObject("data")?.optJSONArray("tab_item")?.objects()
            ?.firstOrNull { it.str("tab_type") == "16" || it.optInt("tab_type") == 16 }
            ?: return 0
        val cells = tab.optJSONArray("cell_data") ?: return 0
        var count = 0
        for (i in 0 until cells.length()) {
            val inner = cells.optJSONObject(i)?.optJSONArray("cell_data") ?: continue
            for (k in 0 until inner.length()) {
                count += inner.optJSONObject(k)?.optJSONArray("video_data")?.length() ?: 0
            }
        }
        return count
    }

    /**
     * 热播榜响应：`data.cell_view.cell_data[].video_data`。
     * 若带 selector，核对外层/子层选中项与请求一致；演员榜（仅 ugc_user_data）拒绝。
     */
    private fun parseRankCellView(
        data: JSONObject,
        selectors: Pair<String, String>,
    ): List<Series> {
        val view = data.optJSONObject("cell_view")
            ?: throw IllegalStateException("榜单结构异常")
        val selected = view.optJSONObject("cell_selector")
            ?.optJSONObject("outer_row")
            ?.optJSONArray("items")
            ?.objects()
            ?.firstOrNull { it.optBoolean("is_selected", false) }
        if (selected != null) {
            val outer = selected.str("selector_item_id")
            val child = selected.optJSONObject("sub_cell_selector")
                ?.optJSONObject("outer_row")
                ?.optJSONArray("items")
                ?.objects()
                ?.firstOrNull { it.optBoolean("is_selected", false) }
                ?.str("selector_item_id")
            if (outer != selectors.first || child != selectors.second) {
                throw IllegalStateException("榜单返回与请求不一致")
            }
        }
        val cells = view.optJSONArray("cell_data")?.objects().orEmpty()
        val rows = cells.flatMap { cell ->
            when (val video = cell.opt("video_data")) {
                is JSONArray -> video.objects()
                is JSONObject -> listOf(video)
                else -> emptyList()
            }
        }
        if (rows.isEmpty() && cells.any { it.optJSONArray("ugc_user_data")?.length() ?: 0 > 0 }) {
            throw IllegalStateException("返回了演员榜，未作为短剧展示")
        }
        val allowed = RANK_CONTENT_TYPES[selectors.first]
        return rows.mapNotNull { row ->
            if (allowed != null) {
                val type = row.optInt("content_type", -1)
                if (type !in allowed) return@mapNotNull null
            }
            seriesFromRankRow(row)
        }.distinctBy { it.id }
    }

    /** 榜单行：题材标签 + 热度文案（收藏/点赞）进 tags，供列表 meta。 */
    private fun seriesFromRankRow(row: JSONObject): Series? {
        val base = seriesFromFeedRow(row) ?: return null
        val genres = row.optJSONArray("sub_title_list")?.objects().orEmpty().mapNotNull { item ->
            val type = item.optInt("data_type", -1)
            if (type != 3 && type != 32) return@mapNotNull null
            item.str("content").takeIf { it.isNotBlank() && it.length <= 12 }
        }.distinct().take(2)
        val secondary = row.optJSONArray("secondary_info_list")?.objects().orEmpty()
            .map { it.str("content") }
            .filter { it.isNotBlank() }
        val collectTag = secondary.firstOrNull {
            it.contains("收藏") && it.length <= 16
        }
        val heat = secondary.firstOrNull { content ->
            !content.contains("收藏") && (
                content.contains("点赞") ||
                    content.contains("热") ||
                    content.contains("评分") ||
                    content.contains("播放")
                )
        }?.takeIf { it.length <= 16 }
            ?: formatPlayCount(row.optLong("play_cnt", 0L))
        val tags = buildList {
            if (!collectTag.isNullOrBlank()) add(collectTag)
            if (!heat.isNullOrBlank()) add(heat)
            addAll(genres)
        }.distinct().take(3)
        val collectCount = CollectCountParser.parse(row)
            .takeIf { it > 0L }
            ?: collectTag?.let { ChaseUpdatePolicy.parseCollectCountLabel(it) }?.takeIf { it > 0L }
            ?: 0L
        return base.copy(
            tags = tags.ifEmpty { base.tags },
            description = base.description.ifBlank { row.str("sub_title") },
            collectCount = collectCount.takeIf { it > 0L } ?: base.collectCount,
        )
    }

    private fun formatPlayCount(count: Long): String? {
        if (count <= 0L) return null
        return when {
            count >= 100_000_000L -> String.format("%.1f亿播放", count / 100_000_000.0)
            count >= 10_000L -> String.format("%.1f万播放", count / 10_000.0)
            else -> "${count}播放"
        }
    }

    private fun parseLandpageVideos(data: JSONObject): List<Series> {
        val rows = data.optJSONArray("video_data")?.objects().orEmpty()
        return rows.mapNotNull { row -> seriesFromFeedRow(row) }.distinctBy { it.id }
    }

    private fun seriesFromFeedRow(row: JSONObject): Series? {
        val id = row.str("series_id").ifBlank { row.str("book_id") }
        if (!SERIES_ID.matches(id)) return null
        val title = row.str("series_title")
            .ifBlank { row.str("book_name") }
            .ifBlank { row.str("title") }
        if (title.isBlank()) return null
        val count = row.optInt("episode_cnt")
        return Series(
            id = id,
            title = title,
            cover = safeCover(
                row.str("cover")
                    .ifBlank { row.str("series_cover") }
                    .ifBlank { row.str("cover_url") }
                    .ifBlank { row.str("thumb_url") },
            ),
            description = row.str("series_intro").ifBlank { row.str("video_desc") },
            episodeCount = count,
            source = SeriesSource.APP,
        )
    }

    /** 从 selector_rows 抽出类型 + 主题，拼成手表横向分类 Tab。 */
    private fun parseSelectorCategories(data: JSONObject): List<HomeCategory> {
        val rows = data.optJSONArray("selector_rows")?.objects().orEmpty()
        val out = mutableListOf<HomeCategory>()
        val seen = HashSet<String>()
        for (row in rows) {
            val type = row.str("type")
            if (type !in setOf("genre", "category_dim_theme")) continue
            val options = row.optJSONArray("items")?.objects().orEmpty()
            for (opt in options) {
                val sid = opt.str("selector_item_id")
                val name = opt.str("show_name")
                if (!SELECTOR_ID.matches(sid) || name.isBlank() || name.length > 40) continue
                val id = "$type:$sid"
                if (!seen.add(id)) continue
                out += HomeCategory(
                    id = id,
                    label = name,
                    filters = mapOf(type to sid),
                )
            }
        }
        return out.take(48)
    }

    private fun execute(
        signed: Signer.Request,
        cookies: Map<String, String> = emptyMap(),
    ): String {
        val builder = Request.Builder()
            .url(signed.url)
            .header("User-Agent", VendorConstants.VIDEO_UA)
            .header("Accept-Language", "zh-CN,zh;q=0.9")
        signed.headers.forEach { (k, v) -> builder.header(k, v) }
        if (cookies.isNotEmpty()) {
            builder.header(
                "Cookie",
                cookies.entries.joinToString("; ") { "${it.key}=${it.value}" },
            )
        }
        signed.body?.let {
            builder.post(it.toRequestBody("application/json; charset=utf-8".toMediaType()))
        }
        return RequestScope.execute(client.newCall(builder.build())) { response ->
            if (!response.isSuccessful) {
                throw IllegalStateException("HTTP ${response.code}")
            }
            val text = response.body?.string().orEmpty()
            if (text.isBlank()) throw IllegalStateException("上游返回空响应")
            text
        }
    }

    companion object {
        private const val PREFS = "app_source_device"
        private const val PLAYBACK_IDENTITY_REFRESH_COOLDOWN_MS = 10 * 60 * 1000L
        private const val KEY_DEVICE_ID = "device_id"
        private const val KEY_IID = "iid"
        private const val KEY_CDID = "cdid"
        private const val KEY_REGISTER_COOKIES = "register_cookies"
        private const val VIDEO_REFERER = "https://novel.snssdk.com/"
        private val SERIES_ID = Regex("^[1-9][0-9]{5,29}$")
        private val DEVICE_ID = Regex("^[1-9][0-9]{0,29}$")
        private val RELATED_HOSTS = listOf(
            "api5-normal-sinfonlinec.fqnovel.com",
            "api5-normal-hl.fqnovel.com",
            "api5-normal-lf.fqnovel.com",
            "api5-normal-sinfonlineb.fqnovel.com",
        )
        private val FEED_HOSTS = listOf(
            "api5-normal-sinfonlinea.fqnovel.com",
            "api5-normal-hl.fqnovel.com",
            "api5-normal-lf.fqnovel.com",
            "api5-normal-sinfonlineb.fqnovel.com",
        )
        /** drama 现行 `/v`；TV 推荐续刷用 `/v1/`，作备选。 */
        private val RANK_PATHS = listOf(
            "/reading/bookapi/bookmall/cell/change/v",
            "/reading/bookapi/bookmall/cell/change/v1/",
        )
        private const val RANK_CELL_ID = "7470092475068071998"
        private val RANK_SELECTORS = mapOf(
            "hot-drama" to ("all" to "ranklist_hot_play_sc"),
            "hot-real-drama" to ("human" to "human_hot_play"),
            "hot-comic-drama" to ("comic_series_rank" to "comic_series_hot_play"),
            "hot-ai-drama" to ("ai_playlet" to "ai_playlet_hot_play"),
        )
        /** 与 drama `cards()` 一致：综合=真人+漫剧，其余按类型过滤。 */
        private val RANK_CONTENT_TYPES = mapOf(
            "all" to setOf(1, 1004),
            "human" to setOf(1),
            "comic_series_rank" to setOf(1004),
            "ai_playlet" to setOf(1004),
        )
        private val SELECTOR_ID = Regex("^[a-zA-Z0-9_-]{1,80}$")

        private fun defaultClient(): OkHttpClient {
            return SharedHttpClients.newBuilder()
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(20, TimeUnit.SECONDS)
                .writeTimeout(10, TimeUnit.SECONDS)
                .callTimeout(30, TimeUnit.SECONDS)
                .followRedirects(true)
                .build()
        }

        private fun safeCover(value: String): String = CoverUrls.normalize(value)
    }
}
