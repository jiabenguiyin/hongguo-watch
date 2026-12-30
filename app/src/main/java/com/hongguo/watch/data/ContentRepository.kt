package com.hongguo.watch.data

import com.hongguo.watch.data.db.FavoriteDao
import com.hongguo.watch.data.db.FavoriteEntity
import com.hongguo.watch.data.db.WatchHistoryEntity
import com.hongguo.watch.data.model.AiSearchState
import com.hongguo.watch.data.model.Audiobook
import com.hongguo.watch.data.reader.Novel
import com.hongguo.watch.data.reader.NovelCatalog
import com.hongguo.watch.data.reader.NovelCommentDigest
import com.hongguo.watch.data.reader.NovelCommentsApi
import com.hongguo.watch.data.reader.OfficialNovelReader
import com.hongguo.watch.data.reader.OfficialNovelTransport
import com.hongguo.watch.data.reader.OfficialReaderAuthException
import com.hongguo.watch.data.reader.PublishedChapter
import com.hongguo.watch.data.redfruit.RedfruitCloudException
import com.hongguo.watch.data.model.AudiobookDetail
import com.hongguo.watch.data.model.AudiobookPage
import com.hongguo.watch.data.model.AudiobookStream
import com.hongguo.watch.data.model.CatalogPage
import com.hongguo.watch.data.model.RankQuery
import com.hongguo.watch.data.model.HomeCategory
import com.hongguo.watch.data.model.RelatedWork
import com.hongguo.watch.data.model.SearchPage
import com.hongguo.watch.data.model.Series
import com.hongguo.watch.data.model.SeriesDetail
import com.hongguo.watch.data.model.SeriesSource
import com.hongguo.watch.data.model.StreamInfo
import com.hongguo.watch.upstream.AiSearchPhase
import com.hongguo.watch.upstream.DanmakuWindow
import com.hongguo.watch.upstream.EpisodeCommentPage
import com.hongguo.watch.upstream.HevcSearch
import com.hongguo.watch.upstream.Rendition
import com.hongguo.watch.upstream.RequestScope
import com.hongguo.watch.upstream.SeriesReviewPage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.json.JSONObject

class ContentRepository internal constructor(
    private val appSource: AppSourceClient,
    private val currentLibrary: suspend () -> LocalLibrary,
    private val settings: SettingsStore,
    private val onProgressSaved: (WatchHistoryEntity, Int, Boolean) -> Unit = { _, _, _ -> },
    private val onFavoriteChanged: (FavoriteEntity, Boolean) -> Unit = { _, _ -> },
    private val onHistoryDeleted: (String, WatchHistoryEntity?) -> Unit = { _, _ -> },
    private val onHistoryCleared: (List<WatchHistoryEntity>) -> Unit = {},
    private val accountCatalog: suspend () -> NovelCatalog? = { null },
    private val accountReader: suspend () -> OfficialNovelReader? = { null },
) {
    suspend fun search(query: String, page: Int = 1): SearchPage = ContentFetch.run("搜索", ContentFetch.PAGE_MS) {
        appSource.search(query, page)
    }

    private val publicCatalog = NovelCatalog({ path, args ->
        ContentFetch.run("书城", ContentFetch.PAGE_MS) { appSource.novelCatalogRequest(path, args) }
    }, { CoverUrls.normalize(it) })

    private val publicComments = NovelCommentsApi({ path, args ->
        cancellableRequest { appSource.novelUgcRequest(path, args) }
    })

    private val publicReader = OfficialNovelReader(object : OfficialNovelTransport {
        override suspend fun deviceId(): String = cancellableRequest { appSource.officialNovelDeviceId() }
        override suspend fun userId(): String = "0"
        override suspend fun registerKey(body: JSONObject): JSONObject =
            cancellableRequest { appSource.officialNovelRegisterKey(body) }
        override suspend fun fetchFullChapter(params: Map<String, String>): JSONObject =
            ContentFetch.run("章节", ContentFetch.CHAPTER_MS) { appSource.officialNovelChapterFull(params) }
    })

    // The registered guest and the signed-in account never share a directory cache.
    internal suspend fun novelList(keyword: String, offset: Int = 0, session: String = ""): com.hongguo.watch.data.reader.NovelList {
        val catalog = accountCatalog() ?: publicCatalog
        return withContext(Dispatchers.IO) { catalog.list(keyword, offset, session) }
    }

    internal suspend fun novelDirectory(book: Novel, refresh: Boolean = false): com.hongguo.watch.data.reader.NovelDirectory {
        val catalog = accountCatalog() ?: publicCatalog
        return withContext(Dispatchers.IO) { catalog.directory(book, refresh) }
    }

    internal suspend fun novelRelated(book: Novel): com.hongguo.watch.data.reader.NovelRelated {
        val catalog = accountCatalog() ?: publicCatalog
        return withContext(Dispatchers.IO) { catalog.related(book) }
    }

    internal suspend fun novelBookComments(book: Novel, count: Int = 3): NovelCommentDigest =
        withContext(Dispatchers.IO) { publicComments.book(book.id, count) }

    internal suspend fun novelChapterComments(
        book: Novel,
        chapterId: String,
        count: Int = 3,
    ): NovelCommentDigest = withContext(Dispatchers.IO) {
        publicComments.item(book.id, chapterId, count)
    }

    internal suspend fun novelChapter(bookId: String, itemId: String): PublishedChapter {
        val signedIn = accountReader() ?: return withContext(Dispatchers.IO) {
            publicReader.read(bookId, itemId)
        }
        return withContext(Dispatchers.IO) {
            readWithOfficialFallback(
                primary = { signedIn.read(bookId, itemId) },
                fallback = { publicReader.read(bookId, itemId) },
            )
        }
    }

    suspend fun audiobookFeed(
        offset: Int = 0,
        sessionId: String = "",
    ): AudiobookPage = withContext(Dispatchers.IO) {
        appSource.fetchAudiobookFeed(offset = offset, sessionId = sessionId)
    }

    suspend fun searchAudiobooks(query: String, page: Int = 1): AudiobookPage =
        withContext(Dispatchers.IO) {
            appSource.searchAudiobooks(query = query, page = page)
        }

    suspend fun audiobookDetail(bookId: String, knownBook: Audiobook? = null): AudiobookDetail =
        withContext(Dispatchers.IO) {
            cancellableRequest { appSource.fetchAudiobookDetail(bookId, knownBook) }
        }

    suspend fun audiobookStream(
        bookId: String,
        chapterId: String,
        toneId: Long,
    ): AudiobookStream = withContext(Dispatchers.IO) {
        cancellableRequest { appSource.fetchAudiobookStream(bookId, chapterId, toneId) }
    }

    /** AI 搜剧流式检索：支持协程取消即时中断 SSE 长连接。 */
    fun aiSearch(query: String): Flow<AiSearchState> = callbackFlow {
        val keyword = query.trim()
        val request = RequestScope()
        trySend(AiSearchState(query = keyword, phase = AiSearchPhase.THINKING))
        val worker = launch(Dispatchers.IO) {
            try {
                request.run {
                    appSource.streamAiSearch(keyword) { state ->
                        trySend(state)
                    }
                }
                close()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                trySend(
                    AiSearchState(
                        query = keyword,
                        phase = AiSearchPhase.FAILED,
                        errorMessage = e.message.orEmpty().ifBlank { "AI 搜剧暂时不可用" },
                    ),
                )
                close()
            }
        }
        awaitClose {
            request.cancel()
            worker.cancel()
        }
    }.buffer(Channel.UNLIMITED)

    internal fun assistant(account: com.hongguo.watch.data.redfruit.RedfruitAccountManager) =
        XiaoguoService(appSource, account)

    /** 首页推荐流（书城 tab_type=16）；传 offset/sessionId 续页。 */
    suspend fun recommend(
        page: Int = 1,
        offset: Int = 0,
        sessionId: String = "",
    ): CatalogPage = ContentFetch.run("推荐", ContentFetch.PAGE_MS) {
        appSource.fetchRecommend(page = page, offset = offset, sessionId = sessionId)
    }

    /** App 榜单。续页沿用首屏确认的榜期、会话、榜单版本。 */
    suspend fun rank(
        query: RankQuery,
        page: Int = 1,
        offset: Int = 0,
        sessionId: String = "",
        rankVersion: String = "",
    ): CatalogPage = ContentFetch.run("榜单", ContentFetch.PAGE_MS) {
        appSource.fetchRank(query, page, offset, sessionId, rankVersion)
    }

    /**
     * 分类落地页；`withSelector=true` 时附带题材/类型 Tab。
     * 对照 hongguoTV `filteredDiscovery`。
     */
    suspend fun category(
        filters: Map<String, String> = emptyMap(),
        withSelector: Boolean = true,
        offset: Int = 0,
        sessionId: String = "",
    ): CatalogPage = ContentFetch.run("分类", ContentFetch.PAGE_MS) {
        appSource.fetchCategory(
            filters = filters,
            offset = offset,
            sessionId = sessionId,
            withSelector = withSelector && offset == 0,
        )
    }

    /** 首次请求分类标签时也保留同一响应中的剧集，供推荐慢时先行展示。 */
    suspend fun homeDiscovery(): CatalogPage =
        category(filters = emptyMap(), withSelector = true)

    suspend fun homeCategories(): List<HomeCategory> = try {
        HomeCategory.homeTabs() + homeDiscovery().categories
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        HomeCategory.homeTabs()
    }

    suspend fun detail(seriesId: String): SeriesDetail = withContext(Dispatchers.IO) {
        cancellableRequest { appSource.fetchDetail(seriesId) }
    }

    internal suspend fun originalNovel(seriesId: String): com.hongguo.watch.data.reader.Novel? =
        withContext(Dispatchers.IO) {
            cancellableRequest { appSource.fetchOriginalNovel(seriesId) }
        }

    /** Abort only this screen's in-flight call, including blocked response reads. */
    private suspend fun <T> cancellableRequest(block: () -> T): T =
        suspendCancellableCoroutine { continuation ->
            val request = RequestScope()
            continuation.invokeOnCancellation { request.cancel() }
            continuation.resumeWith(runCatching { request.run(block) })
        }

    /** 时间轴弹幕窗口（只读）；失败由调用方静默处理，勿阻塞起播。 */
    suspend fun danmakuWindow(
        seriesId: String,
        episodeId: String,
        startMs: Long,
        durationMs: Long,
        cursor: String = "",
    ): DanmakuWindow = withContext(Dispatchers.IO) {
        appSource.readDanmakuWindow(
            seriesId = seriesId,
            episodeId = episodeId,
            startMs = startMs,
            durationMs = durationMs,
            cursor = cursor,
        )
    }

    fun clearDanmakuCache() = appSource.clearDanmakuCache()

    /**
     * 分集普通评论分页（只读）。须在用户打开评论 sheet 后调用；勿预取。
     * IO 走后台优先级（见 [AppSourceClient.readEpisodeComments]）。
     */
    suspend fun episodeComments(
        seriesId: String,
        episodeId: String,
        cursor: String = "",
    ): EpisodeCommentPage = withContext(Dispatchers.IO) {
        appSource.readEpisodeComments(
            seriesId = seriesId,
            episodeId = episodeId,
            cursor = cursor,
        )
    }

    fun clearEpisodeCommentsCache() = appSource.clearEpisodeCommentsCache()

    fun clearEpisodeCommentsFor(seriesId: String, episodeId: String) =
        appSource.clearEpisodeCommentsFor(seriesId, episodeId)

    /**
     * 整剧剧评（只读）。打开详情剧评 sheet 后再拉；整剧空页时可带首集兜底。
     */
    suspend fun seriesReviews(
        seriesId: String,
        cursor: String = "",
        fallbackEpisodeId: String = "",
    ): SeriesReviewPage = withContext(Dispatchers.IO) {
        appSource.readSeriesReviews(
            seriesId = seriesId,
            cursor = cursor,
            fallbackEpisodeId = fallbackEpisodeId,
        )
    }

    fun clearSeriesReviewsCache() = appSource.clearSeriesReviewsCache()

    fun clearSeriesReviewsFor(seriesId: String) = appSource.clearSeriesReviewsFor(seriesId)

    suspend fun stream(
        seriesId: String,
        episodeId: String,
        preferAvc: Boolean = true,
        avcOnly: Boolean = false,
        maxHeight: Int? = null,
        /** 默认 false：下载/播放自动路径不得静默越级；知情抬 cap 后仍在新上限内选。 */
        allowAboveCap: Boolean = false,
        allowByteVc2: Boolean = false,
    ): StreamInfo = streamSelection(
        seriesId = seriesId,
        episodeId = episodeId,
        preferAvc = preferAvc,
        avcOnly = avcOnly,
        maxHeight = maxHeight,
        allowAboveCap = allowAboveCap,
        allowByteVc2 = allowByteVc2,
    ).stream

    /** 取流并带回完整阶梯，供播放失败自动切流。 */
    suspend fun streamSelection(
        seriesId: String,
        episodeId: String,
        preferAvc: Boolean = true,
        avcOnly: Boolean = false,
        maxHeight: Int? = null,
        excludeKeys: Set<String> = emptySet(),
        allowAboveCap: Boolean = false,
        allowByteVc2: Boolean = false,
        hevcSearch: HevcSearch = HevcSearch.FULL,
    ): StreamSelection = withContext(Dispatchers.IO) {
        val quality = maxHeight ?: settings.maxQualityNow()
        val route = settings.playbackRouteNow()
        val proxyUrl = settings.playbackProxyUrlNow()
        val proxyToken = settings.playbackProxyTokenNow()
        val metasecExperimental = settings.metasecExperimentalNow()
        cancellableRequest {
            appSource.fetchStreamSelection(
                seriesId = seriesId,
                episodeId = episodeId,
                maxHeight = quality,
                preferAvc = preferAvc,
                avcOnly = avcOnly,
                excludeKeys = excludeKeys,
                routePreference = route,
                playbackProxyBaseUrl = proxyUrl,
                playbackProxyToken = proxyToken,
                metasecExperimental = metasecExperimental,
                allowAboveCap = allowAboveCap,
                allowByteVc2 = allowByteVc2,
                hevcSearch = hevcSearch,
            )
        }
    }

    /** 已有阶梯时本地再选（不联网）。 */
    fun selectFromLadder(
        renditions: List<Rendition>,
        maxHeight: Int,
        preferAvc: Boolean = true,
        avcOnly: Boolean = false,
        excludeKeys: Set<String> = emptySet(),
        allowAboveCap: Boolean = false,
        offeredQualities: List<Int> = emptyList(),
    ): StreamSelection = appSource.selectFromLadder(
        renditions = renditions,
        maxHeight = maxHeight,
        preferAvc = preferAvc,
        avcOnly = avcOnly,
        excludeKeys = excludeKeys,
        allowAboveCap = allowAboveCap,
        offeredQualities = offeredQualities,
    )

    /**
     * 相关季列表。优先 App plan 接口（按 book/series id）；
     * 失败时用标题 stem 仅作**展示**降级，不可用于自动连播。
     */
    suspend fun related(seriesId: String, seriesTitle: String = "", force: Boolean = false): List<RelatedWork> =
        withContext(Dispatchers.IO) {
            runCatching { RelatedWorks.ordered(
                Series(id = seriesId, title = seriesTitle, source = SeriesSource.APP),
                appSource.fetchRelated(seriesId, force),
            ) }.getOrElse { err ->
                if (seriesTitle.isBlank()) throw err
                val stem = RelatedWorks.stem(seriesTitle)
                if (stem.length < 2) throw err
                val page = runCatching { appSource.search(stem.take(12), page = 1) }.getOrNull()
                    ?: throw err
                val current = Series(id = seriesId, title = seriesTitle, source = SeriesSource.APP)
                val rows = page.items
                    .filter { it.id != seriesId && RelatedWorks.stem(it.title) == stem }
                    .map {
                        RelatedWork(
                            series = it,
                            seasonLabel = it.tags.firstOrNull().orEmpty(),
                            upcoming = false,
                            seasonIndex = 0,
                        )
                    }
                RelatedWorks.ordered(current, rows)
            }
        }

    /**
     * 末集跨季：只走官方同 IP 季表（`single_col_same_ip_series`）的
     * `season_index + 1`。禁止用 `detail_page_more_related` / 标题搜索，
     * 避免 A 公司第3季误跳 B 公司同题材第4季。
     */
    @Suppress("UNUSED_PARAMETER") // seriesTitle 保留给调用方；自动续季不看标题
    suspend fun resolveNextSeason(seriesId: String, seriesTitle: String): RelatedWork? =
        withContext(Dispatchers.IO) {
            val sameIp = runCatching { appSource.fetchSameIpSeries(seriesId) }
                .getOrDefault(emptyList())
            RelatedWorks.nextSeasonFromSameIp(seriesId, sameIp)
        }

    suspend fun recentHistory(): List<WatchHistoryEntity> = currentLibrary().history.recent()

    /** 库历史列表/筛选用：全量按 updatedAt 降序（不截断 50）；缺封面的条目用收藏封面兜底。 */
    suspend fun allHistory(): List<WatchHistoryEntity> {
        val library = currentLibrary()
        val rows = library.history.allForSync()
        if (rows.none { CoverUrls.normalize(it.cover).isBlank() }) return rows
        val favCovers = library.favorites.list()
            .mapNotNull { fav ->
                CoverUrls.normalize(fav.cover).takeIf { it.isNotBlank() }?.let { fav.seriesId to it }
            }
            .toMap()
        if (favCovers.isEmpty()) return rows
        return rows.map { row ->
            if (CoverUrls.normalize(row.cover).isBlank()) {
                favCovers[row.seriesId]?.let { row.copy(cover = it) } ?: row
            } else {
                row
            }
        }
    }

    suspend fun saveProgress(
        seriesId: String,
        seriesTitle: String,
        cover: String,
        episodeId: String,
        episodeNumber: Int,
        positionMs: Long,
        durationMs: Long,
        source: SeriesSource,
        episodeCount: Int = 0,
        forceCloudSync: Boolean = false,
    ) {
        // 接近片尾记为已看完本集，续播时由调用方决定切下一集；落盘仍保留真实进度。
        val library = currentLibrary()
        val existing = library.history.find(seriesId)
        val total = episodeCount.coerceAtLeast(0).coerceAtLeast(existing?.episodeCount ?: 0)
        val resolvedCover = CoverUrls.normalize(cover)
            .ifBlank { cover }
            .ifBlank { existing?.cover.orEmpty() }
            .ifBlank { library.favorites.find(seriesId)?.cover.orEmpty() }
        val record = WatchHistoryEntity(
            seriesId = seriesId,
            seriesTitle = seriesTitle,
            cover = resolvedCover,
            episodeId = episodeId,
            episodeNumber = episodeNumber,
            positionMs = positionMs.coerceAtLeast(0L),
            durationMs = durationMs.coerceAtLeast(0L),
            updatedAt = System.currentTimeMillis(),
            source = source.name,
            episodeCount = total,
        )
        if (!library.saveProgress(record)) return
        // A sign-out or account switch during the Room commit must not forward
        // the previous account's progress into the new session.
        if (library === currentLibrary()) onProgressSaved(record, total, forceCloudSync)
    }

    /**
     * 历史筛选用总集数：优先本行 [WatchHistoryEntity.episodeCount]，再回退收藏。
     * [resolveMissing] 为 true 时（「是否看完」已选）对仍缺总集的条目拉详情并写回。
     */
    suspend fun historyEpisodeTotals(
        history: List<WatchHistoryEntity>,
        resolveMissing: Boolean,
    ): Map<String, Int> = withContext(Dispatchers.IO) {
        val favTotals = currentLibrary().favorites.list()
            .associate { it.seriesId to it.episodeCount }
        val totals = LinkedHashMap<String, Int>(history.size)
        val missing = ArrayList<String>()
        for (row in history) {
            val known = maxOf(row.episodeCount, favTotals[row.seriesId] ?: 0)
            if (known > 0) {
                totals[row.seriesId] = known
            } else {
                missing += row.seriesId
            }
        }
        if (!resolveMissing || missing.isEmpty()) return@withContext totals
        for (seriesId in missing) {
            val total = runCatching { resolveEpisodeTotal(seriesId) }.getOrDefault(0)
            if (total <= 0) continue
            totals[seriesId] = total
            currentLibrary().history.bumpEpisodeCount(seriesId, total)
        }
        totals
    }

    suspend fun historyFor(seriesId: String): WatchHistoryEntity? = currentLibrary().history.find(seriesId)

    /** 续播起点：近片尾（≥95%）则从 0 起（通常应切下一集）。 */
    fun resumePositionMs(history: WatchHistoryEntity?): Long {
        if (history == null) return 0L
        val duration = history.durationMs
        val position = history.positionMs.coerceAtLeast(0L)
        if (duration > 5_000L && position >= (duration * 0.95).toLong()) return 0L
        return position
    }

    suspend fun clearHistory() {
        val library = currentLibrary()
        val existing = library.history.allForSync()
        library.clearHistory()
        onHistoryCleared(existing)
    }

    suspend fun deleteHistory(seriesId: String) {
        val id = seriesId.trim()
        if (id.isEmpty()) return
        val library = currentLibrary()
        val existing = library.history.find(id)
        library.deleteHistory(id)
        onHistoryDeleted(id, existing)
    }

    suspend fun favorites(): List<FavoriteEntity> = currentLibrary().favorites.list()

    /**
     * 收藏列表用：用详情接口校正总集数，**不**用观看进度集号。
     * 网络失败时保留库内原值；校正后写回 favorites，不改 updatedAt 以免打乱排序。
     */
    suspend fun favoritesWithResolvedEpisodeTotals(): List<FavoriteEntity> {
        val favoriteDao = currentLibrary().favorites
        return withContext(Dispatchers.IO) {
            favoriteDao.list().mapNotNull { fav ->
                val total = runCatching { resolveEpisodeTotal(fav.seriesId) }.getOrNull()
                if (total != null && total > 0 && total != fav.episodeCount) {
                    val fixed = fav.copy(episodeCount = total)
                    if (updateFavoriteMetadata(favoriteDao, fixed) > 0) fixed else favoriteDao.find(fav.seriesId)
                } else {
                    fav
                }
            }
        }
    }

    /** 详情/分集列表 → 真实总集数；与观看进度无关。 */
    suspend fun resolveEpisodeTotal(seriesId: String): Int = withContext(Dispatchers.IO) {
        val detail = appSource.fetchDetail(seriesId)
        episodeTotal(detail.series.episodeCount, detail.episodes.size)
    }

    suspend fun isFavorite(seriesId: String): Boolean = currentLibrary().favorites.exists(seriesId)

    /** Bind a visible action to the exact library that supplied its state. */
    internal data class FavoriteTarget(val seriesId: String, val library: LocalLibrary) {
        fun observe(): Flow<Boolean> = library.favorites.observeExists(seriesId)
    }

    internal suspend fun favoriteTarget(seriesId: String) = FavoriteTarget(seriesId, currentLibrary())

    internal suspend fun setPlayerFavorite(target: FavoriteTarget, series: Series, added: Boolean): Int? {
        if (series.id.isBlank() || series.id != target.seriesId || currentLibrary() !== target.library) return null
        val previous = if (added && (series.cover.isBlank() || series.episodeCount == 0)) {
            target.library.history.find(series.id)
        } else null
        val total = episodeTotal(series.episodeCount, previous?.episodeCount ?: 0)
        val record = favoriteRecord(series.id, series.title, series.cover.ifBlank { previous?.cover.orEmpty() },
            series.source, total)
        return if (applyFavorite(target.library, record, added) != null) total else null
    }

    suspend fun toggleFavorite(
        seriesId: String,
        seriesTitle: String,
        cover: String,
        source: SeriesSource,
        episodeCount: Int = 0,
    ): Boolean {
        val record = favoriteRecord(seriesId, seriesTitle, cover, source, episodeCount)
        return applyFavorite(currentLibrary(), record, desired = null) ?: false
    }

    /** Explicitly add or remove a favorite without toggling off an existing one. */
    suspend fun setFavorite(
        seriesId: String,
        seriesTitle: String,
        cover: String,
        source: SeriesSource,
        episodeCount: Int = 0,
        added: Boolean,
    ): Boolean {
        val record = favoriteRecord(seriesId, seriesTitle, cover, source, episodeCount)
        return applyFavorite(currentLibrary(), record, desired = added) ?: added
    }

    private fun favoriteRecord(
        seriesId: String, seriesTitle: String, cover: String, source: SeriesSource, episodeCount: Int,
    ) = FavoriteEntity(
        seriesId = seriesId,
        seriesTitle = seriesTitle,
        cover = CoverUrls.normalize(cover).ifBlank { cover },
        source = source.name,
        episodeCount = episodeCount.coerceAtLeast(0),
        updatedAt = System.currentTimeMillis(),
    )

    private suspend fun applyFavorite(
        library: LocalLibrary, record: FavoriteEntity, desired: Boolean?,
    ): Boolean? {
        if (library !== currentLibrary()) return null
        val changed = library.changeFavorite(record, desired)
        if (library !== currentLibrary()) return null
        if (changed != null) onFavoriteChanged(record, changed)
        return changed ?: desired
    }

    /** 批量编辑：移除收藏（已不在收藏则忽略）。 */
    suspend fun removeFavorite(seriesId: String) {
        val id = seriesId.trim()
        if (id.isEmpty()) return
        val library = currentLibrary()
        val current = library.favorites.find(id) ?: return
        applyFavorite(library, current, desired = false)
    }

    suspend fun refreshFavoriteMetadata(
        seriesId: String,
        seriesTitle: String,
        cover: String,
        source: SeriesSource,
        episodeCount: Int = 0,
    ) {
        val favoriteDao = currentLibrary().favorites
        val current = favoriteDao.find(seriesId) ?: return
        updateFavoriteMetadata(
            favoriteDao,
            current.copy(
                seriesTitle = seriesTitle,
                cover = CoverUrls.normalize(cover).ifBlank { cover },
                source = source.name,
                episodeCount = if (episodeCount > 0) episodeCount else current.episodeCount,
            ),
        )
    }

    private suspend fun updateFavoriteMetadata(favoriteDao: FavoriteDao, record: FavoriteEntity): Int =
        favoriteDao.updateMetadataIfCurrent(
            record.seriesId, record.updatedAt, record.seriesTitle, record.cover, record.source, record.episodeCount,
        )

    companion object {
        /** 离线选集可能只缓存了几集。没有全剧集数时保持未知，不能拿缓存条数或当前集号填充。 */
        fun episodeTotal(seriesEpisodeCount: Int, episodeListSize: Int, offlineOnly: Boolean = false): Int =
            maxOf(0, seriesEpisodeCount, if (offlineOnly) 0 else episodeListSize)

        /**
         * 登录后优先用账号态官方阅读接口；若账号会话校验/权限异常或仅返回试读，
         * 自动降级到匿名官方设备阅读接口（不走网页抓取，也不清空账号书架/进度）。
         */
        internal suspend fun readWithOfficialFallback(
            primary: suspend () -> PublishedChapter,
            fallback: suspend () -> PublishedChapter,
        ): PublishedChapter {
            val chapter = try {
                primary()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                // 明确的权限或频率限制要立即反馈给下载队列，避免继续请求后续章节。
                if (error is RedfruitCloudException && error.httpStatus in setOf(403, 429)) throw error
                if (error is OfficialReaderAuthException && error.code in setOf(101009, 101030)) throw error
                if (error !is OfficialReaderAuthException && error !is RedfruitCloudException) {
                    throw error
                }
                return try {
                    fallback()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Throwable) {
                    throw error
                }
            }
            if (!chapter.preview) return chapter
            val candidate = try {
                fallback()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                return chapter
            }
            return if (!candidate.preview || candidate.paragraphs.length > chapter.paragraphs.length) {
                candidate
            } else {
                chapter
            }
        }
    }
}
