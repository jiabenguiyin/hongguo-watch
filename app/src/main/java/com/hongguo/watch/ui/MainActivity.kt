package com.hongguo.watch.ui

import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.os.Bundle
import android.util.TypedValue
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.TextView
import android.widget.Toast
import androidx.activity.addCallback
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import androidx.core.view.doOnPreDraw
import androidx.core.view.updateLayoutParams
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.hongguo.watch.HongguoWatchApp
import com.hongguo.watch.R
import com.hongguo.watch.data.AppNotice
import com.hongguo.watch.data.CategoryFilterPolicy
import com.hongguo.watch.data.ChaseUpdatePolicy
import com.hongguo.watch.data.RankUnavailable
import com.hongguo.watch.data.SearchHistoryStore
import com.hongguo.watch.data.UpdateApkInstaller
import com.hongguo.watch.data.UpstreamTelemetry
import com.hongguo.watch.data.ViewingInterests
import com.hongguo.watch.data.cache.DownloadStatus
import com.hongguo.watch.data.cache.DownloadNetwork
import com.hongguo.watch.data.cache.downloadConnectivity
import com.hongguo.watch.data.BookShortcuts
import com.hongguo.watch.data.cache.VideoCacheEntry
import com.hongguo.watch.data.cache.VideoCacheManager
import com.hongguo.watch.data.cache.VideoCacheSeriesGroup
import com.hongguo.watch.data.db.FavoriteEntity
import com.hongguo.watch.data.db.WatchHistoryEntity
import com.hongguo.watch.data.model.AiSearchState
import com.hongguo.watch.data.model.Audiobook
import com.hongguo.watch.data.model.CatalogPage
import com.hongguo.watch.data.model.CategorySelectorGroup
import com.hongguo.watch.data.model.HomeCategory
import com.hongguo.watch.data.model.RankBoard
import com.hongguo.watch.data.model.RankCatalog
import com.hongguo.watch.data.model.RankQuery
import com.hongguo.watch.data.model.Series
import com.hongguo.watch.data.model.SeriesSource
import com.hongguo.watch.data.redfruit.RedfruitAccountState
import com.hongguo.watch.databinding.ActivityMainBinding
import com.hongguo.watch.player.WatchDecodePolicy
import com.hongguo.watch.player.PlayerDiagLog
import com.hongguo.watch.upstream.AiSearchPhase
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.Job
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : WatchDisplayActivity() {
    private lateinit var binding: ActivityMainBinding
    /** 首页、库和我的共用时钟。圆屏独立于 brandRow。 */
    private lateinit var toolbarClock: WatchToolbarClock
    private lateinit var adapter: SeriesListAdapter
    private lateinit var offlineAdapter: OfflineCacheAdapter
    private lateinit var libraryRowSwipe: SwipeRevealTouchListener
    private var mode = Mode.HOME
    private var librarySegment = LibrarySegmentPolicy.Segment.FAVORITES
    private var homeNav = HomeNav.RECOMMEND
    private var bookShortcuts = BookShortcuts.ALL
    private var lastQuery: String = ""
    private var categories: List<HomeCategory> = HomeCategory.homeTabs()
    private var rankCatalog = RankCatalog.initial
    private var rankQuery = RankQuery()
    private var rankVersion = ""
    private val rankMenu by lazy { RankMenu(this, ::selectRank) }
    private var categoriesReady: Boolean = false
    private var selectedCategoryId: String = HomeCategory.ID_RECOMMEND
    private var categoryFilterChipView: TextView? = null
    private var categoryChipViews: List<TextView> = emptyList()
    private var visibleChipCategories: List<HomeCategory> = emptyList()
    /** 按 req_scene（default / comic_series / ai_series）缓存上游多维筛选组。 */
    private val categorySelectorCache = mutableMapOf<String, List<CategorySelectorGroup>>()
    /** 按 category.id 记录附加筛选项（画风/排序/频道/状态/上新/题材/年代/角色）。 */
    private val categoryExtraFilters = mutableMapOf<String, Map<String, String>>()
    private var lastDisplaySettings = WatchDisplaySettings()
    private val roundLayout by lazy { WatchUi.useRoundLayout(this) }
    private val rectangularWatch by lazy { WatchUi.isRectangularWatch(this) }
    private val compactRound: Boolean
        get() = roundLayout && WatchUi.useCompactRoundLayout(this)
    /**
     * 22dp/26dp 紧凑二级芯片与搜索栏只用于真正的紧凑表盘。
     * [WatchUi.isCompactWatch] 会把 360dp 宽的短屏手机也算进去，手机应保持 24dp/28dp。
     */
    private val compactWatchChrome: Boolean by lazy {
        if (!WatchUi.isCompactWatch(this)) {
            false
        } else {
            val metrics = resources.displayMetrics
            val shortPx = minOf(metrics.widthPixels, metrics.heightPixels).coerceAtLeast(1)
            val longPx = maxOf(metrics.widthPixels, metrics.heightPixels)
            val watchAspect = longPx.toFloat() / shortPx <= 4f / 3f
            val watchUiMode = (resources.configuration.uiMode and Configuration.UI_MODE_TYPE_MASK) ==
                Configuration.UI_MODE_TYPE_WATCH
            roundLayout || watchUiMode || WatchDecodePolicy.isWatchLike(this) || watchAspect
        }
    }
    private val shortWatch: Boolean
        get() = roundLayout || WatchUi.hasShortViewport(this)
    private val useLibraryMenu: Boolean
        get() = shortWatch || WatchUi.isCompactWatch(this)
    private var firstResume = true
    private var startupDialog: CompletableDeferred<Unit>? = null
    private val windowFocused = MutableStateFlow(false)

    /** 首页分类流分页状态（推荐 / 榜单 / 题材）。 */
    private val feedItems = mutableListOf<Series>()
    private var feedPage = 0
    private var feedOffset = 0
    private var feedSession = ""
    private var feedHasMore = false
    private var feedLoadingMore = false
    /** 续页页脚：LOADING / SLOW / FAILED；失败待点重试时禁止静默再预取。 */
    private var feedLoadMoreUi = HomeFeedLoadMoreUi.State.HIDDEN
    private var feedSlowHintJob: Job? = null
    private var feedGeneration = 0
    private var feedJob: Job? = null
    private var feedRankBase = 0
    private var recommendation = RecommendationFeed()
    private var interests = ViewingInterests()
    private var discoveryPicks: List<Series> = emptyList()
    private var genreWarmJob: Job? = null
    private var recommendationStarting = false
    private var recommendationAutoPages = 0
    /** 切 Tab / 底栏离开首页时保留，返回直接 restore，避免整页重刷。 */
    private val homeFeedMemory = mutableMapOf<String, HomeFeedMemory>()
    private var lastCloudFavoritesSignature: String? = null
    private var lastCloudHistorySignature: String? = null
    private var mineLibraryKey: Pair<String?, Long>? = null
    private var shownResume: WatchHistoryEntity? = null
    private var mineAvatarUrl: String? = null
    private data class MineLayout(val compact: Boolean, val tight: Boolean, val dense: Boolean, val margin: Int)
    private var mineLayout: MineLayout? = null
    /**
     * 列表内容世代：切 Tab / 搜索 / 分类时递增。
     * 防止首页 feed 异步结果污染库（收藏/历史）adapter。
     */
    private var listGeneration = 0
    private data class OfflinePage(val generation: Int, val tab: HomeNav)
    private val retryOnReconnect = MutableStateFlow<OfflinePage?>(null)
    private var listJob: Job? = null
    /** 当前列表加载指示器；与 [ListLoadingPolicy] 对齐，避免双圈。 */
    private var listLoading = ListLoadingPolicy.Indicator.NONE
    /** 中心圈延迟显示；缓存/快路径命中前取消，避免半圈闪一下。 */
    private var centerLoadingDelayJob: Job? = null
    /** 搜索发现品类芯片：AI搜剧 / 全部 / 短剧 / 漫剧 / AI剧 / 听书 / 小说 / 爱情 / 古装。 */
    private var searchChipId: String = SEARCH_CHIP_ALL
    private var aiSearchMode: Boolean = false
    /** 听书子芯片：推荐 / 最近 / 离线 / 悬疑 / 玄幻 / 重生 / 都市 / 相声。 */
    private var audioChipId: String = AUDIO_CHIP_RECOMMEND
    private val audioChipCache = mutableMapOf<String, List<Audiobook>>()
    private var lastMiniAudioCoverUrl: String = ""
    private var hotBatchOffset: Int = 0
    /** 首页+库布局：true=列表模式；false=三列模式（默认）。键 library_layout_classic。 */
    private var homeLayoutList = false
    private var libraryLayoutList = false
    /** 全局列表模式偏好；听书频道不受圆屏首页强制列表特判影响。 */
    private var preferListMode = false

    /** 离线三列模式下暂存分组，点海报钻入分集。 */
    private var offlineGroupsSnapshot: List<VideoCacheSeriesGroup> = emptyList()
    private var offlineDanmakuRefreshJob: Job? = null
    private var offlineDanmakuStatusText: String? = null
    /** 收藏/历史/离线三列海报共用批量编辑；列表模式与离线钻入不启用。 */
    private var libraryEditMode = false
    private val librarySelectedIds = linkedSetOf<String>()
    private var libraryPosterSnapshot: List<HomeRow.Poster> = emptyList()
    private var libraryItemSnapshot: List<HomeRow.Item> = emptyList()
    /** 库内搜索（顶栏时钟左侧放大镜）。 */
    private var librarySearchOpen = false
    private var librarySearchQuery = ""
    /** 历史筛选条件（仅历史分段）。 */
    private var historyFilterCriteria = HistoryFilterPolicy.Criteria()

    private val container get() = (application as HongguoWatchApp).container
    private val searchHistory by lazy { SearchHistoryStore(applicationContext) }
    private val repo get() = container.repository
    private val updateDialogs by lazy { UpdateDialogs(this) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 个别启动器会在播放页上再压入一个首页。只忽略重复的桌面启动，保留库的明确跳转。
        if (savedInstanceState == null && !isTaskRoot && intent.action == Intent.ACTION_MAIN &&
            intent.hasCategory(Intent.CATEGORY_LAUNCHER) && !intent.hasExtra(EXTRA_OPEN_LIBRARY_SEGMENT) &&
            !intent.hasExtra(EXTRA_OPEN_LIBRARY_OFFLINE)
        ) {
            finish()
            return
        }
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        // 必须在 setContentView 之后：否则系统栏藏不住，底 Tab 会被挤扁
        if (WatchUi.isCompactWatch(this)) WatchUi.applyImmersive(this)
        toolbarClock = WatchToolbarClock(this, binding.toolbarClock)
        if (roundLayout) {
            binding.mainRoot.clipToPadding = false
            binding.contentViewport.addOnLayoutChangeListener { _, _, top, _, bottom, _, _, _, _ ->
                fitRoundViewport(top, bottom)
            }
        }
        binding.tabBar.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> fitDockIcons() }
        binding.mineContent.addOnLayoutChangeListener { _, _, top, _, bottom, _, oldTop, _, oldBottom ->
            if (bottom - top != oldBottom - oldTop) applyCompactMineLayout()
        }
        applyWatchChrome()
        // 仅进程冷启动盖开屏；配置变更 recreate / 回前台不闪。
        maybeShowColdStartSplash(savedInstanceState)

        adapter = SeriesListAdapter(
            onFavoriteClick = { series, currentlyFavorited ->
                toggleHistoryFavorite(series, currentlyFavorited)
            },
            onHotWordClick = { openSeries(it) },
            onDiscoveryClick = { openSeries(it) },
            onHeaderAction = { if (mode == Mode.HOME) refreshHotBatch() },
            onResumeClick = { resumeHistorySeries(it) },
            onItemLongClick = { series ->
                when {
                    mode == Mode.LIBRARY &&
                        librarySegmentSupportsBatchEdit() &&
                        libraryLayoutList -> {
                        if (libraryEditMode) {
                            toggleLibrarySelection(series.id)
                        } else {
                            enterLibraryEditMode(preselect = series.id)
                        }
                        true
                    }
                    mode == Mode.LIBRARY &&
                        librarySegmentSupportsBatchEdit() &&
                        !libraryLayoutList &&
                        !libraryEditMode -> {
                        enterLibraryEditMode(preselect = series.id)
                        true
                    }
                    else -> false
                }
            },
            onItemSwipeDelete = { series -> handleLibrarySwipeDelete(series) },
            onSelectionToggle = { series -> toggleLibrarySelection(series.id) },
            onLoadingFooterClick = { retryFeedLoadMore() },
        ) { series ->
            if (mode == Mode.LIBRARY && librarySegment == LibrarySegmentPolicy.Segment.OFFLINE) {
                val group = offlineGroupsSnapshot.firstOrNull { it.seriesId == series.id }
                if (group != null) {
                    openOfflineSeries(group)
                    return@SeriesListAdapter
                }
            }
            openSeries(series)
        }
        offlineAdapter = OfflineCacheAdapter(
            onOpenSeries = { openOfflineSeries(it) },
            onResumeSeries = { resumeOfflineSeries(it) },
            onPlay = { playOfflineEntry(it) },
            onDeleteEpisode = { confirmDeleteOfflineEntry(it) },
            onDeleteSeries = { confirmDeleteOfflineSeries(it) },
            onLongPressSeries = { group ->
                if (mode != Mode.LIBRARY ||
                    librarySegment != LibrarySegmentPolicy.Segment.OFFLINE ||
                    !libraryLayoutList
                ) {
                    false
                } else {
                    if (libraryEditMode) {
                        toggleLibrarySelection(group.seriesId)
                    } else {
                        enterLibraryEditMode(preselect = group.seriesId)
                    }
                    true
                }
            },
            onLongPressEpisode = { entry ->
                if (mode != Mode.LIBRARY ||
                    librarySegment != LibrarySegmentPolicy.Segment.OFFLINE ||
                    !offlineAdapter.isDrilledIn()
                ) {
                    false
                } else {
                    if (libraryEditMode) {
                        toggleLibrarySelection(entry.episodeId)
                    } else {
                        enterLibraryEditMode(preselect = entry.episodeId)
                    }
                    true
                }
            },
            onSelectionToggleSeries = { group -> toggleLibrarySelection(group.seriesId) },
            onSelectionToggleEpisode = { entry -> toggleLibrarySelection(entry.episodeId) },
        )
        binding.seriesList.layoutManager = watchListLayout(binding.mainRoot)
        binding.seriesList.enableRectangularMotion()
        if (roundLayout) binding.mineContent.useWatchScroll(binding.mainRoot, cards = true)
        else binding.mineContent.useRectangularScroll()
        binding.networkPanel.useRectangularScroll(fixed = setOf(binding.networkMessage))
        binding.seriesList.adapter = adapter
        binding.seriesList.itemAnimator = null
        libraryRowSwipe = SwipeRevealTouchListener(binding.seriesList)
        binding.seriesList.addOnItemTouchListener(libraryRowSwipe)
        binding.seriesList.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                if (dy != 0) libraryRowSwipe.closeOpenRow(animate = false)
                if (dy <= 0) return
                // 禁止在 scroll callback 里直接 notify（RecyclerView IllegalState）
                recyclerView.post { maybeLoadMoreFeed() }
            }
        })
        binding.swipeRefresh.setColorSchemeResources(R.color.accent)
        binding.swipeRefresh.setProgressBackgroundColorSchemeResource(R.color.bg_elevated)
        // 手表小屏适当拉大触发距离，避免列表轻微回拉或斜滑误触发下拉刷新
        binding.swipeRefresh.setDistanceToTriggerSync(WatchUi.dp(this, 104f))

        binding.searchButton.setOnClickListener { runSearch() }
        binding.searchInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                runSearch()
                true
            } else {
                false
            }
        }
        binding.swipeRefresh.setOnRefreshListener {
            // 用户下拉：只用 SwipeRefresh 圈，立刻藏中心 ProgressBar
            applyListLoading(ListLoadingPolicy.Indicator.REFRESH)
            when (mode) {
                Mode.HOME -> when {
                    homeNav == HomeNav.AUDIO -> loadAudiobookTab(fromSwipe = true)
                    homeNav == HomeNav.SEARCH && aiSearchMode && lastQuery.isNotBlank() ->
                        runAiSearch(fromSwipe = true)
                    homeNav == HomeNav.SEARCH && aiSearchMode -> {
                        showAiSearchLanding()
                        applyListLoading(ListLoadingPolicy.Indicator.NONE)
                    }
                    homeNav == HomeNav.SEARCH && lastQuery.isNotBlank() -> runSearch(fromSwipe = true)
                    homeNav == HomeNav.SEARCH -> showSearchDiscovery(fromSwipe = true)
                    else -> showHome(forceReload = true, fromSwipe = true)
                }
                Mode.LIBRARY -> showLibrary(fromSwipe = true)
                Mode.MINE -> Unit
            }
        }
        binding.navRecommend.setOnClickListener { selectHomeNav(HomeNav.RECOMMEND) }
        binding.navRank.setOnClickListener { selectHomeNav(HomeNav.RANK) }
        binding.navCategory.setOnClickListener { selectHomeNav(HomeNav.CATEGORY) }
        binding.navAudio.setOnClickListener { selectHomeNav(HomeNav.AUDIO) }
        binding.navNovel.setOnClickListener { startActivity(Intent(this, NovelStoreActivity::class.java)) }
        binding.navSearch.setOnClickListener { selectHomeNav(HomeNav.SEARCH) }
        binding.tabHome.setOnClickListener { showHome() }
        binding.tabLibrary.setOnClickListener {
            if (mode != Mode.LIBRARY) showLibrary()
        }
        binding.tabSettings.setOnClickListener { if (mode != Mode.MINE) showMine() }
        binding.networkRetry.setOnClickListener { retryHome() }
        binding.offlineStatus.setOnClickListener {
            if (offlineDanmakuStatusText != null) showOfflineActions() else DownloadsActivity.open(this)
        }
        binding.offlineBack.setOnClickListener {
            if (libraryEditMode) exitLibraryEditMode(reload = true) else closeOfflineSeriesDrillIn()
        }
        onBackPressedDispatcher.addCallback(this) {
            when {
                mode == Mode.LIBRARY && libraryEditMode -> exitLibraryEditMode(reload = true)
                mode == Mode.LIBRARY && offlineAdapter.isDrilledIn() -> closeOfflineSeriesDrillIn()
                mode == Mode.LIBRARY && (librarySearchOpen || librarySearchQuery.isNotBlank()) ->
                    closeLibrarySearch(clearQuery = true)
                else -> {
                    isEnabled = false
                    try { onBackPressedDispatcher.onBackPressed() } finally { isEnabled = true }
                }
            }
        }
        binding.segmentFavorites.setOnClickListener {
            showLibrary(segment = LibrarySegmentPolicy.Segment.FAVORITES)
        }
        binding.segmentHistory.setOnClickListener {
            showLibrary(segment = LibrarySegmentPolicy.Segment.HISTORY)
        }
        binding.segmentOffline.setOnClickListener {
            showLibrary(segment = LibrarySegmentPolicy.Segment.OFFLINE)
        }
        binding.favoritesFilterAll.setOnClickListener {
            // 全部：停留在本页收藏列表
            styleFavoritesFilterChips(foldersSelected = false)
            if (mode == Mode.LIBRARY && librarySegment == LibrarySegmentPolicy.Segment.FAVORITES) {
                loadFavoritesList(fromSwipe = false)
            }
        }
        binding.favoritesFilterFolders.setOnClickListener {
            styleFavoritesFilterChips(foldersSelected = true)
            startActivity(Intent(this, FavoritesFoldersActivity::class.java))
        }
        binding.favoritesFilterEdit.setOnClickListener {
            if (!libraryLayoutList && librarySegmentSupportsBatchEdit()) {
                enterLibraryEditMode()
            }
        }
        binding.librarySelectAll.setOnClickListener { toggleSelectAllLibrary() }
        binding.libraryEditDone.setOnClickListener { exitLibraryEditMode(reload = true) }
        binding.libraryDeleteBar.setOnClickListener { confirmDeleteSelectedLibrary() }
        binding.librarySearchToggle.setOnClickListener { toggleLibrarySearch() }
        binding.compactLibrarySegment.setOnClickListener { showCompactLibrarySegments() }
        binding.compactLibraryOptions.setOnClickListener { showCompactLibraryOptions() }
        binding.librarySearchSubmit.setOnClickListener {
            applyLibrarySearchQuery(binding.librarySearchInput.text?.toString().orEmpty())
            hideKeyboard()
        }
        binding.historyChipAll.setOnClickListener {
            historyFilterCriteria = HistoryFilterPolicy.Criteria()
            refreshHistoryFilterChips()
            if (mode == Mode.LIBRARY && librarySegment == LibrarySegmentPolicy.Segment.HISTORY) {
                loadHistoryList(fromSwipe = false)
            }
        }
        binding.historyChipAudio.setOnClickListener {
            openAudiobookHome(AUDIO_CHIP_RECENT)
        }
        binding.historyChipEp10.setOnClickListener {
            historyFilterCriteria = historyFilterCriteria.copy(
                episodes = HistoryFilterPolicy.EpisodesMin.OVER_10,
            )
            refreshHistoryFilterChips()
            if (mode == Mode.LIBRARY && librarySegment == LibrarySegmentPolicy.Segment.HISTORY) {
                loadHistoryList(fromSwipe = false)
            }
        }
        binding.historyChipFilter.setOnClickListener { showHistoryFilterSheet() }
        binding.historyChipEdit.setOnClickListener {
            if (!libraryLayoutList && librarySegmentSupportsBatchEdit()) {
                enterLibraryEditMode()
            }
        }
        binding.librarySearchInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                applyLibrarySearchQuery(binding.librarySearchInput.text?.toString().orEmpty())
                hideKeyboard()
                true
            } else {
                false
            }
        }
        binding.mineAccountCard.setOnClickListener {
            startActivity(Intent(this, AccountSyncActivity::class.java))
        }
        binding.mineQuickFavorites.setOnClickListener { openLibraryShortcut(LibrarySegmentPolicy.Segment.FAVORITES) }
        binding.mineQuickHistory.setOnClickListener { openLibraryShortcut(LibrarySegmentPolicy.Segment.HISTORY) }
        binding.mineQuickOffline.setOnClickListener { openLibraryShortcut(LibrarySegmentPolicy.Segment.OFFLINE) }
        val openSettings = View.OnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
                if (compactWatchChrome) addFlags(Intent.FLAG_ACTIVITY_NO_ANIMATION)
            })
        }
        binding.mineQuickSettings.setOnClickListener(openSettings)
        binding.mineSettingsButton.setOnClickListener(openSettings)
        binding.mineReaderCard.setOnClickListener { openBookshelf() }
        WatchUi.fitButtonLabel(binding.mineInterests)
        WatchUi.fitButtonLabel(binding.mineXiaoguo)
        binding.mineInterests.setOnClickListener {
            startActivity(Intent(this, ViewingInterestsActivity::class.java))
        }
        binding.mineXiaoguo.setOnClickListener { XiaoguoActivity.open(this) }
        container.viewingInterests.bind(this)
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                container.viewingInterests.state.collect { snapshot ->
                    if (snapshot.value != interests) {
                        interests = snapshot.value
                        if (mode == Mode.HOME && homeNav == HomeNav.RECOMMEND && recommendation.size > 0 &&
                            !homeListScrolledAwayFromTop()
                        ) {
                            displayRecommendations(recommendation.ordered(interests, discoveryPicks), append = false)
                        }
                    }
                }
            }
        }
        binding.mineAudiobookCard.setOnClickListener {
            if (container.audiobookPlayer.state.value.hasActiveSession) {
                startActivity(Intent(this, AudiobookPlayerActivity::class.java))
            } else {
                openAudiobookHome(AUDIO_CHIP_RECOMMEND)
            }
        }
        binding.audioMiniBar.setOnClickListener {
            startActivity(Intent(this, AudiobookPlayerActivity::class.java))
        }
        binding.audioMiniPlayPause.setOnClickListener {
            container.audiobookPlayer.togglePlayPause()
        }
        binding.audioMiniClose.setOnClickListener {
            container.audiobookPlayer.stopAndClear()
        }
        binding.mineReservationCard.setOnClickListener {
            val unread = container.reservationMonitor.badgeState.value.onlineUnreadText
            startActivity(
                Intent(this, ReservationsActivity::class.java).apply {
                    if (unread.isNotBlank()) {
                        putExtra(ReservationsActivity.EXTRA_INITIAL_TAB, "ONLINE")
                    }
                },
            )
        }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                retryOnReconnect.collectLatest { page ->
                    if (page != null) retryWhenOnline(page)
                }
            }
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                container.settings.shortcuts.distinctUntilChanged().collectLatest { (entries, visible) ->
                    bookShortcuts = entries
                    binding.mineAudiobookCard.isVisible = entries.audio
                    binding.mineReaderCard.isVisible = entries.novels
                    binding.mineReservationCard.isVisible = visible
                    binding.mineSecondaryShortcuts.isVisible = entries.showSecondaryRow(visible)
                    refreshBookTabs()
                    if (visible) {
                        // 预约快照包含整个本地预约列表，随页面生命周期预读，不能在点击时解析。
                        withContext(Dispatchers.IO) { container.reservationMonitor.refreshBadgeFromStore() }
                        container.reservationMonitor.badgeState.collect { renderMineReservationBadge(it) }
                    }
                }
            }
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                container.audiobookPlayer.state
                    .distinctUntilChangedBy { s ->
                        listOf(
                            s.hasActiveSession,
                            s.book?.id,
                            s.book?.title,
                            s.book?.cover,
                            s.currentChapter?.id,
                            s.currentChapter?.title,
                            s.isPlaying,
                            s.isLoading,
                            s.waitingForFocus,
                        )
                    }
                    .collect { state ->
                        renderAudioMiniBar(state)
                        if (mode == Mode.MINE) renderMineAudiobookCard(state)
                    }
            }
        }

        lifecycleScope.launch {
            container.settings.libraryLayoutList.collect { stored -> updateLayoutPreference(stored) }
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                container.redfruitAccount.status.collect { state ->
                    if (mode == Mode.MINE) renderMineAccount(state)
                    if (mode == Mode.LIBRARY &&
                        !state.favoritesLoading &&
                        state.favorites != null &&
                        librarySegment == LibrarySegmentPolicy.Segment.FAVORITES
                    ) {
                        val signature = "${state.librarySyncedRevision}:${state.favorites.hashCode()}"
                        if (signature != lastCloudFavoritesSignature) {
                            lastCloudFavoritesSignature = signature
                            loadFavoritesList(fromSwipe = false, preserveScroll = true)
                        }
                    } else if (mode == Mode.LIBRARY &&
                        !state.historyLoading &&
                        state.history != null &&
                        librarySegment == LibrarySegmentPolicy.Segment.HISTORY
                    ) {
                        val signature = "${state.librarySyncedRevision}:${state.history.hashCode()}"
                        if (signature != lastCloudHistorySignature) {
                            lastCloudHistorySignature = signature
                            loadHistoryList(fromSwipe = false, preserveScroll = true)
                        }
                    }
                }
            }
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    var previousCount = container.downloads.tasks.value.size
                    container.downloads.tasks.collect { tasks ->
                        if (mode == Mode.LIBRARY && librarySegment == LibrarySegmentPolicy.Segment.OFFLINE) {
                            refreshOfflineStatus()
                            if (tasks.size != previousCount) {
                                loadOfflineCacheList(fromSwipe = false, preserveScroll = true)
                            }
                        }
                        previousCount = tasks.size
                    }
                }
                launch { container.downloads.network.collect { refreshOfflineStatus() } }
                launch { container.bookDownloads.tasks.collect { refreshOfflineStatus() } }
            }
        }
        val app = application as HongguoWatchApp
        val startupNotices = app.notices
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.RESUMED) {
                // 等开屏、时间锁或其他窗口让出焦点。公告和更新提示只依次显示。
                windowFocused.first { it }
                val announcement = startupNotices.takeStartupNotice()
                if (isFinishing) return@repeatOnLifecycle
                windowFocused.first { it }
                showFirstRunNotice(announcement)?.await()
                windowFocused.first { it }
                if (com.hongguo.watch.BuildConfig.ISOLATED_75132) return@repeatOnLifecycle
                val release = app.appUpdates.takeStartupUpdate() ?: return@repeatOnLifecycle
                windowFocused.first { it }
                if (!isFinishing && !isDestroyed) updateDialogs.showAvailable(release)
            }
        }

        if (savedInstanceState != null) {
            homeNav = HomeNav.entries.firstOrNull { it.name == savedInstanceState.getString(STATE_HOME_NAV) }
                ?: HomeNav.RECOMMEND
            selectedCategoryId = savedInstanceState.getString(STATE_CATEGORY) ?: HomeCategory.ID_RECOMMEND
            librarySegment = LibrarySegmentPolicy.Segment.entries.firstOrNull {
                it.name == savedInstanceState.getString(STATE_LIBRARY_SEGMENT)
            } ?: LibrarySegmentPolicy.Segment.FAVORITES
            mode = Mode.entries.firstOrNull {
                it.name == savedInstanceState.getString(STATE_MODE)
            } ?: if (savedInstanceState.getBoolean(STATE_LIBRARY)) Mode.LIBRARY else Mode.HOME
            when (mode) {
                Mode.MINE -> showMine()
                Mode.LIBRARY -> showLibrary()
                Mode.HOME -> when {
                    homeNav == HomeNav.SEARCH -> {
                        binding.searchInput.setText(savedInstanceState.getString(STATE_SEARCH).orEmpty())
                        runSearch()
                    }
                    else -> showHome()
                }
            }
        } else if (intent.hasExtra(EXTRA_OPEN_LIBRARY_SEGMENT)) {
            showLibrary(segment = requestedLibrarySegment(intent))
        } else if (intent.getBooleanExtra(EXTRA_OPEN_LIBRARY_OFFLINE, false)) {
            showLibrary(segment = LibrarySegmentPolicy.Segment.OFFLINE)
        } else {
            showHome()
        }
        warmGenresInBackground()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(STATE_MODE, mode.name)
        outState.putString(STATE_HOME_NAV, homeNav.name)
        outState.putString(STATE_CATEGORY, selectedCategoryId)
        outState.putBoolean(STATE_LIBRARY, mode == Mode.LIBRARY)
        outState.putString(STATE_LIBRARY_SEGMENT, librarySegment.name)
        outState.putString(STATE_SEARCH, lastQuery)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.hasExtra(EXTRA_OPEN_LIBRARY_SEGMENT)) {
            showLibrary(segment = requestedLibrarySegment(intent))
        } else if (intent.getBooleanExtra(EXTRA_OPEN_LIBRARY_OFFLINE, false)) {
            showLibrary(segment = LibrarySegmentPolicy.Segment.OFFLINE)
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        windowFocused.value = hasFocus
        if (hasFocus && WatchUi.isCompactWatch(this)) WatchUi.applyImmersive(this)
    }

    override fun onResume() {
        super.onResume()
        container.accountSync.onForeground()
        container.redfruitAccount.onForeground()
        if (recreateForDisplaySizeChange()) return
        if (WatchUi.isCompactWatch(this)) WatchUi.applyImmersive(this)
        // 从收藏夹页返回时恢复「全部」芯片（收藏夹是独立页入口）
        if (mode == Mode.LIBRARY && librarySegment == LibrarySegmentPolicy.Segment.FAVORITES) {
            styleFavoritesFilterChips(foldersSelected = false)
        }
        // 时间锁：额度用尽则锁住应用直至 PIN
        TimeLockGate.enforceIfBlocked(
            activity = this,
            timeLock = container.timeLock,
            finishIfCancel = false,
        )
        // 超过 6 小时 TTL 时在回到首页时异步更新接口清单；未过期时只是一次内存判断。
        lifecycleScope.launch { container.upstreamConfig.refreshIfStale() }
        lifecycleScope.launch { UpstreamTelemetry.flush() }
        // 返回首页可能只是取消安装或刚授予权限，不能据此判断安装已完成。
        if (firstResume) lifecycleScope.launch(Dispatchers.IO) {
            UpdateApkInstaller.cleanupOnAppStart(applicationContext)
            if (UpdateApkInstaller.consumeDeletedToast()) {
                withContext(Dispatchers.Main) {
                    Toast.makeText(
                        this@MainActivity,
                        R.string.update_apk_auto_deleted,
                        Toast.LENGTH_SHORT,
                    ).show()
                }
            }
        }
        lifecycleScope.launch(Dispatchers.IO) {
            runCatching { container.reservationMonitor.checkNow(force = false) }
        }
        if (WatchDisplaySettings.load(this) != lastDisplaySettings) {
            applyWatchChrome()
            if (mode == Mode.HOME) {
                when (homeNav) {
                    HomeNav.SEARCH -> renderSearchChips()
                    HomeNav.AUDIO -> renderAudioChips()
                    else -> renderSubChips()
                }
            }
        }
        if (firstResume) {
            firstResume = false
            // 首屏若从状态恢复直接落在听书/搜索，补一次偏好对齐，避免首帧错版。
            refreshHomeLayoutIfNeeded()
            return
        }
        when (mode) {
            Mode.LIBRARY -> showLibrary(preserveScroll = true)
            Mode.HOME -> {
                if (homeNav == HomeNav.AUDIO) {
                    loadAudiobookTab(fromSwipe = false)
                } else {
                    refreshHomeLayoutIfNeeded()
                }
            }
            Mode.MINE -> {
                refreshHomeLayoutIfNeeded()
                // 从设置/播放器返回时保留当前滚动位置，按最新记录刷新续播卡片即可。
                applyCompactMineLayout()
                renderMineAccount(container.redfruitAccount.status.value, reloadResume = true)
            }
        }
    }

    /** 圆屏首页使用推荐卡片，库仍可在海报和列表之间切换。各自保存快照布局。 */
    private fun updateLayoutPreference(preferList: Boolean) {
        val preferChanged = preferList != preferListMode
        preferListMode = preferList
        val nextHome = preferList || roundLayout
        val homeChanged = nextHome != homeLayoutList
        var repaintedAudio = false
        if (homeChanged) {
            val repaint = mode == Mode.HOME && !firstResume && adapter.itemCount > 0
            if (repaint) captureHomeFeedMemory()
            homeLayoutList = nextHome
            if (repaint) {
                applyHomeLayoutChange()
                repaintedAudio = homeNav == HomeNav.AUDIO
            }
        }
        if (mode == Mode.LIBRARY && !firstResume && preferLibraryList(preferList) != libraryLayoutList) {
            showLibrary(preserveScroll = true)
        }
        // 圆屏首页被特判为列表时 nextHome 不变，但听书频道仍要跟随全局列表/海报偏好。
        if (mode == Mode.HOME && homeNav == HomeNav.AUDIO && !firstResume && preferChanged && !repaintedAudio) {
            loadAudiobookTab()
        }
        // 圆屏首页被特判为列表时 nextHome 不变；搜索页的听书/小说列表也要跟随偏好。
        if (mode == Mode.HOME && homeNav == HomeNav.SEARCH && !firstResume && preferChanged && !homeChanged &&
            !aiSearchMode && (searchChipId == SEARCH_CHIP_AUDIO || searchChipId == SEARCH_CHIP_NOVEL)
        ) {
            if (lastQuery.isBlank()) showSearchDiscovery() else runSearch()
        }
    }

    private fun preferLibraryList(preferList: Boolean): Boolean =
        preferList || (compactRound && librarySegment == LibrarySegmentPolicy.Segment.HISTORY)

    private fun refreshHomeLayoutIfNeeded() {
        lifecycleScope.launch { updateLayoutPreference(container.settings.libraryLayoutListNow()) }
    }

    private fun applyHomeLayoutChange() {
        when {
            homeNav == HomeNav.AUDIO -> loadAudiobookTab()
            homeNav == HomeNav.SEARCH && aiSearchMode && lastQuery.isNotBlank() -> runAiSearch()
            homeNav == HomeNav.SEARCH && aiSearchMode -> showAiSearchLanding()
            homeNav == HomeNav.SEARCH && lastQuery.isNotBlank() -> runSearch()
            homeNav == HomeNav.SEARCH -> showSearchDiscovery()
            else -> {
                if (!restoreHomeFeedMemoryIfPresent(forceReload = false)) {
                    showHome(forceReload = true)
                }
            }
        }
    }

    private fun openLibraryShortcut(segment: LibrarySegmentPolicy.Segment) {
        offlineAdapter.closeSeries()
        librarySearchOpen = false
        librarySearchQuery = ""
        binding.librarySearchInput.setText("")
        if (segment == LibrarySegmentPolicy.Segment.HISTORY) historyFilterCriteria = HistoryFilterPolicy.Criteria()
        showLibrary(segment = segment)
    }

    private fun fitRoundViewport(top: Int, bottom: Int) = with(binding) {
        val preferred = WatchUi.preferredInsets(this@MainActivity)
        val auto = lastDisplaySettings.horizontalPercent == WatchDisplaySettings.AUTO_MARGIN
        val expand = if (auto && mainRoot.paddingLeft == preferred.horizontal &&
            mainRoot.paddingRight == preferred.horizontal
        ) {
            val diameter = minOf(mainRoot.height, mainRoot.width)
            val cards = if (mode == Mode.MINE) mineContent.hasRoundCards() else seriesList.hasRoundCards()
            if (cards) RoundListMotion.cardExpansion(diameter, resources.displayMetrics.density,
                preferred.horizontal, 0, auto)
            else if (mode == Mode.MINE) 0 else WatchPresentation.middleExpansion(
                diameter / 2,
                minOf(top, mainRoot.height - bottom),
                preferred.horizontal,
                WatchUi.dp(this@MainActivity, 5f),
            )
        } else 0
        val params = contentViewport.layoutParams as android.widget.LinearLayout.LayoutParams
        if (params.leftMargin != -expand) {
            params.leftMargin = -expand
            params.rightMargin = -expand
            contentViewport.layoutParams = params
        }
    }

    private fun fitDockIcons() = with(binding) {
        val width = minOf(tabHome.width, tabLibrary.width, tabSettings.width)
        val label = maxOf(
            tabHome.paint.measureText(tabHome.text.toString()),
            tabSettings.paint.measureText(tabSettings.text.toString()),
        )
        val show = WatchPresentation.showDockIcons(roundLayout, width, label, WatchUi.dp(this@MainActivity, 32f))
        if ((tabHome.icon != null) == show) return@with
        tabHome.setIconResource(if (show) R.drawable.ic_watch_home else 0)
        tabLibrary.setIconResource(if (show) R.drawable.ic_watch_library else 0)
        tabSettings.setIconResource(if (show) R.drawable.ic_watch_profile else 0)
    }

    private fun applyWatchChrome() {
        lastDisplaySettings = WatchDisplaySettings.load(this)
        val round = WatchUi.useRoundLayout(this)
        val cornerSafe = WatchUi.needsCornerSafeInset(this)
        val toolbarHeight = resources.getDimensionPixelSize(R.dimen.watch_top_h)
        binding.bottomChrome.layoutParams = binding.bottomChrome.layoutParams.apply {
            height = WatchUi.navigationHeight(this@MainActivity)
        }
        binding.brandRow.layoutParams = binding.brandRow.layoutParams.apply {
            height = when {
                rectangularWatch || compactRound -> toolbarHeight
                else -> android.view.ViewGroup.LayoutParams.WRAP_CONTENT
            }
        }
        if (rectangularWatch) alignRectangularTabs()
        if (compactRound) {
            binding.contentViewport.updateLayoutParams<android.widget.LinearLayout.LayoutParams> {
                topMargin = resources.getDimensionPixelSize(R.dimen.watch_toolbar_gap)
            }
        }
        binding.librarySearchToggle.layoutParams = binding.librarySearchToggle.layoutParams.apply {
            width = WatchUi.dp(this@MainActivity, if (compactRound) 32f else 28f)
            height = width
        }
        // 从整行像素扣除页签周围已有的间距，避免分别取整导致首页和库相差一像素。
        val tabHeight = when {
            compactRound -> toolbarHeight - binding.homeNavRow.paddingBottom -
                (binding.homeNavRow.layoutParams as android.widget.LinearLayout.LayoutParams).topMargin
            round -> WatchUi.dp(this, 29f)
            shortWatch || rectangularWatch -> WatchUi.dp(this, 32f)
            else -> toolbarHeight
        }
        val navTabs = listOf(
            binding.navRecommend,
            binding.navRank,
            binding.navCategory,
            binding.navAudio,
            binding.navNovel,
            binding.navSearch,
        )
        navTabs.forEach { tab ->
            tab.layoutParams = (tab.layoutParams as android.widget.LinearLayout.LayoutParams).apply {
                width = 0
                weight = 1f
                marginStart = 0
            }
            tab.minHeight = tabHeight
            tab.minimumHeight = tab.minHeight
            tab.textSize = if (round) 11f else 12f
            val space = WatchUi.dp(this, 1.5f)
            tab.setPadding(space, 0, space, 0)
            tab.maxLines = 1
            WatchUi.fitButtonLabel(tab)
        }
        val labelWidth = navTabs.maxOf { tab -> kotlin.math.ceil(tab.paint.measureText(tab.text.toString())).toInt() }
        val navWidth = (labelWidth + WatchUi.dp(this, 5f)) * navTabs.size
        WatchUi.applySafePadding(
            binding.mainRoot, topChrome = binding.brandRow, bottomChrome = binding.bottomChrome,
            pillHeight = binding.bottomChrome.layoutParams.height,
            roundHomeNavigation = WatchUi.HomeNavigation(binding.homeNavRow, navWidth),
        )
        val listBottom = when {
            compactRound -> WatchUi.dp(this, 4f)
            round -> WatchUi.dp(this, 14f)
            cornerSafe -> WatchUi.dp(this, 10f)
            else -> WatchUi.dp(this, 6f)
        }
        binding.seriesList.setPadding(
            binding.seriesList.paddingLeft,
            binding.seriesList.paddingTop,
            binding.seriesList.paddingRight,
            listBottom,
        )
        val emptyPad = when {
            round -> WatchUi.dp(this, 28f)
            cornerSafe -> WatchUi.dp(this, 22f)
            else -> WatchUi.dp(this, 20f)
        }
        binding.emptyView.setPadding(
            emptyPad,
            binding.emptyView.paddingTop,
            emptyPad,
            binding.emptyView.paddingBottom,
        )
        val searchHeight = WatchUi.dp(this, if (compactWatchChrome) 26f else 28f)
        val searchFields = listOf(
            binding.searchInput,
            binding.searchButton,
            binding.librarySearchInput,
            binding.librarySearchSubmit,
        )
        searchFields.forEach { view ->
            view.layoutParams = view.layoutParams.apply { height = searchHeight }
            view.requestLayout()
        }
    }

    /** 首页与库的第二行同高。标题栏内的图标、时钟和文字不再随所选页签上下跳动。 */
    private fun alignRectangularTabs() = with(binding) {
        val gap = resources.getDimensionPixelSize(R.dimen.watch_toolbar_gap)
        brandRow.setPadding(0, 0, 0, 0)
        homeNavRow.updateLayoutParams<android.widget.LinearLayout.LayoutParams> { topMargin = 0 }
        librarySegmentRow.updateLayoutParams<android.widget.LinearLayout.LayoutParams> { topMargin = 0 }
        librarySegmentRow.setPadding(gap, gap / 2, gap, gap - gap / 2)
        categoryScroll.updateLayoutParams<android.widget.LinearLayout.LayoutParams> { topMargin = gap }
        categoryRow.setPadding(0, 0, 0, 0)
        contentViewport.updateLayoutParams<android.widget.LinearLayout.LayoutParams> { topMargin = gap }
    }

    private fun selectHomeNav(nav: HomeNav) {
        if (mode != Mode.HOME) {
            mode = Mode.HOME
            highlightBottomTabs(home = true)
        }
        if (homeNav == nav && lastQuery.isBlank() && nav != HomeNav.SEARCH) return
        // 离开当前首页流前落盘内存快照
        captureHomeFeedMemory()
        homeNav = nav
        lastQuery = ""
        binding.searchInput.setText("")
        applyHomeChrome()
        highlightHomeNav()
        when (nav) {
            HomeNav.AUDIO -> {
                adapter.showResumeHint = false
                binding.librarySegmentRow.visibility = View.GONE
                binding.favoritesFilterRow.visibility = View.GONE
                loadAudiobookTab()
            }
            HomeNav.SEARCH -> {
                adapter.showResumeHint = false
                binding.librarySegmentRow.visibility = View.GONE
                binding.favoritesFilterRow.visibility = View.GONE
                binding.searchInput.requestFocus()
                if (aiSearchMode) showAiSearchLanding() else showSearchDiscovery()
            }
            HomeNav.RECOMMEND, HomeNav.RANK, HomeNav.CATEGORY -> {
                selectedCategoryId = HomeNavPolicy.resolveSelectedCategoryId(
                    nav,
                    selectedCategoryId,
                    categories,
                )
                renderSubChips()
                binding.emptyView.visibility = View.GONE
                adapter.showResumeHint = false
                // 有快照：直接恢复列表+滚动，禁止 clear + 整页重拉（体感「冻结/重新刷了」）
                if (restoreHomeFeedMemoryIfPresent(forceReload = false)) {
                    applyListLoading(ListLoadingPolicy.Indicator.NONE)
                    return
                }
                applyListLoading(ListLoadingPolicy.Indicator.CENTER)
                val token = beginListLoad(clearAdapter = true)
                listJob = lifecycleScope.launch {
                    try {
                        ensureHomeLayoutPreference()
                        if (token != listGeneration || mode != Mode.HOME) return@launch
                        loadHomeNavigation(token)
                    } catch (e: Exception) {
                        if (token != listGeneration || mode != Mode.HOME) return@launch
                        if (adapter.itemCount > 0) {
                            Toast.makeText(this@MainActivity, R.string.error_network, Toast.LENGTH_SHORT).show()
                        } else {
                            showHomeError()
                        }
                    } finally {
                        if (token == listGeneration) {
                            applyListLoading(ListLoadingPolicy.Indicator.NONE)
                        }
                    }
                }
            }
        }
    }

    private fun showHome(forceReload: Boolean = false, fromSwipe: Boolean = false) {
        libraryRowSwipe.closeOpenRow()
        val switchingToHome = mode != Mode.HOME
        if (switchingToHome && homeNav == HomeNav.AUDIO && !bookShortcuts.audio) {
            homeNav = HomeNav.RECOMMEND
            lastQuery = ""
        }
        mode = Mode.HOME
        exitLibraryEditMode(reload = false)
        adapter.swipeActionsEnabled = false
        binding.librarySearchToggle.visibility = View.GONE
        binding.librarySearchRow.visibility = View.GONE
        binding.historyFilterChipScroll.visibility = View.GONE
        binding.libraryEditBar.visibility = View.GONE
        binding.libraryDeleteBar.visibility = View.GONE
        highlightBottomTabs(home = true)
        if ((homeNav == HomeNav.SEARCH || homeNav == HomeNav.AUDIO) && !forceReload && !switchingToHome) {
            applyHomeChrome()
            highlightHomeNav()
            return
        }
        if (homeNav == HomeNav.AUDIO) {
            applyHomeChrome()
            highlightHomeNav()
            binding.brandTitle.text = getString(R.string.app_name)
            loadAudiobookTab(fromSwipe = fromSwipe)
            return
        }
        if (homeNav == HomeNav.SEARCH) {
            homeNav = HomeNav.RECOMMEND
        }
        selectedCategoryId = HomeNavPolicy.resolveSelectedCategoryId(
            homeNav,
            selectedCategoryId,
            categories,
        )
        lastQuery = ""
        binding.searchInput.setText("")
        applyHomeChrome()
        highlightHomeNav()
        binding.brandTitle.text = getString(R.string.app_name)
        binding.emptyView.visibility = View.GONE
        adapter.showResumeHint = false

        // 已在首页且非强制：保留当前 feed，勿 beginListLoad（会 resetFeedState）
        if (!switchingToHome && !forceReload && !fromSwipe &&
            homeNav != HomeNav.SEARCH && (feedItems.isNotEmpty() || recommendation.size > 0) && adapter.itemCount > 0
        ) {
            applyListLoading(ListLoadingPolicy.Indicator.NONE)
            return
        }

        val retainKey = currentFeedMemoryKey(homeNav, selectedCategoryId)
        val hasRetain = retainKey != null && homeFeedMemory[retainKey]?.rows?.isNotEmpty() == true
        // 与旧行为一致：下拉 fromSwipe 不清空（原地整块替换）；仅强制硬刷新才 blank
        val hardReload = forceReload && !fromSwipe
        val retainRecommendation = !switchingToHome && homeNav == HomeNav.RECOMMEND && recommendation.size > 0
        val clear = !retainRecommendation && ListTabPolicy.shouldClearHomeAdapter(
            switchingToHome = switchingToHome,
            forceReload = hardReload,
            hasRetainedFeed = hasRetain,
        )

        if (!fromSwipe && !hardReload &&
            HomeFeedRetainPolicy.shouldRestore(forceReload = false, hasSnapshot = hasRetain)
        ) {
            if (restoreHomeFeedMemoryIfPresent(forceReload = false)) {
                applyListLoading(ListLoadingPolicy.Indicator.NONE)
                return
            }
        }

        if (fromSwipe || hardReload) {
            retainKey?.let { homeFeedMemory.remove(it) }
        }

        val hadContent = adapter.itemCount > 0
        applyListLoading(
            ListLoadingPolicy.choose(
                swipeRefreshing = fromSwipe || binding.swipeRefresh.isRefreshing,
                clearingList = clear,
                hasVisibleContent = hadContent && !clear,
            ),
        )
        val token = beginListLoad(clearAdapter = clear, retainRecommendation = retainRecommendation)
        if (clear) binding.seriesList.scrollToPosition(0)
        listJob = lifecycleScope.launch {
            try {
                ensureHomeLayoutPreference()
                if (token != listGeneration || mode != Mode.HOME) return@launch
                loadHomeNavigation(token, forceCategories = forceReload)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                if (token != listGeneration || mode != Mode.HOME) return@launch
                // 已有缓存/旧内容时只 Toast，勿清空（含冷启动先画缓存后刷网失败）
                if (adapter.itemCount > 0) {
                    if (hasWindowFocus()) {
                        Toast.makeText(this@MainActivity, R.string.error_network, Toast.LENGTH_SHORT).show()
                    }
                } else {
                    showHomeError()
                }
            } finally {
                if (token == listGeneration) {
                    applyListLoading(ListLoadingPolicy.Indicator.NONE)
                }
            }
        }
    }

    /** 读取与库共用的列表/三列偏好，并套到首页 RecyclerView。 */
    private suspend fun ensureHomeLayoutPreference() {
        // The preference observer corrects the layout when storage becomes available.
        val preferList = kotlinx.coroutines.withTimeoutOrNull(450L) {
            container.settings.libraryLayoutListNow()
        } ?: preferListMode
        preferListMode = preferList
        if (mode != Mode.HOME) return
        homeLayoutList = preferList || roundLayout
        useSeriesAdapter(posterGrid = LibrarySegmentPolicy.usesPosterGrid(homeLayoutList))
    }

    private suspend fun loadHomeNavigation(token: Int, forceCategories: Boolean = false) {
        // 推荐和榜单已有本地分类，只在题材页请求题材列表。
        if (homeNav == HomeNav.CATEGORY) {
            ensureCategories(token, force = forceCategories)
        }
        if (token != listGeneration || mode != Mode.HOME) return
        selectedCategoryId = HomeNavPolicy.resolveSelectedCategoryId(homeNav, selectedCategoryId, categories)
        renderSubChips()
        if (homeNav == HomeNav.CATEGORY && HomeNavPolicy.genreCategories(categories).isEmpty()) {
            // 分类面板本身没取到时需要重试入口，与一个正常分类的零结果分开。
            showHomeError()
            return
        }
        loadSelectedCategory(token)
    }

    /**
     * 启动后预热题材芯片（先读磁盘缓存 ~2ms 秒就绪，再在后台静默校验最新题材）。
     * 让「分类」首次点击与「榜单」一样：立即出芯片 + 秒画上次缓存列表，无需先等一次网络来回。
     */
    private fun warmGenresInBackground() {
        if (genreWarmJob?.isActive == true) return
        genreWarmJob = lifecycleScope.launch {
            val cached = withContext(Dispatchers.IO) { container.homeFeedCache.readGenres() }
            if (cached.isNotEmpty() && HomeNavPolicy.genreCategories(categories).isEmpty()) {
                categories = HomeCategory.homeTabs() + cached
                categoriesReady = true
                if (mode == Mode.HOME && homeNav == HomeNav.CATEGORY) {
                    renderSubChips()
                }
            }
            if (isNetworkOffline()) return@launch
            val panel = try {
                repo.homeDiscovery()
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                return@launch
            }
            if (panel.items.isNotEmpty()) {
                discoveryPicks = panel.items.distinctBy { it.id }
                offerDiscoveryPicks()
                launch(Dispatchers.IO) { container.homeFeedCache.writePicks(panel.items) }
            }
            val loaded = HomeCategory.homeTabs() + panel.categories
            val freshGenres = HomeNavPolicy.genreCategories(loaded)
            if (freshGenres.isEmpty()) return@launch
            withContext(Dispatchers.IO) { container.homeFeedCache.writeGenres(freshGenres) }
            val changed = HomeNavPolicy.genreCategories(categories) != freshGenres
            categories = loaded
            categoriesReady = true
            if (changed && mode == Mode.HOME && homeNav == HomeNav.CATEGORY) {
                selectedCategoryId = HomeNavPolicy.resolveSelectedCategoryId(
                    homeNav,
                    selectedCategoryId,
                    categories,
                )
                renderSubChips()
            }
        }
    }

    private suspend fun ensureCategories(token: Int, force: Boolean = false) {
        if (!force && categoriesReady && HomeNavPolicy.genreCategories(categories).isNotEmpty()) return
        if (!force) {
            val cached = withContext(Dispatchers.IO) { container.homeFeedCache.readGenres() }
            if (token != listGeneration || mode != Mode.HOME) return
            if (cached.isNotEmpty()) {
                categories = HomeCategory.homeTabs() + cached
                categoriesReady = true
                return
            }
        }
        val loaded = repo.homeCategories()
        if (token != listGeneration || mode != Mode.HOME) return
        val freshGenres = HomeNavPolicy.genreCategories(loaded)
        if (freshGenres.isNotEmpty()) {
            withContext(Dispatchers.IO) { container.homeFeedCache.writeGenres(freshGenres) }
        }
        // 刷新失败时保留已展示过的题材，避免把上一屏及可用的离线内容清空。
        if (freshGenres.isEmpty() && HomeNavPolicy.genreCategories(categories).isNotEmpty()) return
        categories = loaded
        categoriesReady = freshGenres.isNotEmpty()
        if (categories.none { it.id == selectedCategoryId }) {
            selectedCategoryId = HomeCategory.ID_RECOMMEND
        }
    }

    private fun retryHome() {
        if (mode != Mode.HOME) return
        if (homeNav == HomeNav.RECOMMEND && discoveryPicks.isEmpty() && !isNetworkOffline()) {
            warmGenresInBackground()
        }
        when (homeNav) {
            HomeNav.SEARCH -> if (binding.searchInput.text.isNullOrBlank()) showSearchDiscovery() else runSearch()
            HomeNav.AUDIO -> loadAudiobookTab()
            else -> showHome(forceReload = true)
        }
    }

    private suspend fun retryWhenOnline(page: OfflinePage) {
        // 只在当前空页等待网络稳定。换页、手动重试和退后台都会注销回调。
        try {
            downloadConnectivity(applicationContext, kotlinx.coroutines.flow.flowOf(false)).first {
                if (it == DownloadNetwork.OFFLINE) return@first false
                delay(300)
                !isNetworkOffline()
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            return // 部分手表禁用网络回调，仍可手动重试。
        }
        if (page.generation == listGeneration && mode == Mode.HOME && homeNav == page.tab &&
            (binding.networkPanel.isVisible || feedLoadMoreUi == HomeFeedLoadMoreUi.State.RETRY_HOME) &&
            retryOnReconnect.value == page
        ) {
            retryOnReconnect.value = null
            retryHome()
        }
    }

    private fun showHomeError(slow: Boolean = false) {
        adapter.submit(emptyList())
        binding.emptyView.isVisible = false
        val offline = isNetworkOffline()
        val allowRank = !offline && homeNav == HomeNav.RECOMMEND
        binding.networkMessage.setText(when {
            offline -> R.string.watch_no_network
            slow -> R.string.recommend_slow
            else -> R.string.watch_unavailable
        })
        binding.networkOffline.setText(if (allowRank) R.string.recommend_open_rank else R.string.watch_open_offline)
        binding.networkOffline.setOnClickListener {
            if (allowRank) selectHomeNav(HomeNav.RANK) else openLibraryShortcut(LibrarySegmentPolicy.Segment.OFFLINE)
        }
        // 在测量之前决定空态高度，避免隐藏图标后仍占着位置，把两个操作挤出圆屏。
        if (shortWatch && homeNav == HomeNav.SEARCH) binding.categoryScroll.isVisible = false
        binding.networkIcon.isVisible = offline && !shortWatch &&
            binding.contentViewport.height >= WatchUi.dp(this, 116f)
        binding.networkPanel.isVisible = true
        binding.networkPanel.scrollTo(0, 0)
        retryOnReconnect.value = if (offline) OfflinePage(listGeneration, homeNav) else null
    }

    /** 同一时刻只亮一种加载指示器（中心圈 / 下拉圈 / 无）。 */
    private fun applyListLoading(indicator: ListLoadingPolicy.Indicator) {
        listLoading = indicator
        binding.recommendationPlaceholder.isVisible = false
        centerLoadingDelayJob?.cancel()
        centerLoadingDelayJob = null
        when (indicator) {
            ListLoadingPolicy.Indicator.NONE -> {
                binding.loading.visibility = View.GONE
                if (binding.swipeRefresh.isRefreshing) {
                    binding.swipeRefresh.isRefreshing = false
                }
            }
            ListLoadingPolicy.Indicator.CENTER -> {
                // 先藏圈：短于 CENTER_DELAY_MS 的缓存/快网首屏不闪半圈
                binding.loading.visibility = View.GONE
                if (binding.swipeRefresh.isRefreshing) {
                    binding.swipeRefresh.isRefreshing = false
                }
                centerLoadingDelayJob = lifecycleScope.launch {
                    delay(ListLoadingPolicy.CENTER_DELAY_MS)
                    if (listLoading == ListLoadingPolicy.Indicator.CENTER) {
                        if (mode == Mode.HOME && homeNav == HomeNav.RECOMMEND) {
                            binding.recommendationPlaceholder.listMode = homeLayoutList
                            binding.recommendationPlaceholder.isVisible =
                                adapter.contentItemCount() == 0 && !binding.networkPanel.isVisible
                        } else {
                            binding.loading.visibility = View.VISIBLE
                        }
                    }
                }
            }
            ListLoadingPolicy.Indicator.REFRESH -> {
                binding.loading.visibility = View.GONE
                if (!binding.swipeRefresh.isRefreshing) {
                    binding.swipeRefresh.isRefreshing = true
                }
            }
        }
    }

    /** 列表已有内容时藏中心遮罩，避免「有行还叠大圈」。 */
    private fun hideCenterLoadingIfContentVisible() {
        if (adapter.itemCount <= 0) return
        val next = ListLoadingPolicy.afterContentShown(listLoading)
        if (next != listLoading) applyListLoading(next)
    }

    private fun applyHomeChrome() {
        binding.networkPanel.isVisible = false
        if (homeNav != HomeNav.RANK) {
            binding.categoryScroll.isFillViewport = false
            binding.categoryRow.gravity = android.view.Gravity.CENTER_VERTICAL
        }
        val home = mode == Mode.HOME
        binding.mineContent.visibility = View.GONE
        binding.swipeRefresh.visibility = View.VISIBLE
        binding.homeNavRow.visibility =
            if (HomeNavPolicy.showHomeNavChrome(home)) View.VISIBLE else View.GONE
        restoreBrandChrome()
        binding.brandRow.visibility = if (roundLayout) View.GONE else View.VISIBLE
        binding.librarySegmentRow.visibility = View.GONE
        binding.favoritesFilterRow.visibility = View.GONE
        binding.searchRow.visibility =
            if (home && HomeNavPolicy.showSearchRow(homeNav)) View.VISIBLE else View.GONE
        binding.categoryScroll.visibility =
            if (home && (HomeNavPolicy.showSubChips(homeNav) || homeNav == HomeNav.SEARCH || homeNav == HomeNav.AUDIO)) {
                View.VISIBLE
            } else {
                View.GONE
            }
        if (home && homeNav == HomeNav.SEARCH) {
            syncSearchChrome()
            renderSearchChips()
        } else if (home && homeNav == HomeNav.AUDIO) {
            renderAudioChips()
        }
    }

    private fun showMine() {
        libraryRowSwipe.closeOpenRow()
        if (mode == Mode.HOME) captureHomeFeedMemory()
        mode = Mode.MINE
        if (roundLayout) fitRoundViewport(binding.contentViewport.top, binding.contentViewport.bottom)
        restoreBrandChrome()
        binding.brandRow.isVisible = !roundLayout
        binding.brandIcon.isVisible = false
        exitLibraryEditMode(reload = false)
        adapter.swipeActionsEnabled = false
        beginListLoad(clearAdapter = false)
        highlightBottomTabs(mine = true)
        if (binding.searchInput.hasFocus() || binding.librarySearchInput.hasFocus()) hideKeyboard()
        binding.brandTitle.text = getString(R.string.tab_mine)
        binding.homeNavRow.visibility = View.GONE
        binding.searchRow.visibility = View.GONE
        binding.categoryScroll.visibility = View.GONE
        binding.librarySegmentRow.visibility = View.GONE
        binding.favoritesFilterRow.visibility = View.GONE
        binding.librarySearchToggle.visibility = View.GONE
        binding.librarySearchRow.visibility = View.GONE
        binding.historyFilterChipScroll.visibility = View.GONE
        binding.libraryEditBar.visibility = View.GONE
        binding.libraryDeleteBar.visibility = View.GONE
        binding.swipeRefresh.visibility = View.GONE
        binding.emptyView.visibility = View.GONE
        applyListLoading(ListLoadingPolicy.Indicator.NONE)
        if (!binding.mineContent.isVisible) binding.mineContent.scrollTo(0, 0)
        binding.mineContent.visibility = View.VISIBLE
        applyCompactMineLayout()
        renderMineAccount(container.redfruitAccount.status.value, reloadResume = true)
        renderMineAudiobookCard(container.audiobookPlayer.state.value)
    }

    private fun renderAudioMiniBar(state: com.hongguo.watch.audio.AudiobookPlaybackState) {
        val book = state.book
        val chapter = state.currentChapter
        val visible = state.hasActiveSession && book != null && chapter != null && !libraryEditMode
        binding.audioMiniBar.isVisible = visible
        if (!visible || book == null || chapter == null) return
        if (book.cover != lastMiniAudioCoverUrl) {
            lastMiniAudioCoverUrl = book.cover
            binding.audioMiniCover.loadCoverFast(
                url = book.cover,
                width = WatchUi.dp(this, 24f),
                height = WatchUi.dp(this, 24f),
                radiusDp = 5f,
            )
        }
        binding.audioMiniTitle.text = book.title
        val statusPrefix = when {
            state.isLoading -> getString(R.string.loading)
            state.isPlaying -> getString(R.string.mine_audiobook_playing_badge)
            else -> getString(R.string.mine_audiobook_paused_badge)
        }
        binding.audioMiniSubtitle.text = "$statusPrefix · ${chapter.title}"
        binding.audioMiniPlayPause.setImageResource(
            if (state.playbackRequested) R.drawable.ic_pause else R.drawable.ic_play,
        )
        binding.audioMiniPlayPause.contentDescription = getString(
            if (state.playbackRequested) R.string.audiobook_action_pause else R.string.audiobook_action_play,
        )
    }

    private fun renderMineAudiobookCard(state: com.hongguo.watch.audio.AudiobookPlaybackState) {
        val book = state.book
        val chapter = state.currentChapter
        if (state.hasActiveSession && book != null && chapter != null) {
            val playing = state.isPlaying || state.isLoading
            binding.mineAudiobookBadge.isVisible = true
            binding.mineAudiobookBadge.setText(
                if (playing) R.string.mine_audiobook_playing_short else R.string.mine_audiobook_paused_short,
            )
            binding.mineAudiobookCard.contentDescription = "${book.title} · ${chapter.title}"
            return
        }
        binding.mineAudiobookBadge.isVisible = false
        binding.mineAudiobookCard.contentDescription = getString(R.string.mine_audiobook_title)
    }

    private fun openAudiobookHome(chipId: String = AUDIO_CHIP_RECOMMEND) {
        audioChipId = chipId
        if (mode != Mode.HOME) {
            mode = Mode.HOME
        }
        homeNav = HomeNav.AUDIO
        renderAudioChips()
        loadAudiobookTab(fromSwipe = false)
    }

    private fun renderMineReservationBadge(
        badge: com.hongguo.watch.data.ReservationCheckCoordinator.BadgeState,
    ) {
        val unread = badge.onlineUnreadText.trim()
        binding.mineReservationBadge.isVisible = unread.isNotBlank()
        if (unread.isNotBlank()) {
            val digits = Regex("\\d+").find(unread)?.value
            binding.mineReservationBadge.text = digits?.toIntOrNull()?.coerceAtMost(99)?.toString() ?: "新"
        }
        binding.mineReservationCard.contentDescription = when {
            unread.isNotBlank() -> "${getString(R.string.mine_reservation_title)}，$unread"
            badge.pendingCount > 0 -> getString(R.string.mine_reservation_summary_pending, badge.pendingCount)
            else -> getString(R.string.mine_reservation_title)
        }
    }

    private fun renderMineAccount(state: RedfruitAccountState, reloadResume: Boolean = false) {
        val name = state.accountName?.takeIf { it.isNotBlank() }
        val title = name ?: getString(
            when {
                state.restoring -> R.string.mine_account_title
                compactRound -> R.string.watch_mine_signin
                else -> R.string.mine_account_sign_in
            },
        )
        val accountHint = when {
            name != null && state.writeSyncStatus ==
                com.hongguo.watch.data.redfruit.RedfruitWriteSyncStatus.RUNNING ->
                if (compactRound) R.string.mine_account_compact_syncing else R.string.mine_account_syncing
            name != null && state.writeSyncStatus ==
                com.hongguo.watch.data.redfruit.RedfruitWriteSyncStatus.FAILED ->
                if (compactRound) R.string.mine_account_compact_failed else R.string.mine_account_sync_failed
            name != null && state.autoSyncEnabled ->
                if (compactRound) R.string.mine_account_compact_auto_sync else R.string.redfruit_sync_enabled
            name != null ->
                if (compactRound) R.string.mine_account_compact_connected else R.string.mine_account_connected
            state.restoring ->
                if (compactRound) R.string.mine_account_compact_loading else R.string.mine_account_loading
            else ->
                if (compactRound) R.string.mine_account_compact_sign_in else R.string.mine_account_cloud_hint
        }
        if (binding.mineAccountName.text != title) binding.mineAccountName.text = title
        val hint = getString(accountHint)
        if (binding.mineAccountHint.text != hint) binding.mineAccountHint.text = hint
        binding.mineAccountHint.isVisible = !roundLayout || name != null || state.restoring ||
            resources.configuration.fontScale <= 1.15f
        val avatar = state.accountAvatarUrl?.trim()?.takeIf { name != null && it.isNotEmpty() }
        if (avatar != mineAvatarUrl) {
            mineAvatarUrl = avatar
            binding.mineAccountAvatar.bindAccountAvatar(avatar, fallback = R.drawable.ic_watch_avatar)
        }
        val libraryKey = name to state.librarySyncedRevision
        if (state.restoring) {
            listJob?.cancel()
            binding.mineResumeCard.visibility = View.GONE
            shownResume = null
            mineLibraryKey = null
            return
        }
        if (reloadResume || mineLibraryKey != libraryKey) {
            if (mineLibraryKey?.first != name) {
                binding.mineResumeCard.visibility = View.GONE
                shownResume = null
            }
            mineLibraryKey = libraryKey
            loadMineResume()
        }
    }

    private fun applyCompactMineLayout() = with(binding) {
        fun px(dp: Int) = WatchUi.dp(this@MainActivity, dp.toFloat())
        // 实际可用高度扣除了表壳圆角、顶部和底栏；有续播时设置也应留在首屏。
        val availableHeight = mineContent.height.takeIf { it > 0 } ?: contentViewport.height
        val compact = shortWatch || availableHeight in 1 until px(220)
        // The two discovery actions need a full touch row above the navigation capsule.
        val tight = roundLayout || availableHeight in 1 until px(186)
        val dense = compact || availableHeight < px(270)
        val margin = px(when {
            roundLayout && availableHeight >= px(156) -> 6
            compact -> 2
            dense -> 3
            else -> 6
        })
        val layout = MineLayout(compact, tight, dense, margin)
        if (mineLayout == layout) return@with
        mineLayout = layout
        if (roundLayout) {
            mineBody.gravity = android.view.Gravity.CENTER_VERTICAL
            mineBody.setPadding(0, px(2), 0, px(4))
        }
        mineSettingsButton.minimumHeight = px(if (dense) 46 else 54)
        mineSettingsButton.isVisible = !compact
        mineQuickSettings.isVisible = compact
        mineAccountCard.minimumHeight = px(if (tight) 38 else if (compact) 48 else if (dense) 54 else 68)
        mineAccountCard.setPadding(px(8), px(if (tight) 2 else 6), px(7), px(if (tight) 2 else 6))
        val avatar = px(if (tight) 26 else if (compact) 34 else 42)
        mineAccountAvatar.updateLayoutParams { width = avatar; height = avatar }
        mineAccountName.textSize = if (tight) 12f else if (compact) 14f else 15f
        mineAccountHint.textSize = if (tight) 10f else 11f
        val shortcutMargin = if (tight) px(2) else margin
        mineShortcuts.updateLayoutParams<android.widget.LinearLayout.LayoutParams> {
            topMargin = shortcutMargin
            bottomMargin = shortcutMargin
        }
        mineResumeCard.updateLayoutParams<android.widget.LinearLayout.LayoutParams> {
            bottomMargin = if (tight) px(2) else px(6)
        }
        mineSecondaryShortcuts.updateLayoutParams<android.widget.LinearLayout.LayoutParams> {
            topMargin = if (tight) 0 else px(3)
            bottomMargin = shortcutMargin
        }
        mineDiscoveryActions.updateLayoutParams<android.widget.LinearLayout.LayoutParams> {
            topMargin = if (tight) 0 else px(4)
            bottomMargin = if (tight) px(2) else px(4)
        }
        val quickLinks = listOf(
            mineQuickFavorites,
            mineQuickHistory,
            mineQuickOffline,
            mineQuickSettings,
            mineAudiobookQuick,
            mineReaderCard,
            mineReservationQuick,
        )
        for (link in quickLinks) {
            link.minHeight = px(if (tight) 35 else if (dense) 44 else 52)
            link.minimumHeight = link.minHeight
            link.textSize = if (compact) 11f else 12f
            link.compoundDrawablePadding = px(if (compact) 2 else 4)
            val inset = px(if (tight) 2 else 4)
            link.setPadding(0, inset, 0, inset)
            link.compoundDrawablesRelative[1]?.let { icon ->
                val size = px(if (tight) 17 else 20)
                icon.setBounds(0, 0, size, size)
                link.setCompoundDrawablesRelative(null, icon, null, null)
            }
        }
        val y = px(if (tight) 2 else if (dense) 4 else 7)
        mineResumeCard.minimumHeight = px(if (tight) 36 else if (compact) 42 else 54)
        mineResumeCard.setPadding(px(8), y, px(8), y)
        mineResumeCover.updateLayoutParams {
            width = px(if (tight) 21 else if (dense) 30 else 37)
            height = px(if (tight) 28 else if (dense) 40 else 50)
        }
        mineResumeLabel.isVisible = !compact
        mineResumeTitle.textSize = if (tight) 11f else 13f
        mineResumeEpisode.textSize = if (tight) 10f else 11f
        val play = px(if (tight) 24 else 30)
        mineResumePlay.updateLayoutParams { width = play; height = play }
    }

    private fun loadMineResume() {
        listJob?.cancel()
        listJob = lifecycleScope.launch {
            try {
                val item = withContext(Dispatchers.IO) {
                    repo.recentHistory().firstOrNull { it.episodeNumber > 0 || it.episodeId.isNotBlank() }
                }
                if (mode != Mode.MINE) return@launch
                // 从设置返回仍需检查历史清空和进度变化；记录未变时复用已绘制的封面。
                if (item == shownResume && (item != null) == binding.mineResumeCard.isVisible) return@launch
                shownResume = item
                binding.mineResumeCard.visibility = if (item != null) View.VISIBLE else View.GONE
                if (item == null) return@launch
                val series = historyClassicRow(item, item.episodeCount).series
                binding.mineResumeCover.loadCoverFast(
                    series.cover,
                    width = binding.mineResumeCover.layoutParams.width,
                    height = binding.mineResumeCover.layoutParams.height,
                    radiusDp = 5f,
                )
                binding.mineResumeTitle.text = series.title
                val position = repo.resumePositionMs(item)
                val progress = WatchPresentation.episodeProgress(position, item.durationMs)
                binding.mineResumeProgress.isVisible = progress != null && position > 0
                binding.mineResumeProgress.progress = progress ?: 0
                binding.mineResumeEpisode.text = when {
                    item.episodeNumber > 0 && position > 0 ->
                        getString(R.string.watch_resume_time, item.episodeNumber, WatchPresentation.episodeTime(position))
                    item.episodeNumber > 0 -> getString(R.string.redfruit_cloud_episode, item.episodeNumber)
                    else -> getString(R.string.redfruit_cloud_action_resume)
                }
                binding.mineResumeCard.contentDescription = getString(
                    R.string.watch_mine_resume_desc, series.title, binding.mineResumeEpisode.text,
                )
                binding.mineResumeCard.setOnClickListener { resumeHistorySeries(series) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                binding.mineResumeCard.visibility = View.GONE
                shownResume = null
                mineLibraryKey = null
                android.util.Log.w("MainActivity", "Failed to load the most recent viewing record", failure)
            }
        }
    }

    private fun refreshBookTabs() {
        // 通过最近收听等入口进入时临时保留当前页签，切走后再次隐藏。
        binding.navAudio.isVisible = bookShortcuts.audio || (mode == Mode.HOME && homeNav == HomeNav.AUDIO)
        binding.navNovel.isVisible = bookShortcuts.novels
    }

    private fun highlightHomeNav() {
        refreshBookTabs()
        val active = ContextCompat.getColor(this, R.color.text_primary)
        val muted = ContextCompat.getColor(this, R.color.text_secondary)
        fun style(view: TextView, selected: Boolean) {
            view.setTextColor(if (selected) active else muted)
            view.setBackgroundResource(
                if (selected) R.drawable.bg_home_nav_selected else R.drawable.bg_top_tab_idle,
            )
            view.paint.isFakeBoldText = selected
            view.invalidate()
        }
        style(binding.navRecommend, homeNav == HomeNav.RECOMMEND)
        style(binding.navRank, homeNav == HomeNav.RANK)
        style(binding.navCategory, homeNav == HomeNav.CATEGORY)
        style(binding.navAudio, homeNav == HomeNav.AUDIO)
        style(binding.navNovel, false)
        style(binding.navSearch, homeNav == HomeNav.SEARCH)
    }

    /** 切换列表内容源时调用：作废首页 feed 与进行中的列表协程。 */
    private fun beginListLoad(clearAdapter: Boolean, retainRecommendation: Boolean = false): Int {
        retryOnReconnect.value = null
        binding.networkPanel.isVisible = false
        listJob?.cancel()
        resetFeedState(retainRecommendation)
        val token = ++listGeneration
        if (clearAdapter) {
            adapter.submit(emptyList())
        }
        return token
    }

    private fun resetFeedState(retainRecommendation: Boolean = false) {
        feedJob?.cancel()
        feedGeneration++
        recommendationStarting = false
        recommendationAutoPages = 0
        feedLoadMoreUi = HomeFeedLoadMoreUi.State.HIDDEN
        setFeedLoadingMore(false)
        if (retainRecommendation) return
        recommendation = RecommendationFeed()
        feedItems.clear()
        feedPage = 0
        feedOffset = 0
        feedSession = ""
        rankVersion = ""
        feedHasMore = false
        feedRankBase = 0
    }

    /** 续页 / 首屏后台凑批时底部「正在加载…」；不碰 scroll，不 clear 列表。 */
    private fun setFeedLoadingMore(loading: Boolean) {
        feedSlowHintJob?.cancel()
        feedSlowHintJob = null
        feedLoadingMore = loading
        if (loading) {
            feedLoadMoreUi = HomeFeedLoadMoreUi.State.LOADING
            refreshFeedLoadingFooter()
            val gen = feedGeneration
            feedSlowHintJob = lifecycleScope.launch {
                delay(HomeFeedLoadMoreUi.SLOW_HINT_MS)
                if (!feedLoadingMore || feedGeneration != gen) return@launch
                if (mode != Mode.HOME || homeNav == HomeNav.SEARCH) return@launch
                feedLoadMoreUi = HomeFeedLoadMoreUi.State.SLOW
                refreshFeedLoadingFooter()
            }
        } else if (feedLoadMoreUi != HomeFeedLoadMoreUi.State.FAILED) {
            feedLoadMoreUi = HomeFeedLoadMoreUi.State.HIDDEN
            refreshFeedLoadingFooter()
        } else {
            refreshFeedLoadingFooter()
        }
    }

    /** 续页失败：保留 hasMore，页脚可点重试；禁止静默藏 footer。 */
    private fun showFeedLoadMoreFailed() {
        feedSlowHintJob?.cancel()
        feedSlowHintJob = null
        feedLoadingMore = false
        feedLoadMoreUi = HomeFeedLoadMoreUi.State.FAILED
        refreshFeedLoadingFooter()
    }

    private fun retryFeedLoadMore() {
        if (mode != Mode.HOME || homeNav == HomeNav.SEARCH) return
        if (homeNav == HomeNav.RECOMMEND && feedLoadMoreUi == HomeFeedLoadMoreUi.State.RETRY_HOME) {
            if (!recommendationStarting) retryHome()
            return
        }
        if (!feedHasMore) return
        // 取消仍在跑的阻塞请求协程，避免迟到结果与新一轮打架
        feedJob?.cancel()
        feedLoadingMore = false
        feedLoadMoreUi = HomeFeedLoadMoreUi.State.HIDDEN
        loadMoreFeed()
    }

    private fun refreshFeedLoadingFooter() {
        val show = mode == Mode.HOME &&
            homeNav != HomeNav.SEARCH &&
            adapter.contentItemCount() > 0 &&
            feedLoadMoreUi != HomeFeedLoadMoreUi.State.HIDDEN
        if (!show) {
            adapter.setLoadingFooter(HomeFeedLoadMoreUi.State.HIDDEN)
        } else {
            adapter.setLoadingFooter(feedLoadMoreUi)
        }
    }

    private data class HomeFeedMemory(
        val nav: HomeNav,
        val categoryId: String,
        val rows: List<HomeRow>,
        val feedItems: List<Series>,
        val feedPage: Int,
        val feedOffset: Int,
        val feedSession: String,
        val rankVersion: String,
        val rankBoard: RankBoard?,
        val feedHasMore: Boolean,
        val feedRankBase: Int,
        val layoutList: Boolean,
        val firstVisiblePosition: Int,
        val scrollOffsetPx: Int,
        val recommendation: RecommendationFeed,
        val footer: HomeFeedLoadMoreUi.State,
        val refreshing: Boolean,
        val autoPages: Int,
        val interests: ViewingInterests,
    )

    private fun activeCategoryExtraFilters(categoryId: String = selectedCategoryId): Map<String, String> =
        categoryExtraFilters[categoryId].orEmpty()

    private fun currentFeedMemoryKey(
        nav: HomeNav = homeNav,
        categoryId: String = selectedCategoryId,
    ): String? {
        val base = HomeFeedRetainPolicy.memoryKey(nav, categoryId) ?: return null
        if (nav == HomeNav.RANK) return rankQuery.cacheKey
        return if (nav == HomeNav.CATEGORY) {
            CategoryFilterPolicy.memoryCategoryKey(base, activeCategoryExtraFilters(categoryId))
        } else {
            base
        }
    }

    /** 离开首页流前调用：保存 adapter 行 + 分页游标 + 滚动位置。 */
    private fun captureHomeFeedMemory() {
        if (homeNav == HomeNav.SEARCH || homeNav == HomeNav.AUDIO) return
        val key = currentFeedMemoryKey(homeNav, selectedCategoryId) ?: return
        if (feedItems.isEmpty() && adapter.itemCount <= 0) return
        if (homeNav == HomeNav.RECOMMEND && recommendation.size == 0) return
        val rows = adapter.snapshotRows()
        if (rows.isEmpty()) return
        if (homeNav == HomeNav.RANK) {
            if (feedItems.isEmpty()) return
            // Hundreds of possible month/filter combinations. Retain only recent watch lists.
            homeFeedMemory.remove(key)
            val previous = homeFeedMemory.filterValues { it.nav == HomeNav.RANK }.keys
            if (previous.size >= 6) homeFeedMemory.remove(previous.first())
        }
        val lm = binding.seriesList.layoutManager as? LinearLayoutManager
        val pos = (lm?.findFirstVisibleItemPosition() ?: 0).coerceAtLeast(0)
        val child = lm?.findViewByPosition(pos)
        val offset = (child?.top ?: binding.seriesList.paddingTop) - binding.seriesList.paddingTop
        homeFeedMemory[key] = HomeFeedMemory(
            nav = homeNav,
            categoryId = selectedCategoryId,
            rows = rows,
            feedItems = feedItems.toList(),
            feedPage = feedPage,
            feedOffset = feedOffset,
            feedSession = feedSession,
            rankVersion = rankVersion,
            rankBoard = if (homeNav == HomeNav.RANK) rankCatalog.board(rankQuery) else null,
            feedHasMore = feedHasMore,
            feedRankBase = feedRankBase,
            layoutList = homeLayoutList,
            firstVisiblePosition = pos,
            scrollOffsetPx = offset,
            recommendation = recommendation,
            footer = feedLoadMoreUi,
            refreshing = recommendationStarting,
            autoPages = recommendationAutoPages,
            interests = interests,
        )
    }

    /**
     * 若有对应导航/分类的内存快照则恢复并返回 true。
     * 不调用 [beginListLoad]，避免 reset 游标；作废进行中的加载协程。
     */
    private fun restoreHomeFeedMemoryIfPresent(forceReload: Boolean): Boolean {
        if (forceReload || homeNav == HomeNav.SEARCH) return false
        if (homeNav == HomeNav.CATEGORY && (!categoriesReady || HomeNavPolicy.genreCategories(categories).isEmpty())) {
            return false
        }
        val key = currentFeedMemoryKey(homeNav, selectedCategoryId) ?: return false
        val mem = homeFeedMemory[key] ?: return false
        if (mem.nav != homeNav) return false
        if (mem.rows.isEmpty() && mem.feedItems.isEmpty()) return false
        if (!HomeFeedRetainPolicy.shouldRestore(forceReload = false, hasSnapshot = true)) return false

        listJob?.cancel()
        feedJob?.cancel()
        retryOnReconnect.value = null
        listGeneration++
        feedGeneration++
        feedLoadMoreUi = HomeFeedLoadMoreUi.State.HIDDEN
        setFeedLoadingMore(false)

        selectedCategoryId = HomeNavPolicy.resolveSelectedCategoryId(
            mem.nav,
            mem.categoryId,
            categories,
        )
        feedItems.clear()
        feedItems += mem.feedItems
        feedPage = mem.feedPage
        feedOffset = mem.feedOffset
        feedSession = mem.feedSession
        rankVersion = mem.rankVersion
        mem.rankBoard?.let { rankCatalog = rankCatalog.restoreBoard(rankQuery, it) }
        feedHasMore = mem.feedHasMore
        feedRankBase = mem.feedRankBase
        recommendationStarting = false
        val reorder = mem.nav == HomeNav.RECOMMEND && mem.interests != interests
        recommendation = if (reorder) mem.recommendation.ordered(interests, discoveryPicks) else mem.recommendation
        recommendationAutoPages = mem.autoPages

        useSeriesAdapter(posterGrid = LibrarySegmentPolicy.usesPosterGrid(homeLayoutList))
        val rows = if (reorder) {
            recommendationRows(recommendation)
        } else if (mem.layoutList == homeLayoutList) {
            mem.rows
        } else {
            // 布局偏好变了：用条目重建行，并更新快照中的布局标记
            buildHomeRowsForRestore(mem).also { rebuilt ->
                homeFeedMemory[key] = mem.copy(rows = rebuilt, layoutList = homeLayoutList)
            }
        }
        adapter.submit(rows)
        adapter.setLoadingFooter(HomeFeedLoadMoreUi.State.HIDDEN)
        binding.emptyView.visibility = if (rows.isEmpty()) View.VISIBLE else View.GONE
        // 同步写入 LinearLayoutManager 锚点，避免 post() 延迟到下一帧才滚导致顶部 Banner 一闪而过
        binding.seriesList.stopScroll()
        if (rows.isNotEmpty()) {
            val lm = binding.seriesList.layoutManager as? LinearLayoutManager
            lm?.scrollToPositionWithOffset(
                if (reorder) 0 else mem.firstVisiblePosition.coerceIn(0, rows.lastIndex),
                if (reorder) 0 else mem.scrollOffsetPx,
            )
        }
        applyListLoading(ListLoadingPolicy.Indicator.NONE)
        if (homeNav == HomeNav.RANK) renderSubChips()
        if (homeNav == HomeNav.RECOMMEND) resumeRecommendations(mem)
        return true
    }

    private fun buildHomeRowsForRestore(mem: HomeFeedMemory): List<HomeRow> {
        if (mem.nav == HomeNav.RECOMMEND) return recommendationRows(mem.recommendation)
        val cat = categories.firstOrNull { it.id == mem.categoryId }
            ?: when (mem.nav) {
                HomeNav.RANK -> HomeNavPolicy.rankCategories(categories).firstOrNull()
                HomeNav.CATEGORY -> HomeNavPolicy.genreCategories(categories).firstOrNull()
                else -> HomeCategory.recommend()
            }
            ?: HomeCategory.recommend()
        return categoryRows(cat, mem.feedItems)
    }

    private fun categoryRows(cat: HomeCategory, fresh: List<Series>): List<HomeRow> = buildList {
        categoryHeading(cat)?.let { add(it) }
        fresh.forEachIndexed { index, series ->
            add(if (cat.isRank) homeContentRow(series, rank = index + 1) else homeContentRow(series))
        }
    }
    private fun discoveryHeader(title: Int) = HomeRow.Header(
        getString(title),
        actionLabel = getString(R.string.xiaoguo_title),
        onAction = { XiaoguoActivity.open(this) },
    )

    private fun recommendationRows(frame: RecommendationFeed): List<HomeRow> = buildList {
        val banner = if (roundLayout) 0 else frame.bannerCount
        if (banner > 0) add(HomeRow.Banner(frame.lead.take(banner)))
        if (frame.lead.size > banner) {
            if (!shortWatch) add(discoveryHeader(R.string.section_for_you))
            frame.lead.drop(banner).forEach { add(homeContentRow(it)) }
        }
        if (frame.picks.isNotEmpty()) {
            add(discoveryHeader(R.string.recommend_picks))
            frame.picks.forEach { add(homeContentRow(it)) }
        }
        if (frame.tail.isNotEmpty()) {
            add(discoveryHeader(R.string.section_for_you))
            frame.tail.forEach { add(homeContentRow(it)) }
        }
    }

    private fun displayRecommendations(next: RecommendationFeed, append: Boolean, scrollTop: Boolean = false) {
        if (next.size == 0) return
        val previous = recommendation
        recommendation = next
        val page = next.page
        feedItems.clear()
        if (page != null) feedItems.addAll(page.items)
        feedPage = page?.page ?: 0
        feedOffset = page?.nextOffset ?: 0
        feedSession = page?.sessionId.orEmpty()
        feedHasMore = next.canContinue
        binding.emptyView.isVisible = false
        binding.networkPanel.isVisible = false
        retryOnReconnect.value = null
        if (!append || previous.size == 0) {
            adapter.submit(recommendationRows(next))
            if (scrollTop) binding.seriesList.scrollToPosition(0)
        } else if (next.size > previous.size) {
            val added = buildList {
                fun section(title: Int, before: Int, items: List<Series>, heading: Boolean = true) {
                    if (items.size <= before) return
                    if (heading) add(discoveryHeader(title))
                    items.drop(before).forEach { add(homeContentRow(it)) }
                }
                section(R.string.section_for_you, previous.lead.size, next.lead,
                    !shortWatch && previous.lead.size == previous.bannerCount)
                section(R.string.recommend_picks, previous.picks.size, next.picks, previous.picks.isEmpty())
                section(R.string.section_for_you, previous.tail.size, next.tail, previous.tail.isEmpty())
            }
            adapter.appendRows(added)
        }
        hideCenterLoadingIfContentVisible()
        refreshFeedLoadingFooter()
    }

    /** Reuse the videos that came with the category selector. No extra request or cursor. */
    private fun offerDiscoveryPicks() {
        if (mode != Mode.HOME || homeNav != HomeNav.RECOMMEND || lastQuery.isNotBlank()) return
        if (!recommendationStarting && recommendation.size == 0 && !binding.networkPanel.isVisible) return
        val next = recommendation.supplement(interests.order(discoveryPicks))
        if (next === recommendation) return
        displayRecommendations(next, append = true)
        if (!recommendationStarting && next.page == null) showRecommendationRetry()
    }

    private fun showRecommendationRetry() {
        if (recommendation.size == 0) {
            showHomeError()
            return
        }
        feedLoadMoreUi = HomeFeedLoadMoreUi.State.RETRY_HOME
        refreshFeedLoadingFooter()
        if (isNetworkOffline()) retryOnReconnect.value = OfflinePage(listGeneration, homeNav)
    }

    private fun resumeRecommendations(memory: HomeFeedMemory) {
        if (memory.refreshing) {
            // A tab switch cancelled the first request. Restore its visible rows before resuming.
            showHome(forceReload = true)
            return
        }
        offerDiscoveryPicks()
        when (memory.footer) {
            HomeFeedLoadMoreUi.State.RETRY_HOME -> showRecommendationRetry()
            HomeFeedLoadMoreUi.State.FAILED, HomeFeedLoadMoreUi.State.CONTINUE -> {
                feedLoadMoreUi = memory.footer
                refreshFeedLoadingFooter()
            }
            else -> fillRecommendationViewport()
        }
    }

    private suspend fun loadRecommendations(listToken: Int, feedToken: Int) {
        val requestedAt = android.os.SystemClock.elapsedRealtime()
        val forceTop = binding.swipeRefresh.isRefreshing
        fun active() = canMutateHomeFeed(listToken, feedToken) && homeNav == HomeNav.RECOMMEND
        recommendationStarting = true
        val lookup = lifecycleScope.launch {
            val (saved, picks) = withContext(Dispatchers.IO) {
                container.homeFeedCache.read(HomeCategory.ID_RECOMMEND) to container.homeFeedCache.readPicks()
            }
            if (!active() || !recommendationStarting) return@launch
            if (discoveryPicks.isEmpty()) discoveryPicks = picks
            if (recommendation.page == null && saved != null) {
                displayRecommendations(recommendation.replace(saved, discoveryPicks, false, interests), append = false)
            }
            offerDiscoveryPicks()
        }
        val slow = lifecycleScope.launch {
            delay(RecommendationFeed.SLOW_FIRST_MS)
            if (!active() || !recommendationStarting) return@launch
            applyListLoading(ListLoadingPolicy.Indicator.NONE)
            if (recommendation.size == 0) showHomeError(slow = true)
        }
        try {
            if (isNetworkOffline()) throw java.net.UnknownHostException("offline")
            val first = RecommendationFeed.fetchWithin(lifecycleScope, RecommendationFeed.FIRST_TIMEOUT_MS) {
                fetchFeedPage(HomeCategory.recommend(), 1, 0, "")
            }
            if (!active()) return
            if (first.items.isEmpty()) throw java.io.IOException("推荐未返回剧集")
            val preserve = !forceTop && recommendation.size > 0 && homeListScrolledAwayFromTop()
            val next = recommendation.replace(first, discoveryPicks, preserve, interests)
            displayRecommendations(next, append = preserve, scrollTop = forceTop || recommendation.size == 0)
            persistHomeFeedCache(HomeCategory.recommend(), first)
            PlayerDiagLog.i("Recommend first=${first.items.size} picks=${next.picks.size} " +
                "shown=${next.size} elapsedMs=${android.os.SystemClock.elapsedRealtime() - requestedAt}")
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Exception) {
            if (!active()) return
            // A fast offline failure may beat the disk read. Never throw away that snapshot.
            kotlinx.coroutines.withTimeoutOrNull(400L) { lookup.join() }
            if (!active()) return
            offerDiscoveryPicks()
            showRecommendationRetry()
            PlayerDiagLog.w("Recommend firstFailed=${com.hongguo.watch.data.UpstreamTelemetryError.classify(error)} " +
                "shown=${recommendation.size} elapsedMs=${android.os.SystemClock.elapsedRealtime() - requestedAt}")
            return
        } finally {
            lookup.cancel()
            slow.cancel()
            if (active()) recommendationStarting = false
        }
        fillRecommendationViewport()
    }

    /** A single banner cannot generate dy > 0. Check the actual viewport after layout. */
    private fun fillRecommendationViewport() {
        val listToken = listGeneration
        val feedToken = feedGeneration
        binding.seriesList.doOnPreDraw { list ->
            if (!canMutateHomeFeed(listToken, feedToken) || homeNav != HomeNav.RECOMMEND ||
                recommendationStarting || feedLoadingMore || feedLoadMoreUi != HomeFeedLoadMoreUi.State.HIDDEN
            ) return@doOnPreDraw
            val fits = !list.canScrollVertically(1) && !list.canScrollVertically(-1)
            val small = feedItems.size < RecommendationFeed.USEFUL_PAGE
            when {
                !feedHasMore -> if (recommendation.size < RecommendationFeed.USEFUL_PAGE) showRecommendationRetry()
                !fits && (!small || recommendationAutoPages > 0) -> Unit
                recommendationAutoPages >= RecommendationFeed.MAX_AUTOMATIC_PAGES -> {
                    feedLoadMoreUi = HomeFeedLoadMoreUi.State.CONTINUE
                    refreshFeedLoadingFooter()
                }
                else -> {
                    recommendationAutoPages++
                    loadMoreRecommendations()
                }
            }
        }
    }

    private fun loadMoreRecommendations() {
        if (recommendationStarting || feedLoadingMore || !recommendation.canContinue) return
        val listToken = listGeneration
        val feedToken = feedGeneration
        setFeedLoadingMore(true)
        feedJob = lifecycleScope.launch {
            fun active() = isActive && canMutateHomeFeed(listToken, feedToken) && homeNav == HomeNav.RECOMMEND
            try {
                val started = android.os.SystemClock.elapsedRealtime()
                // One advancing duplicate page is common. Skip it once, within the same deadline.
                repeat(2) {
                    val remaining = RecommendationFeed.MORE_TIMEOUT_MS - (android.os.SystemClock.elapsedRealtime() - started)
                    if (remaining <= 0) throw java.net.SocketTimeoutException()
                    val cursor = recommendation.page ?: return@launch
                    val page = RecommendationFeed.fetchWithin(lifecycleScope, remaining) {
                        fetchFeedPage(HomeCategory.recommend(), cursor.page + 1, cursor.nextOffset, cursor.sessionId)
                    }
                    if (!active()) return@launch
                    val before = recommendation.size
                    val next = recommendation.append(page, interests)
                    displayRecommendations(next, append = true)
                    if (next.size > before) {
                        if (next.page != null && next.page.page <= 4) {
                            persistHomeFeedCache(HomeCategory.recommend(), next.page)
                        }
                        setFeedLoadingMore(false)
                        fillRecommendationViewport()
                        return@launch
                    }
                    if (!next.canContinue) {
                        setFeedLoadingMore(false)
                        if (next.size < RecommendationFeed.USEFUL_PAGE) showRecommendationRetry()
                        return@launch
                    }
                }
                showFeedLoadMoreFailed()
                PlayerDiagLog.w("Recommend duplicate page=$feedPage shown=${recommendation.size}")
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                if (active()) {
                    showFeedLoadMoreFailed()
                    PlayerDiagLog.w("Recommend moreFailed=${com.hongguo.watch.data.UpstreamTelemetryError.classify(error)} " +
                        "page=$feedPage shown=${recommendation.size}")
                }
            }
        }
    }

    private suspend fun loadSelectedCategory(listToken: Int = listGeneration) {
        if (mode != Mode.HOME || listToken != listGeneration) return
        if (homeNav == HomeNav.SEARCH) return
        val cat = categories.firstOrNull { it.id == selectedCategoryId }
            ?: when (homeNav) {
                HomeNav.RANK -> HomeNavPolicy.rankCategories(categories).firstOrNull()
                HomeNav.CATEGORY -> HomeNavPolicy.genreCategories(categories).firstOrNull()
                else -> HomeCategory.recommend()
            }
            ?: HomeCategory.recommend()
        selectedCategoryId = cat.id
        highlightCategoryChips()
        scrollSelectedChipIntoView()
        if (cat.isRecommend && homeNav == HomeNav.RECOMMEND) {
            loadRecommendations(listToken, feedGeneration)
            return
        }
        resetFeedState()
        val feedToken = feedGeneration
        val requestedRank = rankQuery
        // 缓存作占位；网络在内存里凑满首屏后整块替换——禁止逐页 append「几个几个出来」。
        setFeedLoadingMore(true)
        try {
            val batch = coroutineScope {
                val network = async {
                    runCatching {
                        fetchFeedPage(cat, page = 1, offset = 0, sessionId = "", selection = requestedRank)
                    }
                }
                paintHomeFeedCacheIfNeeded(cat, listToken, feedToken)
                // 缓存已上屏：底部给出「正在加载…」，避免干等无提示
                refreshFeedLoadingFooter()
                if (!canMutateHomeFeed(listToken, feedToken)) {
                    network.cancel()
                    return@coroutineScope null
                }
                val first = network.await().getOrElse { throw it }
                if (!canMutateHomeFeed(listToken, feedToken)) return@coroutineScope null
                // A single rank response generally fills a watch. Don't wait for a second
                // large selector payload on the critical path unless the page is tiny.
                val target = if (cat.isRank) 5 else FeedPagingPolicy.FIRST_SCREEN_TARGET
                FeedPagingPolicy.accumulateForFirstPaint(first, targetItems = target) { previous ->
                    fetchFeedPage(
                        cat,
                        page = previous.page + 1,
                        offset = previous.nextOffset,
                        sessionId = previous.sessionId,
                        selection = previous.rankPage?.query ?: requestedRank,
                        version = previous.rankPage?.version.orEmpty(),
                    )
                }
            }
            if (batch == null || !canMutateHomeFeed(listToken, feedToken)) {
                if (feedToken == feedGeneration) setFeedLoadingMore(false)
                return
            }
            val hadVisible = adapter.contentItemCount() > 0
            val forceScrollTop = binding.swipeRefresh.isRefreshing
            val scrolled = !forceScrollTop && homeListScrolledAwayFromTop()
            // 缓存已出画且用户已往下滚：禁止迟到整块替换 + scrollToPosition(0)（体感约数秒后跳顶重刷）
            if (HomeFeedRetainPolicy.shouldApplyLateNetworkReplace(hadVisible, scrolled)) {
                applyFeedPage(
                    cat,
                    batch,
                    append = false,
                    resetScroll = HomeFeedRetainPolicy.shouldResetScrollOnReplace(
                        hadVisibleContent = hadVisible,
                        forceScrollTop = forceScrollTop,
                    ),
                )
            }
            persistHomeFeedCache(cat, batch)
        } catch (e: RankUnavailable) {
            if (!canMutateHomeFeed(listToken, feedToken)) return
            if (adapter.contentItemCount() == 0) {
                binding.emptyView.text = e.message
                binding.emptyView.isVisible = true
            } else {
                Toast.makeText(this, e.message, Toast.LENGTH_SHORT).show()
            }
        } finally {
            if (feedToken == feedGeneration) setFeedLoadingMore(false)
        }
    }

    /** 首页列表是否已滚离顶部（含 Banner 下一行）。 */
    private fun homeListScrolledAwayFromTop(): Boolean {
        val lm = binding.seriesList.layoutManager as? LinearLayoutManager ?: return false
        val first = lm.findFirstVisibleItemPosition()
        if (first > 0) return true
        if (first < 0) return false
        val child = lm.findViewByPosition(0) ?: return false
        return child.top < -binding.seriesList.paddingTop
    }

    /** 空列表时同步读出上次首页内容并立刻提交；失败忽略。 */
    private suspend fun paintHomeFeedCacheIfNeeded(
        cat: HomeCategory,
        listToken: Int,
        feedToken: Int,
    ) {
        if (adapter.itemCount > 0) return
        if (homeNav == HomeNav.CATEGORY && activeCategoryExtraFilters(cat.id).isNotEmpty()) return
        if (cat.isRank && rankQuery != RankQuery()) return
        val cached = withContext(Dispatchers.IO) {
            container.homeFeedCache.read(cat.id)
        } ?: return
        if (!canMutateHomeFeed(listToken, feedToken)) return
        applyFeedPage(cat, cached, append = false)
    }

    private fun persistHomeFeedCache(cat: HomeCategory, page: com.hongguo.watch.data.model.CatalogPage) {
        if (page.items.isEmpty()) return
        if (cat.isRank && page.rankPage?.query != RankQuery()) return
        if (homeNav == HomeNav.CATEGORY && activeCategoryExtraFilters(cat.id).isNotEmpty()) return
        lifecycleScope.launch(Dispatchers.IO) {
            container.homeFeedCache.write(cat.id, page)
        }
    }

    private fun canMutateHomeFeed(listToken: Int, feedToken: Int): Boolean {
        return mode == Mode.HOME &&
            homeNav != HomeNav.SEARCH &&
            homeNav != HomeNav.AUDIO &&
            listToken == listGeneration &&
            feedToken == feedGeneration
    }

    private suspend fun fetchFeedPage(
        cat: HomeCategory,
        page: Int,
        offset: Int,
        sessionId: String,
        selection: RankQuery = rankQuery,
        version: String = rankVersion,
    ) = when {
        cat.isRecommend -> repo.recommend(page = page, offset = offset, sessionId = sessionId)
        cat.isRank -> repo.rank(
            query = selection,
            rankVersion = version,
            page = page,
            offset = offset,
            sessionId = sessionId,
        )
        else -> {
            val extra = activeCategoryExtraFilters(cat.id)
            val merged = CategoryFilterPolicy.mergeFilters(cat.filters, extra)
            val reqScene = CategoryFilterPolicy.reqSceneFor(merged)
            val needSelector = offset == 0 && !categorySelectorCache.containsKey(reqScene)
            repo.category(
                filters = merged,
                withSelector = needSelector,
                offset = offset,
                sessionId = sessionId,
            ).also { result ->
                if (result.selectorGroups.isNotEmpty()) {
                    categorySelectorCache[reqScene] = result.selectorGroups
                }
            }
        }
    }

    private fun applyFeedPage(
        cat: HomeCategory,
        page: com.hongguo.watch.data.model.CatalogPage,
        append: Boolean,
        resetScroll: Boolean = true,
    ) {
        if (mode != Mode.HOME || homeNav == HomeNav.SEARCH) return
        // Recommendations own their cursor and layout, including cached and supplemental rows.
        if (homeNav == HomeNav.RECOMMEND || cat.isRecommend) return
        if (homeNav == HomeNav.RANK && !cat.isRank) return
        if (homeNav == HomeNav.CATEGORY && (cat.isRecommend || cat.isRank)) return
        if (cat.isRank) page.rankPage?.let { state ->
            rankVersion = state.version
            if (!append) {
                rankQuery = state.query
                // A guest may receive 29 or 32 combinations. Only show combinations
                // actually supplied for this session once the catalog has arrived.
                state.catalog?.let { rankCatalog = it }
                renderSubChips()
            }
        }
        val seen = if (append) feedItems.mapTo(HashSet()) { it.id } else HashSet()
        val fresh = page.items.filter { seen.add(it.id) }
        if (append) {
            val advanced = page.nextOffset > feedOffset
            feedOffset = page.nextOffset.coerceAtLeast(feedOffset)
            feedSession = page.sessionId.ifBlank { feedSession }
            feedPage = page.page
            if (fresh.isEmpty()) {
                feedHasMore = page.hasMore && advanced
                return
            }
            val startRank = feedRankBase + feedItems.size
            feedItems += fresh
            feedHasMore = page.hasMore && advanced
            binding.emptyView.visibility = View.GONE
            val rows = if (cat.isRank) {
                fresh.mapIndexed { index, series ->
                    homeContentRow(series, rank = startRank + index + 1)
                }
            } else {
                fresh.map { homeContentRow(it) }
            }
            adapter.appendRows(rows)
            hideCenterLoadingIfContentVisible()
        } else {
            feedItems.clear()
            feedItems += fresh
            feedOffset = page.nextOffset
            feedSession = page.sessionId
            feedPage = page.page
            feedHasMore = page.hasMore
            feedRankBase = 0
            adapter.submit(categoryRows(cat, fresh))
            if (resetScroll) {
                binding.seriesList.scrollToPosition(0)
            }
            val empty = fresh.isEmpty()
            binding.emptyView.visibility = if (empty) View.VISIBLE else View.GONE
            binding.emptyView.text = when {
                !empty -> ""
                cat.isRank -> getString(R.string.empty_rank)
                else -> getString(R.string.empty_category)
            }
            if (!empty) hideCenterLoadingIfContentVisible()
        }
    }

    /**
     * 首页内容行：跟库同一偏好。
     * 列表 → [HomeRow.Item]（左侧序号）；三列 → [HomeRow.Poster]（封面名次角标）。
     */
    private fun homeContentRow(
        series: com.hongguo.watch.data.model.Series,
        rank: Int? = null,
    ): HomeRow {
        val metric = series.rankMetric.takeIf { rank != null && it.isNotBlank() }
        if (homeLayoutList) {
            val label = metric?.let {
                when {
                    series.rankReservation != null -> "$it · 预告"
                    series.ratingText.isNotBlank() && !it.endsWith("分") -> it + " · " + series.ratingText + "分"
                    else -> it
                }
            }
            return HomeRow.Item(series, rank = rank, roundFeed = roundLayout, metaLabel = label)
        }
        return HomeRow.Poster(
            series = series,
            totalEpisodes = series.episodeCount.takeIf { it > 0 },
            rank = rank?.takeIf { it > 0 },
            metaLabel = metric,
        )
    }

    private fun maybeLoadMoreFeed() {
        if (mode != Mode.HOME || homeNav == HomeNav.SEARCH || homeNav == HomeNav.AUDIO || lastQuery.isNotBlank()) return
        if (!HomeFeedLoadMoreUi.allowAutoPrefetch(feedLoadMoreUi, feedHasMore, feedLoadingMore)) {
            return
        }
        val lm = binding.seriesList.layoutManager as? LinearLayoutManager ?: return
        val last = lm.findLastVisibleItemPosition()
        if (!FeedPagingPolicy.shouldPrefetch(last, adapter.contentItemCount())) return
        loadMoreFeed()
    }

    private fun loadMoreFeed() {
        if (mode != Mode.HOME || homeNav == HomeNav.SEARCH || !feedHasMore || feedLoadingMore) return
        if (homeNav == HomeNav.RECOMMEND) {
            if (!recommendationStarting) loadMoreRecommendations()
            return
        }
        val resolvedId = HomeNavPolicy.resolveSelectedCategoryId(homeNav, selectedCategoryId, categories)
        selectedCategoryId = resolvedId
        val cat = categories.firstOrNull { it.id == resolvedId } ?: return
        setFeedLoadingMore(true)
        val listToken = listGeneration
        val feedToken = feedGeneration
        val nextPage = feedPage + 1
        val offset = feedOffset
        val session = feedSession
        feedJob?.cancel()
        feedJob = lifecycleScope.launch {
            // OkHttp 阻塞 execute 不响应 withTimeout；独立 watchdog 到点切失败 UI
            var settled = false
            val watchdog = launch {
                delay(HomeFeedLoadMoreUi.HARD_TIMEOUT_MS)
                if (!settled && canMutateHomeFeed(listToken, feedToken) && feedLoadingMore) {
                    showFeedLoadMoreFailed()
                }
            }
            try {
                val page = fetchFeedPage(cat, page = nextPage, offset = offset, sessionId = session)
                settled = true
                watchdog.cancel()
                if (!canMutateHomeFeed(listToken, feedToken)) return@launch
                // 迟到成功：即使已显示失败页脚，仍可追加并收起
                applyFeedPage(cat, page, append = true)
                setFeedLoadingMore(false)
            } catch (e: CancellationException) {
                settled = true
                watchdog.cancel()
                throw e
            } catch (_: Exception) {
                // 保留 hasMore；页脚失败可点重试——禁止静默卡死
                settled = true
                watchdog.cancel()
                if (canMutateHomeFeed(listToken, feedToken)) {
                    showFeedLoadMoreFailed()
                }
            }
        }
    }

    private fun categoryHeading(category: HomeCategory): HomeRow.Header? {
        if (category.isRank) {
            if (shortWatch || compactWatchChrome) return null
            val board = rankCatalog.board(rankQuery) ?: return null
            return HomeRow.Header(
                title = board.label,
                subtitle = board.description,
            )
        }
        val extra = activeCategoryExtraFilters(category.id)
        val activeCount = CategoryFilterPolicy.activeCount(extra)
        val reqScene = CategoryFilterPolicy.reqSceneFor(category.filters)
        val isComicOrAi = reqScene == CategoryFilterPolicy.SCENE_COMIC ||
            reqScene == CategoryFilterPolicy.SCENE_AI
        if (rectangularWatch && !isComicOrAi && activeCount == 0 &&
            visibleChipCategories.any { it.id == category.id }
        ) {
            return null
        }
        val groups = categorySelectorCache[reqScene].orEmpty()
        val summary = CategoryFilterPolicy.summaryLabel(extra, groups)
        val subtitle = when {
            summary.isNotBlank() -> summary
            reqScene == CategoryFilterPolicy.SCENE_COMIC -> getString(R.string.category_comic_filter_hint)
            reqScene == CategoryFilterPolicy.SCENE_AI -> getString(R.string.category_ai_filter_hint)
            else -> ""
        }
        val filterAction = if (activeCount > 0) {
            getString(R.string.category_filter_chip_count, activeCount)
        } else {
            getString(R.string.category_filter_chip)
        }
        return HomeRow.Header(
            title = category.label,
            subtitle = subtitle,
            actionLabel = filterAction,
            onAction = { openCategoryFilterSheet(category) },
        )
    }

    private fun openCategoryFilterSheet(category: HomeCategory) {
        if (mode != Mode.HOME || homeNav != HomeNav.CATEGORY) return
        val reqScene = CategoryFilterPolicy.reqSceneFor(category.filters)
        val cached = categorySelectorCache[reqScene]
        if (!cached.isNullOrEmpty()) {
            showCategoryFilterDialog(category, cached)
            return
        }
        Toast.makeText(this, R.string.category_filter_loading, Toast.LENGTH_SHORT).show()
        lifecycleScope.launch {
            val loaded = runCatching {
                repo.category(
                    filters = category.filters,
                    withSelector = true,
                    offset = 0,
                    sessionId = "",
                ).selectorGroups
            }.getOrDefault(emptyList())
            if (isFinishing || isDestroyed || mode != Mode.HOME || homeNav != HomeNav.CATEGORY) {
                return@launch
            }
            if (loaded.isEmpty()) {
                Toast.makeText(
                    this@MainActivity,
                    R.string.category_filter_unavailable,
                    Toast.LENGTH_SHORT,
                ).show()
                return@launch
            }
            categorySelectorCache[reqScene] = loaded
            showCategoryFilterDialog(category, loaded)
        }
    }

    private fun showCategoryFilterDialog(
        category: HomeCategory,
        allGroups: List<CategorySelectorGroup>,
    ) {
        val visible = CategoryFilterPolicy.visibleGroupsForSheet(category.filters, allGroups)
        if (visible.isEmpty()) {
            Toast.makeText(this, R.string.category_filter_unavailable, Toast.LENGTH_SHORT).show()
            return
        }
        val currentExtra = CategoryFilterPolicy.sanitizeExtraFilters(
            category.filters,
            activeCategoryExtraFilters(category.id),
            allGroups,
        )
        CategoryFilterSheet.show(
            context = this,
            title = getString(R.string.category_filter_title_named, category.label),
            groups = visible,
            initial = currentExtra,
        ) { chosen ->
            val sanitized = CategoryFilterPolicy.sanitizeExtraFilters(
                category.filters,
                chosen,
                allGroups,
            )
            if (sanitized == currentExtra) return@show
            captureHomeFeedMemory()
            if (sanitized.isEmpty()) {
                categoryExtraFilters.remove(category.id)
            } else {
                categoryExtraFilters[category.id] = sanitized
            }
            updateCategoryFilterChipAppearance()
            currentFeedMemoryKey(HomeNav.CATEGORY, category.id)?.let { homeFeedMemory.remove(it) }
            binding.emptyView.visibility = View.GONE
            applyListLoading(ListLoadingPolicy.Indicator.CENTER)
            val token = beginListLoad(clearAdapter = true)
            listJob = lifecycleScope.launch {
                try {
                    if (token != listGeneration || mode != Mode.HOME) return@launch
                    loadSelectedCategory(token)
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    if (token != listGeneration || mode != Mode.HOME) return@launch
                    showHomeError()
                } finally {
                    if (token == listGeneration) {
                        applyListLoading(ListLoadingPolicy.Indicator.NONE)
                    }
                }
            }
        }
    }

    private fun selectRank(query: RankQuery) {
        if (mode != Mode.HOME || homeNav != HomeNav.RANK || query == rankQuery) return
        captureHomeFeedMemory()
        rankQuery = query
        rankVersion = ""
        renderSubChips()
        reloadCategory()
    }

    private fun selectCategory(category: HomeCategory) {
        if (mode != Mode.HOME || homeNav == HomeNav.SEARCH) return
        if (selectedCategoryId == category.id && lastQuery.isBlank()) {
            if (rectangularWatch) scrollSelectedChipIntoView()
            return
        }
        captureHomeFeedMemory()
        selectedCategoryId = category.id
        reloadCategory()
    }

    private fun reloadCategory() {
        binding.networkPanel.isVisible = false
        lastQuery = ""
        binding.searchInput.setText("")
        highlightCategoryChips()
        scrollSelectedChipIntoView()
        binding.emptyView.visibility = View.GONE
        // 换芯片：优先恢复该分类快照；没有再整页拉
        if (restoreHomeFeedMemoryIfPresent(forceReload = false)) {
            applyListLoading(ListLoadingPolicy.Indicator.NONE)
            return
        }
        applyListLoading(ListLoadingPolicy.Indicator.CENTER)
        val token = beginListLoad(clearAdapter = true)
        listJob = lifecycleScope.launch {
            try {
                if (token != listGeneration || mode != Mode.HOME) return@launch
                loadSelectedCategory(token)
            } catch (e: Exception) {
                if (token != listGeneration || mode != Mode.HOME) return@launch
                showHomeError()
            } finally {
                if (token == listGeneration) {
                    applyListLoading(ListLoadingPolicy.Indicator.NONE)
                }
            }
        }
    }

    private fun renderSubChips() {
        visibleChipCategories = HomeNavPolicy.chipsFor(homeNav, categories)
        binding.categoryRow.removeAllViews()
        categoryFilterChipView = null
        if (homeNav == HomeNav.RANK) {
            visibleChipCategories = emptyList()
            categoryChipViews = emptyList()
            binding.categoryScroll.isVisible = true
            rankMenu.bind(binding.categoryScroll, binding.categoryRow, rankCatalog, rankQuery, compactWatchChrome)
            return
        }
        if (visibleChipCategories.isEmpty()) {
            categoryChipViews = emptyList()
            binding.categoryScroll.visibility = View.GONE
            return
        }
        binding.categoryScroll.visibility = View.VISIBLE
        val compact = compactWatchChrome
        val round = WatchUi.useRoundLayout(this)
        val endPad = if (round) WatchUi.dp(this, 10f) else WatchUi.dp(this, 2f)
        binding.categoryScroll.setPadding(endPad, 0, endPad, 0)
        val padH = WatchUi.dp(this, if (compact) 7f else 8f)
        val padV = WatchUi.dp(this, 2f)
        val gap = WatchUi.dp(this, if (compact) 4f else 5f)
        val textSp = if (compact) 10f else 10.5f
        val chipMinH = WatchUi.dp(this, if (compact) 22f else 24f)
        val selectedColor = ContextCompat.getColor(this, R.color.accent)
        val idleColor = ContextCompat.getColor(this, R.color.text_secondary)
        if (homeNav == HomeNav.CATEGORY) {
            categoryFilterChipView = TextView(this).apply {
                setTextSize(TypedValue.COMPLEX_UNIT_SP, textSp)
                setPadding(padH, padV, padH, padV)
                background = ContextCompat.getDrawable(this@MainActivity, R.drawable.bg_home_sub_chip)
                minHeight = chipMinH
                gravity = android.view.Gravity.CENTER
                includeFontPadding = false
                setOnClickListener {
                    val cat = categories.firstOrNull { it.id == selectedCategoryId }
                        ?: visibleChipCategories.firstOrNull()
                        ?: return@setOnClickListener
                    openCategoryFilterSheet(cat)
                }
                val lp = android.widget.LinearLayout.LayoutParams(
                    android.widget.LinearLayout.LayoutParams.WRAP_CONTENT,
                    android.widget.LinearLayout.LayoutParams.WRAP_CONTENT,
                )
                lp.marginEnd = gap
                binding.categoryRow.addView(this, lp)
            }
            updateCategoryFilterChipAppearance()
        }
        categoryChipViews = visibleChipCategories.map { cat ->
            val selected = cat.id == selectedCategoryId
            TextView(this).apply {
                text = cat.label
                setTextSize(TypedValue.COMPLEX_UNIT_SP, textSp)
                setPadding(padH, padV, padH, padV)
                setTextColor(if (selected) selectedColor else idleColor)
                paint.isFakeBoldText = selected
                background = ContextCompat.getDrawable(this@MainActivity, R.drawable.bg_home_sub_chip)
                isSelected = selected
                minHeight = chipMinH
                gravity = android.view.Gravity.CENTER
                includeFontPadding = false
                setOnClickListener { selectCategory(cat) }
                val lp = android.widget.LinearLayout.LayoutParams(
                    android.widget.LinearLayout.LayoutParams.WRAP_CONTENT,
                    android.widget.LinearLayout.LayoutParams.WRAP_CONTENT,
                )
                lp.marginEnd = gap
                binding.categoryRow.addView(this, lp)
            }
        }
        binding.categoryScroll.post { scrollSelectedChipIntoView() }
    }

    private fun updateCategoryFilterChipAppearance() {
        val chip = categoryFilterChipView ?: return
        val count = CategoryFilterPolicy.activeCount(activeCategoryExtraFilters(selectedCategoryId))
        chip.text = if (count > 0) {
            getString(R.string.category_filter_chip_count, count)
        } else {
            getString(R.string.category_filter_chip)
        }
        val active = count > 0
        chip.isSelected = active
        chip.setTextColor(
            ContextCompat.getColor(
                this,
                if (active) R.color.accent else R.color.text_primary,
            ),
        )
        chip.paint.isFakeBoldText = active
    }

    private fun highlightCategoryChips() {
        val selectedColor = ContextCompat.getColor(this, R.color.accent)
        val idleColor = ContextCompat.getColor(this, R.color.text_secondary)
        categoryChipViews.forEachIndexed { index, view ->
            val cat = visibleChipCategories.getOrNull(index) ?: return@forEachIndexed
            val selected = cat.id == selectedCategoryId
            view.isSelected = selected
            view.setTextColor(if (selected) selectedColor else idleColor)
            view.paint.isFakeBoldText = selected
        }
        updateCategoryFilterChipAppearance()
    }

    private fun scrollSelectedChipIntoView() {
        val index = visibleChipCategories.indexOfFirst { it.id == selectedCategoryId }
        if (index < 0) return
        val child = categoryChipViews.getOrNull(index) ?: return
        binding.categoryScroll.post {
            val scroll = binding.categoryScroll
            if (child.parent !== binding.categoryRow || child !== categoryChipViews.getOrNull(index)) return@post
            if (rectangularWatch) {
                val center = scroll.paddingLeft + child.left + child.width / 2
                scroll.smoothScrollTo((center - scroll.width / 2).coerceAtLeast(0), 0)
                return@post
            }
            val left = child.left - scroll.paddingLeft
            val right = child.right + scroll.paddingRight
            val visibleLeft = scroll.scrollX
            val visibleRight = visibleLeft + scroll.width
            when {
                left < visibleLeft -> scroll.smoothScrollTo(left, 0)
                right > visibleRight -> scroll.smoothScrollTo(right - scroll.width, 0)
            }
        }
    }

    private fun syncSearchChrome() {
        binding.searchInput.setHint(
            when {
                aiSearchMode -> R.string.ai_search_hint
                searchChipId == SEARCH_CHIP_AUDIO -> R.string.audio_search_hint
                searchChipId == SEARCH_CHIP_NOVEL -> R.string.novel_search_hint
                else -> R.string.search_hint
            },
        )
        binding.searchButton.setText(
            if (aiSearchMode) R.string.ai_search_button else R.string.search,
        )
        val padH = WatchUi.dp(this, if (compactWatchChrome) 7f else 9f)
        binding.searchButton.setPadding(
            padH,
            binding.searchButton.paddingTop,
            padH,
            binding.searchButton.paddingBottom,
        )
    }

    private fun openBookshelf() {
        startActivity(Intent(this, BookshelfActivity::class.java))
    }

    private fun renderAudioChips() {
        val chips = listOf(
            AUDIO_CHIP_RECOMMEND to getString(R.string.audio_chip_recommend),
            AUDIO_CHIP_LOCAL_BOOKS to getString(R.string.reader_title),
            AUDIO_CHIP_RECENT to getString(R.string.audio_chip_recent),
            AUDIO_CHIP_OFFLINE to getString(R.string.audio_chip_offline),
            AUDIO_CHIP_SUSPENSE to getString(R.string.audio_chip_suspense),
            AUDIO_CHIP_FANTASY to getString(R.string.audio_chip_fantasy),
            AUDIO_CHIP_REBIRTH to getString(R.string.audio_chip_rebirth),
            AUDIO_CHIP_URBAN to getString(R.string.audio_chip_urban),
            AUDIO_CHIP_CROSSTALK to getString(R.string.audio_chip_crosstalk),
        )
        binding.categoryRow.removeAllViews()
        categoryFilterChipView = null
        binding.categoryScroll.visibility = View.VISIBLE
        val compact = compactWatchChrome
        val round = WatchUi.useRoundLayout(this)
        val endPad = if (round) WatchUi.dp(this, 10f) else WatchUi.dp(this, 2f)
        binding.categoryScroll.setPadding(endPad, 0, endPad, 0)
        val padH = WatchUi.dp(this, if (compact) 7f else 8f)
        val padV = WatchUi.dp(this, 2f)
        val gap = WatchUi.dp(this, if (compact) 4f else 5f)
        val textSp = if (compact) 10f else 10.5f
        val chipMinH = WatchUi.dp(this, if (compact) 22f else 24f)
        val selectedColor = ContextCompat.getColor(this, R.color.accent)
        val idleColor = ContextCompat.getColor(this, R.color.text_secondary)
        chips.forEach { (id, label) ->
            val selected = id == audioChipId
            TextView(this).apply {
                text = label
                setTextSize(TypedValue.COMPLEX_UNIT_SP, textSp)
                setPadding(padH, padV, padH, padV)
                setTextColor(if (selected) selectedColor else idleColor)
                paint.isFakeBoldText = selected
                background = ContextCompat.getDrawable(this@MainActivity, R.drawable.bg_home_sub_chip)
                isSelected = selected
                minHeight = chipMinH
                gravity = android.view.Gravity.CENTER
                includeFontPadding = false
                setOnClickListener {
                    if (id == AUDIO_CHIP_LOCAL_BOOKS) {
                        openBookshelf()
                        return@setOnClickListener
                    }
                    if (audioChipId == id) return@setOnClickListener
                    audioChipId = id
                    renderAudioChips()
                    loadAudiobookTab()
                }
                val lp = android.widget.LinearLayout.LayoutParams(
                    android.widget.LinearLayout.LayoutParams.WRAP_CONTENT,
                    android.widget.LinearLayout.LayoutParams.WRAP_CONTENT,
                )
                lp.marginEnd = gap
                binding.categoryRow.addView(this, lp)
            }
        }
        categoryChipViews = emptyList()
        visibleChipCategories = emptyList()
    }

    private fun openAudiobook(book: Audiobook) {
        AudiobookDetailActivity.open(this, book)
    }

    /** 听书频道按全局列表/海报偏好布局；海报模式复用同一行回调。 */
    private fun audioRowsForLayout(rows: List<HomeRow>, poster: Boolean): List<HomeRow> =
        if (!poster) {
            rows
        } else {
            rows.map { row -> if (row is HomeRow.AudiobookRow) HomeRow.AudiobookPoster(row) else row }
        }

    /** 小说搜索/发现同样跟随全局列表/海报偏好。 */
    private fun novelRowsForLayout(rows: List<HomeRow>, poster: Boolean): List<HomeRow> =
        if (!poster) {
            rows
        } else {
            rows.map { row -> if (row is HomeRow.NovelRow) HomeRow.NovelPoster(row) else row }
        }

    private fun loadAudiobookTab(fromSwipe: Boolean = false) {
        mode = Mode.HOME
        homeNav = HomeNav.AUDIO
        highlightBottomTabs(home = true)
        highlightHomeNav()
        applyHomeChrome()
        binding.emptyView.visibility = View.GONE
        adapter.showResumeHint = false
        val localOnly = audioChipId == AUDIO_CHIP_RECENT || audioChipId == AUDIO_CHIP_OFFLINE
        val audioPoster = !preferListMode
        // 模式切换时先把当前听书行原地换成对应类型，避免旧行在网格里整行占位。
        val previous = adapter.snapshotRows()
        if (previous.any { it is HomeRow.AudiobookRow || it is HomeRow.AudiobookPoster }) {
            adapter.submit(audioRowsForLayout(previous, audioPoster))
        }
        val cachedBooks = if (!fromSwipe && !localOnly) audioChipCache[audioChipId] else null
        if (cachedBooks != null) {
            beginListLoad(clearAdapter = false)
            val rows = mutableListOf<HomeRow>()
            cachedBooks.forEach { book ->
                rows += HomeRow.AudiobookRow(
                    book = book,
                    badgeText = if (book.isHumanNarrated) getString(R.string.audio_badge_human) else getString(R.string.audio_badge_ai),
                    onTap = { openAudiobook(it) },
                )
            }
            useSeriesAdapter(posterGrid = audioPoster)
            adapter.submit(audioRowsForLayout(rows, audioPoster))
            binding.emptyView.visibility = if (cachedBooks.isEmpty()) View.VISIBLE else View.GONE
            binding.emptyView.setText(R.string.audio_empty_list)
            applyListLoading(ListLoadingPolicy.Indicator.NONE)
            return
        }
        applyListLoading(
            if (localOnly && !fromSwipe) {
                ListLoadingPolicy.Indicator.NONE
            } else {
                ListLoadingPolicy.choose(
                    swipeRefreshing = fromSwipe || binding.swipeRefresh.isRefreshing,
                    clearingList = !fromSwipe,
                    hasVisibleContent = fromSwipe && adapter.itemCount > 0,
                )
            },
        )
        val token = beginListLoad(clearAdapter = !fromSwipe && !localOnly)
        listJob = lifecycleScope.launch {
            try {
                useSeriesAdapter(posterGrid = audioPoster)
                if (token != listGeneration || mode != Mode.HOME || homeNav != HomeNav.AUDIO) {
                    return@launch
                }
                val rows = mutableListOf<HomeRow>()
                when (audioChipId) {
                    AUDIO_CHIP_RECENT -> {
                        val entries = withContext(Dispatchers.IO) { container.audiobookHistory.list() }
                        if (token != listGeneration || mode != Mode.HOME || homeNav != HomeNav.AUDIO) {
                            return@launch
                        }
                        entries.forEach { entry ->
                            val badge = if (entry.book.isHumanNarrated) {
                                getString(R.string.audio_badge_human)
                            } else {
                                getString(R.string.audio_badge_ai)
                            }
                            val timeMin = (entry.positionMs / 60_000L).toInt()
                            val timeSec = ((entry.positionMs % 60_000L) / 1000L).toInt()
                            val posStr = if (entry.positionMs > 0L) {
                                String.format(java.util.Locale.US, " · %02d:%02d", timeMin, timeSec)
                            } else {
                                ""
                            }
                            val deleteRecent: (Audiobook) -> Unit = { target ->
                                WatchPanel(this@MainActivity, getText(R.string.audiobook_delete_history_title)).apply {
                                    message(target.title)
                                    actions(getText(R.string.library_delete)) {
                                        lifecycleScope.launch(Dispatchers.IO) {
                                            container.audiobookHistory.remove(target.id)
                                        }
                                        dismiss()
                                        loadAudiobookTab()
                                    }
                                    show()
                                }
                            }
                            rows += HomeRow.AudiobookRow(
                                book = entry.book,
                                badgeText = badge,
                                metaOverride = "第${entry.chapterIndex}章$posStr · ${entry.chapterTitle}",
                                onTap = { openAudiobook(it) },
                                onLongPress = { target ->
                                    deleteRecent(target)
                                    true
                                },
                                swipeDeleteLabel = R.string.audiobook_delete_history_title,
                                onSwipeDelete = deleteRecent,
                            )
                        }
                        adapter.submit(audioRowsForLayout(rows, audioPoster))
                        binding.emptyView.visibility = if (entries.isEmpty()) View.VISIBLE else View.GONE
                        binding.emptyView.setText(R.string.audio_empty_recent)
                    }
                    AUDIO_CHIP_OFFLINE -> {
                        val groups = withContext(Dispatchers.IO) { container.audiobookCache.listGroups() }
                        if (token != listGeneration || mode != Mode.HOME || homeNav != HomeNav.AUDIO) {
                            return@launch
                        }
                        groups.forEach { group ->
                            val sizeMb = String.format(java.util.Locale.US, "%.1fMB", group.totalBytes / (1024.0 * 1024.0))
                            val deleteOffline: (Audiobook) -> Unit = { target ->
                                WatchPanel(this@MainActivity, getText(R.string.audiobook_delete_offline_title)).apply {
                                    message(target.title)
                                    actions(getText(R.string.library_delete)) {
                                        lifecycleScope.launch(Dispatchers.IO) {
                                            container.bookDownloads.removeBook(target.id, true)
                                            container.audiobookCache.removeBook(target.id)
                                        }
                                        dismiss()
                                        loadAudiobookTab()
                                    }
                                    show()
                                }
                            }
                            rows += HomeRow.AudiobookRow(
                                book = group.book,
                                badgeText = getString(R.string.audio_badge_offline),
                                metaOverride = "已缓存 ${group.distinctCount} 章 · $sizeMb",
                                onTap = { AudiobookDetailActivity.open(this@MainActivity, it, offline = true) },
                                onLongPress = { target ->
                                    deleteOffline(target)
                                    true
                                },
                                swipeDeleteLabel = R.string.audiobook_delete_offline_title,
                                onSwipeDelete = deleteOffline,
                            )
                        }
                        adapter.submit(audioRowsForLayout(rows, audioPoster))
                        binding.emptyView.visibility = if (groups.isEmpty()) View.VISIBLE else View.GONE
                        binding.emptyView.setText(R.string.audio_empty_offline)
                    }
                    AUDIO_CHIP_RECOMMEND -> {
                        val page = repo.audiobookFeed(offset = 0, sessionId = "")
                        if (token != listGeneration || mode != Mode.HOME || homeNav != HomeNav.AUDIO) {
                            return@launch
                        }
                        if (page.items.isNotEmpty()) audioChipCache[AUDIO_CHIP_RECOMMEND] = page.items
                        page.items.forEach { book ->
                            rows += HomeRow.AudiobookRow(
                                book = book,
                                badgeText = if (book.isHumanNarrated) getString(R.string.audio_badge_human) else getString(R.string.audio_badge_ai),
                                onTap = { openAudiobook(it) },
                            )
                        }
                        adapter.submit(audioRowsForLayout(rows, audioPoster))
                        binding.emptyView.visibility = if (page.items.isEmpty()) View.VISIBLE else View.GONE
                        binding.emptyView.setText(R.string.audio_empty_list)
                    }
                    else -> {
                        val keyword = when (audioChipId) {
                            AUDIO_CHIP_SUSPENSE -> "悬疑"
                            AUDIO_CHIP_FANTASY -> "玄幻"
                            AUDIO_CHIP_REBIRTH -> "重生"
                            AUDIO_CHIP_URBAN -> "都市"
                            AUDIO_CHIP_CROSSTALK -> "相声"
                            else -> "有声"
                        }
                        val page = repo.searchAudiobooks(keyword, page = 1)
                        if (token != listGeneration || mode != Mode.HOME || homeNav != HomeNav.AUDIO) {
                            return@launch
                        }
                        if (page.items.isNotEmpty()) audioChipCache[audioChipId] = page.items
                        page.items.forEach { book ->
                            rows += HomeRow.AudiobookRow(
                                book = book,
                                badgeText = if (book.isHumanNarrated) getString(R.string.audio_badge_human) else getString(R.string.audio_badge_ai),
                                onTap = { openAudiobook(it) },
                            )
                        }
                        adapter.submit(audioRowsForLayout(rows, audioPoster))
                        binding.emptyView.visibility = if (page.items.isEmpty()) View.VISIBLE else View.GONE
                        binding.emptyView.setText(R.string.audio_empty_list)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (token != listGeneration || mode != Mode.HOME) return@launch
                showHomeError()
            } finally {
                if (token == listGeneration) {
                    applyListLoading(ListLoadingPolicy.Indicator.NONE)
                }
            }
        }
    }

    private fun switchToAiSearchAndRun(query: String) {
        val clean = query.trim()
        aiSearchMode = true
        searchChipId = SEARCH_CHIP_AI
        if (clean.isNotEmpty()) {
            binding.searchInput.setText(clean)
            binding.searchInput.setSelection(clean.length)
        }
        syncSearchChrome()
        renderSearchChips()
        if (clean.isEmpty()) showAiSearchLanding() else runAiSearch()
    }

    private fun switchToNormalSearchAndRun(query: String) {
        val clean = query.trim()
        aiSearchMode = false
        if (searchChipId == SEARCH_CHIP_AI) searchChipId = SEARCH_CHIP_ALL
        if (clean.isNotEmpty()) {
            binding.searchInput.setText(clean)
            binding.searchInput.setSelection(clean.length)
        }
        syncSearchChrome()
        renderSearchChips()
        if (clean.isEmpty()) showSearchDiscovery() else runSearch()
    }

    private fun showAiSearchLanding() {
        mode = Mode.HOME
        homeNav = HomeNav.SEARCH
        aiSearchMode = true
        searchChipId = SEARCH_CHIP_AI
        lastQuery = ""
        highlightBottomTabs(home = true)
        highlightHomeNav()
        applyHomeChrome()
        binding.searchRow.visibility = View.VISIBLE
        binding.emptyView.visibility = View.GONE
        adapter.showResumeHint = false
        applyListLoading(ListLoadingPolicy.Indicator.NONE)
        beginListLoad(clearAdapter = false)
        val examples = listOf(
            getString(R.string.ai_search_example_1),
            getString(R.string.ai_search_example_2),
            getString(R.string.ai_search_example_3),
            getString(R.string.ai_search_example_4),
            getString(R.string.ai_search_example_5),
        )
        val rows = mutableListOf<HomeRow>(
            HomeRow.AiSummary(
                title = getString(R.string.ai_search_landing_title),
                summary = if (shortWatch) "" else getString(R.string.ai_search_landing_body),
            ),
        )
        if (!shortWatch) {
            rows += HomeRow.Header(title = getString(R.string.ai_search_examples_header))
        }
        examples.forEach { example ->
            rows += HomeRow.AiPrompt(prompt = example) { chosen ->
                binding.searchInput.setText(chosen)
                binding.searchInput.setSelection(chosen.length)
                runAiSearch()
            }
        }
        adapter.submit(rows)
        binding.seriesList.scrollToPosition(0)
    }

    private fun runAiSearch(fromSwipe: Boolean = false) {
        val query = binding.searchInput.text?.toString().orEmpty().trim()
        if (query.isEmpty()) {
            showAiSearchLanding()
            applyListLoading(ListLoadingPolicy.Indicator.NONE)
            return
        }
        hideKeyboard()
        mode = Mode.HOME
        homeNav = HomeNav.SEARCH
        aiSearchMode = true
        searchChipId = SEARCH_CHIP_AI
        highlightBottomTabs(home = true)
        highlightHomeNav()
        lastQuery = query
        applyHomeChrome()
        binding.searchRow.visibility = View.VISIBLE
        binding.emptyView.visibility = View.GONE
        adapter.showResumeHint = false
        if (!fromSwipe) {
            applyListLoading(ListLoadingPolicy.Indicator.NONE)
        }
        val token = beginListLoad(clearAdapter = true)
        listJob = lifecycleScope.launch {
            try {
                ensureHomeLayoutPreference()
                if (token != listGeneration || mode != Mode.HOME || homeNav != HomeNav.SEARCH) {
                    return@launch
                }
                repo.aiSearch(query).collect { state ->
                    if (token != listGeneration || mode != Mode.HOME || homeNav != HomeNav.SEARCH) {
                        return@collect
                    }
                    renderAiSearchState(state)
                    if (state.phase == AiSearchPhase.COMPLETED || state.phase == AiSearchPhase.FAILED) {
                        applyListLoading(ListLoadingPolicy.Indicator.NONE)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (token != listGeneration || mode != Mode.HOME) return@launch
                renderAiSearchState(
                    AiSearchState(
                        query = query,
                        phase = AiSearchPhase.FAILED,
                        errorMessage = e.message.orEmpty().ifBlank { getString(R.string.watch_unavailable) },
                    ),
                )
            } finally {
                if (token == listGeneration) {
                    applyListLoading(ListLoadingPolicy.Indicator.NONE)
                }
            }
        }
    }

    private fun renderAiSearchState(state: AiSearchState) {
        val rows = mutableListOf<HomeRow>()
        when (state.phase) {
            AiSearchPhase.THINKING -> {
                rows += HomeRow.AiSummary(
                    title = getString(R.string.ai_search_thinking_title),
                    summary = state.summary.ifBlank { getString(R.string.ai_search_thinking_body) },
                    loading = true,
                )
            }
            AiSearchPhase.STREAMING -> {
                rows += HomeRow.AiSummary(
                    title = getString(R.string.ai_search_streaming_title),
                    summary = state.summary.ifBlank { getString(R.string.ai_search_thinking_body) },
                    loading = true,
                )
            }
            AiSearchPhase.COMPLETED -> {
                if (state.items.isNotEmpty()) {
                    rows += HomeRow.AiSummary(
                        title = getString(R.string.ai_search_done_title, state.items.size),
                        summary = state.summary,
                        loading = false,
                        actionLabel = getString(R.string.ai_search_switch_normal),
                        onAction = { switchToNormalSearchAndRun(state.query) },
                    )
                } else {
                    rows += HomeRow.AiSummary(
                        title = getString(R.string.ai_search_done_empty_title),
                        summary = state.summary.ifBlank { getString(R.string.ai_search_done_empty_body) },
                        loading = false,
                        actionLabel = getString(R.string.ai_search_switch_normal),
                        onAction = { switchToNormalSearchAndRun(state.query) },
                    )
                }
            }
            AiSearchPhase.FAILED -> {
                rows += HomeRow.AiSummary(
                    title = getString(R.string.ai_search_failed_title),
                    summary = state.errorMessage.ifBlank { getString(R.string.watch_unavailable) },
                    loading = false,
                    actionLabel = getString(R.string.ai_search_retry),
                    onAction = { runAiSearch() },
                )
                rows += HomeRow.AiPrompt(
                    prompt = "${getString(R.string.ai_search_switch_normal)}「${state.query}」",
                ) {
                    switchToNormalSearchAndRun(state.query)
                }
            }
        }
        state.items.forEach { rec ->
            rows += HomeRow.AiResult(series = rec.series, reason = rec.reason)
        }
        binding.emptyView.visibility = View.GONE
        adapter.submit(rows)
    }

    private fun runSearch(fromSwipe: Boolean = false) {
        if (aiSearchMode) {
            runAiSearch(fromSwipe = fromSwipe)
            return
        }
        val query = binding.searchInput.text?.toString().orEmpty().trim()
        if (query.isEmpty()) {
            showSearchDiscovery(fromSwipe = fromSwipe)
            return
        }
        searchHistory.remember(query)
        hideKeyboard()
        mode = Mode.HOME
        homeNav = HomeNav.SEARCH
        highlightBottomTabs(home = true)
        highlightHomeNav()
        lastQuery = query
        applyHomeChrome()
        binding.searchRow.visibility = View.VISIBLE
        binding.emptyView.visibility = View.GONE
        applyListLoading(
            ListLoadingPolicy.choose(
                swipeRefreshing = fromSwipe || binding.swipeRefresh.isRefreshing,
                clearingList = true,
                hasVisibleContent = false,
            ),
        )
        adapter.showResumeHint = false
        val token = beginListLoad(clearAdapter = true)
        listJob = lifecycleScope.launch {
            try {
                if (searchChipId == SEARCH_CHIP_AUDIO) {
                    val audioPoster = !preferListMode
                    useSeriesAdapter(posterGrid = audioPoster)
                    val page = repo.searchAudiobooks(query, page = 1)
                    if (token != listGeneration || mode != Mode.HOME) return@launch
                    val rows = mutableListOf<HomeRow>()
                    if (page.items.isNotEmpty()) {
                        rows += HomeRow.Header(getString(R.string.app_section))
                        page.items.forEach { book ->
                            rows += HomeRow.AudiobookRow(
                                book = book,
                                badgeText = if (book.isHumanNarrated) getString(R.string.audio_badge_human) else getString(R.string.audio_badge_ai),
                                onTap = { openAudiobook(it) },
                            )
                        }
                    }
                    adapter.submit(audioRowsForLayout(rows, audioPoster))
                    binding.emptyView.visibility = if (page.items.isEmpty()) View.VISIBLE else View.GONE
                    binding.emptyView.setText(R.string.audio_empty_list)
                    return@launch
                }
                if (searchChipId == SEARCH_CHIP_NOVEL) {
                    val novelPoster = !preferListMode
                    useSeriesAdapter(posterGrid = novelPoster)
                    val page = repo.novelList(query, offset = 0, session = "")
                    if (token != listGeneration || mode != Mode.HOME) return@launch
                    val rows = mutableListOf<HomeRow>()
                    if (page.books.isNotEmpty()) {
                        rows += HomeRow.Header(getString(R.string.nav_novel))
                        page.books.forEach { novel ->
                            rows += HomeRow.NovelRow(novel = novel, onTap = { showNovel(it) })
                        }
                    }
                    adapter.submit(novelRowsForLayout(rows, novelPoster))
                    binding.emptyView.visibility = if (page.books.isEmpty()) View.VISIBLE else View.GONE
                    binding.emptyView.setText(R.string.novel_empty_list)
                    return@launch
                }
                ensureHomeLayoutPreference()
                if (token != listGeneration || mode != Mode.HOME) return@launch
                val page = repo.search(query, page = 1)
                if (token != listGeneration || mode != Mode.HOME) return@launch
                val rows = mutableListOf<HomeRow>()
                if (page.items.isEmpty()) {
                    rows += HomeRow.AiSummary(
                        title = getString(R.string.ai_search_fallback_title),
                        summary = getString(R.string.ai_search_fallback_body, query),
                        actionLabel = getString(R.string.ai_search_button),
                        onAction = { switchToAiSearchAndRun(query) },
                    )
                } else {
                    rows += HomeRow.Header(
                        title = getString(R.string.app_section),
                        actionLabel = getString(R.string.ai_search_button),
                        onAction = { switchToAiSearchAndRun(query) },
                    )
                    rows += page.items.map { homeContentRow(it) }
                }
                adapter.submit(rows)
                binding.emptyView.visibility = View.GONE
            } catch (e: Exception) {
                if (token != listGeneration || mode != Mode.HOME) return@launch
                showHomeError()
            } finally {
                if (token == listGeneration) {
                    applyListLoading(ListLoadingPolicy.Indicator.NONE)
                }
            }
        }
    }

    private fun showSearchDiscovery(fromSwipe: Boolean = false) {
        mode = Mode.HOME
        homeNav = HomeNav.SEARCH
        lastQuery = ""
        highlightBottomTabs(home = true)
        highlightHomeNav()
        applyHomeChrome()
        binding.searchRow.visibility = View.VISIBLE
        binding.emptyView.visibility = View.GONE
        adapter.showResumeHint = false
        applyListLoading(
            ListLoadingPolicy.choose(
                swipeRefreshing = fromSwipe || binding.swipeRefresh.isRefreshing,
                clearingList = true,
                hasVisibleContent = false,
            ),
        )
        val token = beginListLoad(clearAdapter = true)
        listJob = lifecycleScope.launch {
            try {
                ensureHomeLayoutPreference()
                ensureCategories(token)
                if (token != listGeneration || mode != Mode.HOME || homeNav != HomeNav.SEARCH) {
                    return@launch
                }
                renderSearchChips()
                if (searchChipId == SEARCH_CHIP_AUDIO) {
                    val audioPoster = !preferListMode
                    useSeriesAdapter(posterGrid = audioPoster)
                    val audioPage = repo.audiobookFeed(offset = 0, sessionId = "")
                    if (token != listGeneration || mode != Mode.HOME || homeNav != HomeNav.SEARCH) {
                        return@launch
                    }
                    val rows = mutableListOf<HomeRow>()
                    if (audioPage.items.isNotEmpty()) {
                        rows += HomeRow.Header(title = getString(R.string.nav_audio))
                        audioPage.items.forEach { book ->
                            rows += HomeRow.AudiobookRow(
                                book = book,
                                badgeText = if (book.isHumanNarrated) getString(R.string.audio_badge_human) else getString(R.string.audio_badge_ai),
                                onTap = { openAudiobook(it) },
                            )
                        }
                    }
                    adapter.submit(audioRowsForLayout(rows, audioPoster))
                    binding.emptyView.visibility = if (audioPage.items.isEmpty()) View.VISIBLE else View.GONE
                    binding.emptyView.setText(R.string.audio_empty_list)
                    return@launch
                }
                if (searchChipId == SEARCH_CHIP_NOVEL) {
                    val novelPoster = !preferListMode
                    useSeriesAdapter(posterGrid = novelPoster)
                    val novelPage = repo.novelList("", offset = 0, session = "")
                    if (token != listGeneration || mode != Mode.HOME || homeNav != HomeNav.SEARCH) {
                        return@launch
                    }
                    val rows = mutableListOf<HomeRow>()
                    if (novelPage.books.isNotEmpty()) {
                        rows += HomeRow.Header(title = getString(R.string.nav_novel))
                        novelPage.books.forEach { novel ->
                            rows += HomeRow.NovelRow(novel = novel, onTap = { showNovel(it) })
                        }
                    }
                    adapter.submit(novelRowsForLayout(rows, novelPoster))
                    binding.emptyView.visibility = if (novelPage.books.isEmpty()) View.VISIBLE else View.GONE
                    binding.emptyView.setText(R.string.novel_empty_list)
                    return@launch
                }
                val searchRank = rankForSearchChip(searchChipId)
                val hotPage = repo.rank(
                    query = searchRank,
                    page = 1,
                    offset = hotBatchOffset,
                    sessionId = "",
                )
                val discoverPage = when (searchChipId) {
                    SEARCH_CHIP_COMIC -> repo.rank(
                        query = rankForSearchChip(SEARCH_CHIP_COMIC),
                        page = 1,
                        offset = 0,
                        sessionId = "",
                    )
                    SEARCH_CHIP_AI_COMIC -> repo.rank(
                        query = rankForSearchChip(SEARCH_CHIP_AI_COMIC),
                        page = 1,
                        offset = 0,
                        sessionId = "",
                    )
                    SEARCH_CHIP_ROMANCE, SEARCH_CHIP_COSTUME -> {
                        val genre = genreCategoryForChip(searchChipId)
                        if (genre != null) {
                            repo.category(
                                filters = genre.filters,
                                withSelector = false,
                                offset = 0,
                                sessionId = "",
                            )
                        } else {
                            repo.recommend(page = 1, offset = 0, sessionId = "")
                        }
                    }
                    else -> repo.recommend(page = 1, offset = 0, sessionId = "")
                }
                if (token != listGeneration || mode != Mode.HOME || homeNav != HomeNav.SEARCH) {
                    return@launch
                }
                val hotItems = hotPage.items.take(8)
                val discoverItems = discoverPage.items.take(12)
                val rows = mutableListOf<HomeRow>()
                val history = searchHistory.recent()
                if (history.isNotEmpty()) {
                    rows += HomeRow.Header(
                        title = getString(R.string.search_history_title),
                        actionLabel = getString(R.string.search_history_clear),
                        onAction = {
                            searchHistory.clear()
                            showSearchDiscovery()
                        },
                    )
                    rows += HomeRow.SearchHistory(
                        queries = history,
                        onPick = { picked ->
                            binding.searchInput.setText(picked)
                            binding.searchInput.setSelection(picked.length)
                            runSearch()
                        },
                        onRemove = { removed ->
                            searchHistory.remove(removed)
                            showSearchDiscovery()
                        },
                    )
                }
                rows += HomeRow.Header(
                    title = getString(R.string.hot_search),
                    actionLabel = getString(R.string.hot_search_refresh),
                    onAction = { refreshHotBatch() },
                )
                rows += hotItems.mapIndexed { index, series ->
                    HomeRow.SearchHotWord(
                        rank = index + 1 + (hotBatchOffset % 50).coerceAtMost(20),
                        title = series.title,
                        series = series,
                    )
                }
                if (discoverItems.isNotEmpty()) {
                    rows += HomeRow.Header(title = getString(R.string.discovery_picks))
                    rows += HomeRow.SearchDiscoveryStrip(discoverItems)
                }
                adapter.submit(rows)
                val empty = rows.none {
                    it is HomeRow.SearchHotWord || it is HomeRow.SearchDiscoveryStrip || it is HomeRow.SearchHistory
                }
                binding.emptyView.visibility = if (empty) View.VISIBLE else View.GONE
                binding.emptyView.text = getString(R.string.empty_search)
            } catch (e: Exception) {
                if (token != listGeneration || mode != Mode.HOME) return@launch
                showHomeError()
            } finally {
                if (token == listGeneration) {
                    applyListLoading(ListLoadingPolicy.Indicator.NONE)
                }
            }
        }
    }

    private fun refreshHotBatch() {
        if (mode != Mode.HOME || homeNav != HomeNav.SEARCH) return
        hotBatchOffset += 8
        showSearchDiscovery()
    }

    private fun renderSearchChips() {
        syncSearchChrome()
        val chips = listOf(
            SEARCH_CHIP_XIAOGUO to getString(R.string.xiaoguo_title),
            SEARCH_CHIP_AI to getString(R.string.chip_ai_search),
            SEARCH_CHIP_ALL to getString(R.string.chip_all),
            SEARCH_CHIP_SHORT to getString(R.string.chip_short),
            SEARCH_CHIP_COMIC to getString(R.string.chip_comic),
            SEARCH_CHIP_AI_COMIC to getString(R.string.chip_ai_comic),
            SEARCH_CHIP_AUDIO to getString(R.string.chip_audio),
            SEARCH_CHIP_NOVEL to getString(R.string.chip_novel),
            SEARCH_CHIP_ROMANCE to getString(R.string.chip_romance),
            SEARCH_CHIP_COSTUME to getString(R.string.chip_costume),
        )
        binding.categoryRow.removeAllViews()
        categoryFilterChipView = null
        binding.categoryScroll.visibility = View.VISIBLE
        val compact = compactWatchChrome
        val round = WatchUi.useRoundLayout(this)
        val endPad = if (round) WatchUi.dp(this, 10f) else WatchUi.dp(this, 2f)
        binding.categoryScroll.setPadding(endPad, 0, endPad, 0)
        val padH = WatchUi.dp(this, if (compact) 7f else 8f)
        val padV = WatchUi.dp(this, 2f)
        val gap = WatchUi.dp(this, if (compact) 4f else 5f)
        val textSp = if (compact) 10f else 10.5f
        val chipMinH = WatchUi.dp(this, if (compact) 22f else 24f)
        val selectedColor = ContextCompat.getColor(this, R.color.accent)
        val idleColor = ContextCompat.getColor(this, R.color.text_secondary)
        chips.forEach { (id, label) ->
            val selected = if (aiSearchMode) id == SEARCH_CHIP_AI else id == searchChipId
            TextView(this).apply {
                text = label
                setTextSize(TypedValue.COMPLEX_UNIT_SP, textSp)
                setPadding(padH, padV, padH, padV)
                setTextColor(if (selected) selectedColor else idleColor)
                paint.isFakeBoldText = selected
                background = ContextCompat.getDrawable(this@MainActivity, R.drawable.bg_home_sub_chip)
                isSelected = selected
                minHeight = chipMinH
                gravity = android.view.Gravity.CENTER
                includeFontPadding = false
                setOnClickListener {
                    if (id == SEARCH_CHIP_XIAOGUO) {
                        XiaoguoActivity.open(this@MainActivity)
                        return@setOnClickListener
                    }
                    if (id == SEARCH_CHIP_AI) {
                        val currentInput = binding.searchInput.text?.toString().orEmpty().trim()
                        if (aiSearchMode && currentInput.isEmpty() && lastQuery.isBlank()) {
                            return@setOnClickListener
                        }
                        switchToAiSearchAndRun(currentInput)
                        return@setOnClickListener
                    }
                    if (!aiSearchMode && searchChipId == id) return@setOnClickListener
                    val currentInput = binding.searchInput.text?.toString().orEmpty().trim()
                    aiSearchMode = false
                    searchChipId = id
                    hotBatchOffset = 0
                    renderSearchChips()
                    if (currentInput.isNotEmpty()) {
                        runSearch()
                    } else {
                        showSearchDiscovery()
                    }
                }
                val lp = android.widget.LinearLayout.LayoutParams(
                    android.widget.LinearLayout.LayoutParams.WRAP_CONTENT,
                    android.widget.LinearLayout.LayoutParams.WRAP_CONTENT,
                )
                lp.marginEnd = gap
                binding.categoryRow.addView(this, lp)
            }
        }
        categoryChipViews = emptyList()
        visibleChipCategories = emptyList()
    }

    private fun rankForSearchChip(chipId: String): RankQuery = when (chipId) {
        SEARCH_CHIP_COMIC -> RankQuery("comic_series_rank", "comic_series_hot_play")
        SEARCH_CHIP_AI_COMIC -> RankQuery("ai_playlet", "ai_playlet_hot_play")
        SEARCH_CHIP_SHORT -> RankQuery("human", "human_hot_play")
        else -> RankQuery()
    }

    private fun genreCategoryForChip(chipId: String): HomeCategory? {
        val needle = when (chipId) {
            SEARCH_CHIP_ROMANCE -> "爱情"
            SEARCH_CHIP_COSTUME -> "古装"
            else -> return null
        }
        return HomeNavPolicy.genreCategories(categories).firstOrNull { it.label.contains(needle) }
    }

    private fun showLibrary(
        fromSwipe: Boolean = false,
        segment: LibrarySegmentPolicy.Segment = librarySegment,
        preserveScroll: Boolean = false,
    ) {
        libraryRowSwipe.closeOpenRow()
        val wasHome = mode == Mode.HOME
        if (wasHome) captureHomeFeedMemory()
        val switchingSegment = mode != Mode.LIBRARY || segment != librarySegment
        mode = Mode.LIBRARY
        if (wasHome) {
            // 离开首页切到库前同步清空旧列表，避免等待 DataStore 布局偏好期间首页内容闪现一帧
            beginListLoad(clearAdapter = true)
            binding.emptyView.visibility = View.GONE
        }
        if (segment != LibrarySegmentPolicy.Segment.OFFLINE) {
            offlineAdapter.closeSeries()
        }
        if (segment != librarySegment) {
            exitLibraryEditMode(reload = false)
        }
        librarySegment = segment
        if (segment != LibrarySegmentPolicy.Segment.FAVORITES) {
            lastCloudFavoritesSignature = null
        }
        if (segment != LibrarySegmentPolicy.Segment.HISTORY) {
            lastCloudHistorySignature = null
        }
        if (fromSwipe && segment != LibrarySegmentPolicy.Segment.OFFLINE) {
            container.redfruitAccount.refresh()
        }
        highlightBottomTabs(library = true)
        hideKeyboard()
        binding.mineContent.visibility = View.GONE
        binding.swipeRefresh.visibility = View.VISIBLE
        binding.homeNavRow.visibility = View.GONE
        binding.searchRow.visibility = View.GONE
        binding.categoryScroll.visibility = View.GONE
        binding.brandRow.visibility = View.VISIBLE
        updateLibraryHeader()
        refreshLibrarySearchRowVisibility()
        highlightLibrarySegment(librarySegment)
        refreshFavoritesFilterRow()
        val keepScroll = preserveScroll && !fromSwipe && !switchingSegment
        lifecycleScope.launch {
            val prevLayoutList = libraryLayoutList
            if (mode != Mode.LIBRARY) return@launch
            val preferList = container.settings.libraryLayoutListNow()
            if (mode != Mode.LIBRARY) return@launch
            libraryLayoutList = preferLibraryList(preferList)
            val effectiveKeepScroll = keepScroll && prevLayoutList == libraryLayoutList
            adapter.swipeActionsEnabled = libraryLayoutList && !libraryEditMode
            val poster = LibrarySegmentPolicy.usesPosterGrid(librarySegment, libraryLayoutList)
            when (librarySegment) {
                LibrarySegmentPolicy.Segment.OFFLINE -> {
                    binding.historyFilterChipScroll.visibility = View.GONE
                    loadOfflineCacheList(fromSwipe, preserveScroll = effectiveKeepScroll)
                }
                LibrarySegmentPolicy.Segment.HISTORY -> {
                    refreshHistoryFilterChips()
                    binding.historyFilterChipScroll.visibility =
                        if (useLibraryMenu || libraryEditMode) View.GONE else View.VISIBLE
                    useSeriesAdapter(posterGrid = poster)
                    loadHistoryList(fromSwipe, preserveScroll = effectiveKeepScroll)
                }
                LibrarySegmentPolicy.Segment.FAVORITES -> {
                    binding.historyFilterChipScroll.visibility = View.GONE
                    useSeriesAdapter(posterGrid = poster)
                    loadFavoritesList(fromSwipe, preserveScroll = effectiveKeepScroll)
                }
            }
        }
    }

    private fun captureListScrollPosition(): Pair<Int, Int>? {
        val lm = binding.seriesList.layoutManager as? LinearLayoutManager ?: return null
        val pos = lm.findFirstVisibleItemPosition()
        if (pos == RecyclerView.NO_POSITION) return null
        val top = (lm.findViewByPosition(pos)?.top ?: binding.seriesList.paddingTop) -
            binding.seriesList.paddingTop
        return pos to top
    }

    private fun restoreListScrollPosition(saved: Pair<Int, Int>?) {
        if (saved == null) return
        val (pos, offset) = saved
        val lm = binding.seriesList.layoutManager as? LinearLayoutManager ?: return
        val count = binding.seriesList.adapter?.itemCount ?: 0
        if (count <= 0) return
        binding.seriesList.stopScroll()
        lm.scrollToPositionWithOffset(pos.coerceIn(0, count - 1), offset)
    }

    private fun useSeriesAdapter(posterGrid: Boolean = false) {
        if (binding.seriesList.adapter !== adapter) {
            binding.seriesList.adapter = adapter
        }
        applyLibraryLayoutManager(posterGrid)
    }

    private fun useOfflineAdapter() {
        if (binding.seriesList.adapter !== offlineAdapter) {
            binding.seriesList.adapter = offlineAdapter
        }
        applyLibraryLayoutManager(posterGrid = false)
    }

    private val posterColumns: Int
        get() = WatchPresentation.posterColumns(roundLayout, WatchUi.availableWidthDp(this))

    private fun applyLibraryLayoutManager(posterGrid: Boolean) {
        val current = binding.seriesList.layoutManager
        if (posterGrid) {
            val existing = current as? GridLayoutManager
            if (existing != null && existing.spanCount == posterColumns) {
                existing.spanSizeLookup = libraryPosterSpanLookup
                return
            }
            binding.seriesList.layoutManager = watchPosterLayout(binding.mainRoot, posterColumns).apply {
                spanSizeLookup = libraryPosterSpanLookup
            }
        } else if (current !is LinearLayoutManager || current is GridLayoutManager) {
            binding.seriesList.layoutManager = watchListLayout(binding.mainRoot)
        }
        // 模式切换时视口的高度可能没有变化。
        if (roundLayout) fitRoundViewport(binding.contentViewport.top, binding.contentViewport.bottom)
    }

    private val libraryPosterSpanLookup = object : GridLayoutManager.SpanSizeLookup() {
        override fun getSpanSize(position: Int): Int =
            adapter.spanSizeFor(position, (binding.seriesList.layoutManager as? GridLayoutManager)?.spanCount ?: 1)
    }

    private fun loadOfflineCacheList(fromSwipe: Boolean, preserveScroll: Boolean = false) {
        val keepScroll = preserveScroll && !fromSwipe
        val savedScroll = if (keepScroll) captureListScrollPosition() else null
        binding.emptyView.visibility = View.GONE
        applyListLoading(
            ListLoadingPolicy.choose(
                swipeRefreshing = fromSwipe || binding.swipeRefresh.isRefreshing,
                clearingList = !keepScroll,
                hasVisibleContent = offlineAdapter.itemCount > 0 || adapter.itemCount > 0,
            ),
        )
        val token = beginListLoad(clearAdapter = false)
        if (!keepScroll && !offlineAdapter.isDrilledIn()) {
            binding.seriesList.scrollToPosition(0)
        }
        listJob = lifecycleScope.launch {
            try {
                val groups = withContext(Dispatchers.IO) { container.videoCache.listSeriesGroups() }
                    .filter { matchesLibrarySearch(it.seriesTitle) }
                val historyBySeries = withContext(Dispatchers.IO) {
                    repo.recentHistory().associateBy { it.seriesId }
                }
                val resumeTargets = groups.mapNotNull { group ->
                    val history = historyBySeries[group.seriesId]
                    val target = OfflineResumePolicy.resolveResumeTarget(
                        episodes = group.episodes,
                        history = history,
                        resumePositionMs = repo.resumePositionMs(history),
                    )
                    target?.let { group.seriesId to it }
                }.toMap()
                if (token != listGeneration || mode != Mode.LIBRARY ||
                    librarySegment != LibrarySegmentPolicy.Segment.OFFLINE
                ) {
                    return@launch
                }
                offlineGroupsSnapshot = groups
                val openId = offlineAdapter.currentDrilledGroup()?.seriesId
                if (openId != null && groups.none { it.seriesId == openId }) {
                    offlineAdapter.closeSeries()
                    exitLibraryEditMode(reload = false)
                }
                val drilled = offlineAdapter.isDrilledIn()
                val usePoster = !libraryLayoutList && !drilled
                if (usePoster) {
                    // 三列：与历史/收藏同一套勾选批量编辑（封面勾选，底栏删除，不盖红「删除」字）
                    adapter.selectionMode = libraryEditMode
                    offlineAdapter.selectionMode = false
                    libraryItemSnapshot = emptyList()
                    val coverById = buildMap {
                        repo.favorites().forEach { put(it.seriesId, it.cover) }
                        historyBySeries.values.forEach {
                            if (it.seriesId !in this) put(it.seriesId, it.cover)
                        }
                    }
                    useSeriesAdapter(posterGrid = true)
                    val posters = groups.map { group ->
                        val target = resumeTargets[group.seriesId]
                        val meta = when {
                            target?.fromHistory != true -> group.sizeLabel
                            roundLayout -> getString(R.string.redfruit_cloud_episode, target.entry.episodeNumber)
                            else -> getString(
                                R.string.offline_poster_resume_meta, target.entry.episodeNumber, group.sizeLabel,
                            )
                        }
                        HomeRow.Poster(
                            series = Series(
                                id = group.seriesId,
                                title = group.seriesTitle,
                                cover = com.hongguo.watch.data.CoverUrls.normalize(
                                    group.cover.ifBlank { coverById[group.seriesId].orEmpty() },
                                ),
                                episodeCount = group.episodeCount,
                                source = SeriesSource.APP,
                            ),
                            totalEpisodes = group.episodeCount.takeIf { it > 0 },
                            metaLabel = meta,
                            selected = group.seriesId in librarySelectedIds,
                        )
                    }
                    libraryPosterSnapshot = posters
                    adapter.submit(posters)
                } else {
                    val canSelectOffline = (libraryLayoutList && !drilled) || drilled
                    if (libraryEditMode && !canSelectOffline) {
                        exitLibraryEditMode(reload = false)
                    }
                    libraryPosterSnapshot = emptyList()
                    libraryItemSnapshot = emptyList()
                    useOfflineAdapter()
                    offlineAdapter.selectionMode = canSelectOffline && libraryEditMode
                    if (drilled) {
                        offlineAdapter.selectedEpisodeIds = librarySelectedIds
                        offlineAdapter.selectedSeriesIds = emptySet()
                    } else {
                        offlineAdapter.selectedSeriesIds = librarySelectedIds
                        offlineAdapter.selectedEpisodeIds = emptySet()
                    }
                    val danmakuMeta = withContext(Dispatchers.IO) {
                        container.danmakuCache.snapshotMeta()
                    }
                    offlineAdapter.submit(
                        groups = groups,
                        resumeTargets = resumeTargets,
                        danmakuMeta = danmakuMeta,
                    )
                }
                updateLibraryHeader()
                if (keepScroll) restoreListScrollPosition(savedScroll)
                binding.emptyView.isVisible = groups.isEmpty()
                binding.emptyView.text = if (container.downloads.tasks.value.isNotEmpty() && librarySearchQuery.isBlank()) {
                    getString(R.string.download_empty_ready)
                } else libraryEmptyText(R.string.offline_empty)
                refreshLibraryEditChrome()
            } finally {
                if (token == listGeneration) {
                    applyListLoading(ListLoadingPolicy.Indicator.NONE)
                }
            }
        }
    }

    private fun openOfflineSeries(group: VideoCacheSeriesGroup) {
        if (libraryEditMode) exitLibraryEditMode(reload = false)
        offlineAdapter.openSeries(group)
        updateLibraryHeader()
        useOfflineAdapter()
        binding.seriesList.scrollToPosition(0)
        binding.emptyView.visibility = View.GONE
        loadOfflineCacheList(fromSwipe = false)
    }

    private fun closeOfflineSeriesDrillIn() {
        if (libraryEditMode) exitLibraryEditMode(reload = false)
        offlineAdapter.closeSeries()
        updateLibraryHeader()
        // 退出钻入后按当前布局模式重载（三列回海报）
        loadOfflineCacheList(fromSwipe = false)
    }

    private fun resumeOfflineSeries(group: VideoCacheSeriesGroup) {
        lifecycleScope.launch {
            if (container.timeLock.isBlocked()) {
                TimeLockGate.showLockDialog(this@MainActivity, container.timeLock)
                return@launch
            }
            val cachedEpisodes = withContext(Dispatchers.IO) {
                offlineCacheEpisodes(container.videoCache.listReady(), group.seriesId)
            }
            val history = withContext(Dispatchers.IO) { repo.historyFor(group.seriesId) }
            val target = OfflineResumePolicy.resolveResumeTarget(
                episodes = cachedEpisodes,
                history = history,
                resumePositionMs = repo.resumePositionMs(history),
            )
            if (target == null) {
                Toast.makeText(this@MainActivity, R.string.offline_entry_missing, Toast.LENGTH_SHORT).show()
                return@launch
            }
            launchOfflinePlayer(
                entry = target.entry,
                cachedEpisodes = cachedEpisodes,
                startPositionMs = target.startPositionMs,
            )
        }
    }

    private fun playOfflineEntry(entry: VideoCacheEntry) {
        lifecycleScope.launch {
            if (container.timeLock.isBlocked()) {
                TimeLockGate.showLockDialog(this@MainActivity, container.timeLock)
                return@launch
            }
            val cachedEpisodes = withContext(Dispatchers.IO) {
                offlineCacheEpisodes(container.videoCache.listReady(), entry.seriesId)
            }
            val history = withContext(Dispatchers.IO) { repo.historyFor(entry.seriesId) }
            val startPos = OfflineResumePolicy.episodeStartPositionMs(
                entry = entry,
                history = history,
                resumePositionMs = repo.resumePositionMs(history),
            )
            launchOfflinePlayer(
                entry = entry,
                cachedEpisodes = cachedEpisodes,
                startPositionMs = startPos,
            )
        }
    }

    private fun launchOfflinePlayer(
        entry: VideoCacheEntry,
        cachedEpisodes: List<VideoCacheEntry>,
        startPositionMs: Long,
    ) {
        startActivity(
            Intent(this@MainActivity, PlayerActivity::class.java).apply {
                putExtra(PlayerActivity.EXTRA_SERIES_ID, entry.seriesId)
                putExtra(PlayerActivity.EXTRA_SERIES_TITLE, entry.seriesTitle)
                putExtra(PlayerActivity.EXTRA_COVER, entry.cover)
                putExtra(PlayerActivity.EXTRA_EPISODE_ID, entry.episodeId)
                putExtra(PlayerActivity.EXTRA_EPISODE_NUMBER, entry.episodeNumber)
                if (startPositionMs > 0L) {
                    putExtra(PlayerActivity.EXTRA_START_POSITION_MS, startPositionMs)
                }
                putStringArrayListExtra(
                    PlayerActivity.EXTRA_EPISODE_IDS,
                    ArrayList(cachedEpisodes.map { it.episodeId }),
                )
                putIntegerArrayListExtra(
                    PlayerActivity.EXTRA_EPISODE_NUMBERS,
                    ArrayList(cachedEpisodes.map { it.episodeNumber }),
                )
                putExtra(PlayerActivity.EXTRA_OFFLINE_ONLY, true)
                putExtra(PlayerActivity.EXTRA_SOURCE, SeriesSource.APP.name)
            },
        )
    }

    private fun confirmDeleteOfflineEntry(entry: VideoCacheEntry) {
        val size = VideoCacheManager.formatBytes(entry.sizeBytes)
        confirmWatchAction(
            R.string.offline_delete_confirm_title,
            getString(
                R.string.offline_delete_confirm_body,
                entry.seriesTitle.ifBlank { entry.seriesId },
                entry.episodeNumber,
                size,
            ),
            R.string.offline_delete,
        ) {
            lifecycleScope.launch {
                withContext(Dispatchers.IO) {
                    container.videoCache.remove(entry.seriesId, entry.episodeId)
                }
                Toast.makeText(this@MainActivity, R.string.offline_deleted, Toast.LENGTH_SHORT)
                    .show()
                if (mode == Mode.LIBRARY && librarySegment == LibrarySegmentPolicy.Segment.OFFLINE) {
                    loadOfflineCacheList(fromSwipe = false)
                }
            }
        }
    }

    private fun confirmDeleteOfflineSeries(group: VideoCacheSeriesGroup) {
        confirmWatchAction(
            R.string.offline_delete_series_confirm_title,
            getString(
                R.string.offline_delete_series_confirm_body,
                group.seriesTitle,
                group.episodeCount,
                group.sizeLabel,
            ),
            R.string.offline_delete_series,
        ) {
            lifecycleScope.launch {
                withContext(Dispatchers.IO) {
                    container.downloads.cancel { it.request.seriesId == group.seriesId }
                    container.videoCache.removeSeries(group.seriesId)
                }
                Toast.makeText(
                    this@MainActivity,
                    R.string.offline_series_deleted,
                    Toast.LENGTH_SHORT,
                ).show()
                offlineAdapter.closeSeries()
                if (mode == Mode.LIBRARY && librarySegment == LibrarySegmentPolicy.Segment.OFFLINE) {
                    loadOfflineCacheList(fromSwipe = false)
                }
            }
        }
    }

    private fun refreshOfflineSeriesDanmaku(group: VideoCacheSeriesGroup) {
        val targets = group.episodes.map { it.seriesId to it.episodeId }
        startOfflineDanmakuRefresh(targets)
    }

    private fun refreshAllOfflineDanmaku() {
        val targets = container.videoCache.listReady().map { it.seriesId to it.episodeId }
        startOfflineDanmakuRefresh(targets)
    }

    private fun cancelOfflineDanmakuRefresh() {
        val job = offlineDanmakuRefreshJob?.takeIf { it.isActive } ?: return
        job.cancel()
        offlineDanmakuStatusText = null
        refreshOfflineStatus()
        Toast.makeText(this, R.string.offline_danmaku_update_cancelled, Toast.LENGTH_SHORT).show()
    }

    private fun startOfflineDanmakuRefresh(targets: List<Pair<String, String>>) {
        if (offlineDanmakuRefreshJob?.isCompleted == false) return
        if (targets.isEmpty()) {
            Toast.makeText(this, R.string.offline_empty, Toast.LENGTH_SHORT).show()
            return
        }
        offlineDanmakuStatusText = getString(R.string.offline_danmaku_updating, 0, targets.size)
        refreshOfflineStatus()
        offlineDanmakuRefreshJob = lifecycleScope.launch {
            try {
                val result = container.offlineDanmaku.refreshBatch(targets) { done, total, _ ->
                    runOnUiThread {
                        if (isFinishing || isDestroyed || !isActive) return@runOnUiThread
                        offlineDanmakuStatusText = getString(R.string.offline_danmaku_updating, done, total)
                        refreshOfflineStatus()
                    }
                }
                val msg = when {
                    result.succeeded == 0 -> getString(R.string.offline_danmaku_update_failed)
                    result.failed > 0 -> getString(
                        R.string.offline_danmaku_updated_partial,
                        result.succeeded,
                        result.total,
                        result.failed,
                    )
                    else -> getString(R.string.offline_danmaku_updated, result.succeeded, result.totalItems)
                }
                Toast.makeText(
                    this@MainActivity,
                    msg,
                    if (result.failed > 0) Toast.LENGTH_LONG else Toast.LENGTH_SHORT,
                ).show()
                if (mode == Mode.LIBRARY && librarySegment == LibrarySegmentPolicy.Segment.OFFLINE) {
                    loadOfflineCacheList(fromSwipe = false, preserveScroll = true)
                }
            } catch (e: CancellationException) {
                throw e
            } finally {
                offlineDanmakuRefreshJob = null
                offlineDanmakuStatusText = null
                refreshOfflineStatus()
            }
        }
    }

    private fun refreshOfflineStatus() = with(binding.offlineStatus) {
        if (mode != Mode.LIBRARY || librarySegment != LibrarySegmentPolicy.Segment.OFFLINE || libraryEditMode) {
            isVisible = false
            return@with
        }
        val tasks = container.downloads.tasks.value
        val books = container.bookDownloads.tasks.value
        isVisible = offlineDanmakuStatusText != null || tasks.isNotEmpty() || books.isNotEmpty() ||
            (!offlineAdapter.isDrilledIn() && !librarySearchOpen)
        text = offlineDanmakuStatusText ?: if (books.isNotEmpty()) "下载列表 · ${tasks.size + books.size} 项"
            else downloadSummary(tasks, container.downloads.network.value)
        val color = when {
            offlineDanmakuStatusText != null -> R.color.watch_teal
            tasks.any { it.status.failed } -> R.color.watch_rose
            tasks.any { it.status == DownloadStatus.QUALITY } -> R.color.watch_gold
            tasks.any { it.status == DownloadStatus.QUEUED } && !container.downloads.network.value.available ->
                R.color.watch_gold
            else -> R.color.watch_teal
        }
        setTextColor(ContextCompat.getColor(context, color))
    }

    private fun showOfflineActions() {
        val group = offlineAdapter.currentDrilledGroup()
        lifecycleScope.launch {
            val summary = withContext(Dispatchers.IO) { container.videoCache.spaceSummary() }
            if (mode != Mode.LIBRARY || librarySegment != LibrarySegmentPolicy.Segment.OFFLINE ||
                libraryEditMode || isFinishing || offlineAdapter.currentDrilledGroup()?.seriesId != group?.seriesId
            ) return@launch
            val refreshing = offlineDanmakuRefreshJob?.isActive == true
            WatchPanel(this@MainActivity, group?.seriesTitle ?: getString(R.string.watch_offline_title)).apply {
                if (group == null) {
                    message(getString(R.string.video_cache_usage, summary.usedLabel, summary.budgetLabel))
                    message(getString(R.string.offline_free_space, summary.freeLabel))
                } else {
                    val count = offlineAdapter.cachedDanmakuCount(group)
                    message(getString(R.string.offline_series_meta, group.episodeCount, group.sizeLabel) +
                        getString(R.string.offline_danmaku_series_summary, count, group.episodeCount))
                }
                option(getString(R.string.download_list_title)) {
                    DownloadsActivity.open(this@MainActivity, group?.seriesId)
                }
                if (group == null) {
                    option(getString(R.string.library_audio_offline_entry)) {
                        openAudiobookHome(AUDIO_CHIP_OFFLINE)
                    }
                }
                if (group != null || offlineGroupsSnapshot.isNotEmpty()) {
                    option(getString(R.string.offline_multi_select)) { enterLibraryEditMode() }
                }
                if (refreshing || summary.entryCount > 0) {
                    val label = when {
                        refreshing -> R.string.offline_action_cancel_danmaku_refresh
                        group != null && offlineAdapter.cachedDanmakuCount(group) == 0 ->
                            R.string.offline_danmaku_download_series
                        group != null -> R.string.offline_danmaku_update_series
                        else -> R.string.offline_danmaku_update_all
                    }
                    option(getString(label)) {
                        if (refreshing) {
                            cancelOfflineDanmakuRefresh()
                        } else if (group != null) {
                            refreshOfflineSeriesDanmaku(group)
                        } else {
                            refreshAllOfflineDanmaku()
                        }
                    }
                }
                if (group == null && summary.entryCount > 0) {
                    option(getString(R.string.clear_video_cache)) { confirmClearOfflineCache() }
                }
                show()
            }
        }
    }

    private fun confirmClearOfflineCache() {
        val used = container.videoCache.formatUsedLabel()
        if (container.videoCache.listReady().isEmpty()) {
            Toast.makeText(this, R.string.offline_empty, Toast.LENGTH_SHORT).show()
            return
        }
        confirmWatchAction(
            R.string.offline_clear_confirm_title,
            getString(R.string.offline_clear_confirm_body, used),
            R.string.clear_video_cache,
        ) {
            lifecycleScope.launch {
                container.downloads.cancel { true }
                withContext(Dispatchers.IO) { container.videoCache.clearAll() }
                Toast.makeText(this@MainActivity, R.string.video_cache_cleared, Toast.LENGTH_SHORT)
                    .show()
                if (mode == Mode.LIBRARY && librarySegment == LibrarySegmentPolicy.Segment.OFFLINE) {
                    loadOfflineCacheList(fromSwipe = false)
                }
            }
        }
    }

    private fun showWatchDialog(dialog: AlertDialog) {
        WatchAlertDialogs.show(this, dialog)
    }

    private fun showFirstRunNotice(announcement: AppNotice?): CompletableDeferred<Unit>? {
        startupDialog?.let { return it }
        val preferences = getSharedPreferences(FIRST_RUN_NOTICE_PREFS, Context.MODE_PRIVATE)
        val firstRun = !preferences.getBoolean(FIRST_RUN_NOTICE_SHOWN, false)
        val notice = announcement?.takeIf { it.shouldShow(firstRun, preferences.getString(LAST_READ_NOTICE, null)) }
        if (!firstRun && notice == null) return null
        val done = CompletableDeferred<Unit>()
        startupDialog = done
        fun closed() {
            startupDialog = null
            done.complete(Unit)
        }
        if (notice != null) {
            showAppNotice(notice, includeWelcome = firstRun, onClosed = ::closed)
            return done
        }

        // The platform alert brings back the navigation bar on small Android 11 watches.
        if (WatchUi.useRoundLayout(this) || WatchUi.isRectangularWatch(this)) {
            WatchPanel(this, getString(R.string.first_run_notice_title), showBack = false).apply {
                setCancelable(false)
                message(
                    getString(
                        R.string.first_run_notice_message_compact,
                        getString(R.string.qq_group),
                    ),
                    sizeSp = 11f,
                )
                confirm(getString(R.string.first_run_notice_acknowledge)) {
                    preferences.edit().putBoolean(FIRST_RUN_NOTICE_SHOWN, true).apply()
                }
                setOnDismissListener { closed() }
                show()
            }
            return done
        }

        val dialog = AlertDialog.Builder(this, R.style.Theme_HongguoWatch_AlertDialog)
            .setTitle(R.string.first_run_notice_title)
            .setMessage(getString(R.string.first_run_notice_message, getString(R.string.qq_group)))
            .setPositiveButton(R.string.first_run_notice_acknowledge) { _, _ ->
                preferences.edit().putBoolean(FIRST_RUN_NOTICE_SHOWN, true).apply()
            }
            .create()
        dialog.setCancelable(false)
        if (WatchUi.isCompactWatch(this)) {
            dialog.setOnShowListener {
                dialog.findViewById<TextView>(android.R.id.message)?.setTextSize(
                    TypedValue.COMPLEX_UNIT_SP,
                    11f,
                )
            }
        }
        dialog.setOnDismissListener { closed() }
        showWatchDialog(dialog)
        return done
    }

    private fun loadHistoryList(fromSwipe: Boolean, preserveScroll: Boolean = false) {
        val keepScroll = preserveScroll && !fromSwipe && adapter.itemCount > 0
        val savedScroll = if (keepScroll) captureListScrollPosition() else null
        binding.emptyView.visibility = View.GONE
        applyListLoading(
            ListLoadingPolicy.choose(
                swipeRefreshing = fromSwipe || binding.swipeRefresh.isRefreshing,
                clearingList = !keepScroll,
                hasVisibleContent = keepScroll,
            ),
        )
        val token = beginListLoad(clearAdapter = !keepScroll)
        // 列表模式：「续」续播；点封面/标题进详情；长按删除。三列：封面进度条 + 最近在看 + 批量编辑。
        adapter.showResumeHint = libraryLayoutList
        adapter.selectionMode = libraryEditMode
        if (!keepScroll) binding.seriesList.scrollToPosition(0)
        listJob = lifecycleScope.launch {
            try {
                container.redfruitAccount.status.value.let { state ->
                    state.history?.let { cloudHist ->
                        lastCloudHistorySignature = "${state.librarySyncedRevision}:${cloudHist.hashCode()}"
                    }
                }
                val rawHistory = repo.allHistory()
                    .filter { matchesLibrarySearch(it.seriesTitle) }
                // 「是否看完」依赖总集数：历史行自带 episodeCount，缺则收藏回退，再缺则拉详情。
                val totalById = repo.historyEpisodeTotals(
                    history = rawHistory,
                    resolveMissing = historyFilterCriteria.complete !=
                        HistoryFilterPolicy.CompleteState.ALL,
                )
                val history = HistoryFilterPolicy.filter(
                    rawHistory,
                    totalById,
                    historyFilterCriteria,
                )
                if (token != listGeneration || mode != Mode.LIBRARY ||
                    librarySegment != LibrarySegmentPolicy.Segment.HISTORY
                ) {
                    return@launch
                }
                if (libraryLayoutList) {
                    val rows = history.map { item ->
                        historyClassicRow(item, totalById[item.seriesId]).copy(
                            selected = item.seriesId in librarySelectedIds,
                        )
                    }
                    if (token != listGeneration || mode != Mode.LIBRARY ||
                        librarySegment != LibrarySegmentPolicy.Segment.HISTORY
                    ) {
                        return@launch
                    }
                    val unchanged = keepScroll && rows == libraryItemSnapshot
                    libraryPosterSnapshot = emptyList()
                    libraryItemSnapshot = rows
                    if (!unchanged) {
                        adapter.submit(rows)
                        if (keepScroll) {
                            restoreListScrollPosition(savedScroll)
                        } else {
                            binding.seriesList.scrollToPosition(0)
                        }
                    }
                    binding.emptyView.visibility = if (rows.isEmpty()) View.VISIBLE else View.GONE
                    binding.emptyView.text = historyEmptyText()
                    refreshLibraryEditChrome()
                } else {
                    libraryItemSnapshot = emptyList()
                    val newestId = history.firstOrNull()?.seriesId
                    val posters = history.map { item ->
                        historyPosterRow(
                            item = item,
                            totalEpisodes = totalById[item.seriesId],
                            selected = item.seriesId in librarySelectedIds,
                            recentWatching = item.seriesId == newestId,
                        )
                    }
                    val unchanged = keepScroll && posters == libraryPosterSnapshot
                    libraryPosterSnapshot = posters
                    if (token != listGeneration || mode != Mode.LIBRARY ||
                        librarySegment != LibrarySegmentPolicy.Segment.HISTORY
                    ) {
                        return@launch
                    }
                    if (!unchanged) {
                        adapter.submit(posters)
                        if (keepScroll) {
                            restoreListScrollPosition(savedScroll)
                        } else {
                            binding.seriesList.scrollToPosition(0)
                        }
                    }
                    binding.emptyView.visibility = if (posters.isEmpty()) View.VISIBLE else View.GONE
                    binding.emptyView.text = historyEmptyText()
                    refreshLibraryEditChrome()
                }
            } finally {
                if (token == listGeneration) {
                    applyListLoading(ListLoadingPolicy.Indicator.NONE)
                }
            }
        }
    }

    private fun historyEmptyText(): String {
        if (!historyFilterCriteria.isDefault || librarySearchQuery.isNotBlank()) {
            return getString(R.string.history_filter_empty)
        }
        return libraryEmptyText(R.string.empty_history)
    }

    private fun historyPosterRow(
        item: WatchHistoryEntity,
        totalEpisodes: Int?,
        selected: Boolean = false,
        recentWatching: Boolean = false,
    ): HomeRow.Poster {
        val total = totalEpisodes?.takeIf { it > 0 } ?: 0
        return HomeRow.Poster(
            series = Series(
                id = item.seriesId,
                title = item.seriesTitle,
                cover = com.hongguo.watch.data.CoverUrls.normalize(item.cover),
                description = "",
                episodeCount = total,
                source = runCatching { SeriesSource.valueOf(item.source) }
                    .getOrDefault(SeriesSource.APP),
            ),
            watchedEpisode = item.episodeNumber.takeIf { it > 0 },
            totalEpisodes = total.takeIf { it > 0 },
            selected = selected,
            progressPercent = HistoryFilterPolicy.coverProgressPercent(item, total.takeIf { it > 0 }),
            recentWatching = recentWatching,
        )
    }

    private fun historyClassicRow(
        item: WatchHistoryEntity,
        totalEpisodes: Int?,
    ): HomeRow.Item {
        val total = totalEpisodes?.takeIf { it > 0 }
        val percent = HistoryFilterPolicy.coverProgressPercent(item, total)
            ?: when {
                item.durationMs > 0 ->
                    ((item.positionMs * 100) / item.durationMs).toInt().coerceIn(0, 100)
                total != null && total > 0 ->
                    ((item.episodeNumber * 100) / total).coerceIn(0, 100)
                else -> null
            }
        return HomeRow.Item(
            series = Series(
                id = item.seriesId,
                title = item.seriesTitle,
                cover = com.hongguo.watch.data.CoverUrls.normalize(item.cover),
                description = "",
                episodeCount = total ?: 0,
                source = runCatching { SeriesSource.valueOf(item.source) }
                    .getOrDefault(SeriesSource.APP),
            ),
            progressPercent = percent,
            watchedEpisode = item.episodeNumber.takeIf { it > 0 },
            totalEpisodes = total,
            metaLabel = if (compactRound && item.episodeNumber > 0) {
                if (item.positionMs > 0) {
                    getString(
                        R.string.history_compact_progress,
                        item.episodeNumber,
                        android.text.format.DateUtils.formatElapsedTime(item.positionMs / 1000),
                    )
                } else {
                    getString(R.string.history_compact_episode, item.episodeNumber)
                }
            } else null,
        )
    }

    private fun refreshHistoryFilterChips() {
        val criteria = historyFilterCriteria
        val allSelected = criteria.isDefault
        val ep10Selected = criteria.episodes == HistoryFilterPolicy.EpisodesMin.OVER_10 &&
            criteria.duration == HistoryFilterPolicy.DurationMin.ALL &&
            criteria.time == HistoryFilterPolicy.TimeRange.ALL &&
            criteria.complete == HistoryFilterPolicy.CompleteState.ALL
        val filterActive = !criteria.isDefault && !ep10Selected
        styleHistoryChip(binding.historyChipAll, allSelected)
        styleHistoryChip(binding.historyChipEp10, ep10Selected)
        styleHistoryChip(binding.historyChipFilter, filterActive)
        styleHistoryChip(binding.historyChipEdit, selected = false)
        if (mode == Mode.LIBRARY) updateLibraryHeader()
        binding.historyChipEdit.visibility =
            if (libraryLayoutList) View.GONE else View.VISIBLE
    }

    private fun styleHistoryChip(view: TextView, selected: Boolean) {
        view.isSelected = selected
        view.setTextColor(
            ContextCompat.getColor(
                this,
                if (selected) R.color.accent else R.color.text_secondary,
            ),
        )
        view.paint.isFakeBoldText = selected
        view.invalidate()
    }

    private fun showHistoryFilterSheet() {
        HistoryFilterSheet.show(
            context = this,
            initial = historyFilterCriteria,
            onApply = { criteria ->
                historyFilterCriteria = criteria
                refreshHistoryFilterChips()
                if (mode == Mode.LIBRARY && librarySegment == LibrarySegmentPolicy.Segment.HISTORY) {
                    loadHistoryList(fromSwipe = false)
                }
            },
        )
    }

    private fun confirmDeleteHistoryItem(series: Series) {
        val bodyRes = when {
            container.redfruitAccount.isLoggedIn() && container.redfruitAccount.status.value.autoSyncEnabled ->
                R.string.history_delete_confirm_body_cloud_sync
            container.redfruitAccount.isLoggedIn() ->
                R.string.history_delete_confirm_body_logged_in
            else ->
                R.string.history_delete_confirm_body
        }
        confirmWatchAction(
            R.string.history_delete_confirm_title,
            getString(bodyRes, series.title),
            R.string.history_delete,
            R.string.download_cancel,
        ) {
            lifecycleScope.launch {
                withContext(Dispatchers.IO) { repo.deleteHistory(series.id) }
                if (mode == Mode.LIBRARY &&
                    librarySegment == LibrarySegmentPolicy.Segment.HISTORY
                ) {
                    loadHistoryList(fromSwipe = false, preserveScroll = true)
                }
                Toast.makeText(
                    this@MainActivity,
                    R.string.history_deleted,
                    Toast.LENGTH_SHORT,
                ).show()
            }
        }
    }

    private fun handleLibrarySwipeDelete(series: Series) {
        if (mode != Mode.LIBRARY || !libraryLayoutList || libraryEditMode) return
        when (librarySegment) {
            LibrarySegmentPolicy.Segment.FAVORITES -> confirmRemoveFavoriteItem(series)
            LibrarySegmentPolicy.Segment.HISTORY -> confirmDeleteHistoryItem(series)
            LibrarySegmentPolicy.Segment.OFFLINE -> {
                offlineGroupsSnapshot.firstOrNull { it.seriesId == series.id }
                    ?.let(::confirmDeleteOfflineSeries)
            }
        }
    }

    private fun confirmRemoveFavoriteItem(series: Series) {
        confirmWatchAction(
            R.string.favorite_remove_confirm_title,
            getString(R.string.favorite_remove_confirm_body, series.title),
            R.string.favorite_remove_action,
        ) {
            lifecycleScope.launch {
                repo.removeFavorite(series.id)
                container.chaseUpdates.clear(series.id)
                if (mode == Mode.LIBRARY &&
                    librarySegment == LibrarySegmentPolicy.Segment.FAVORITES
                ) {
                    loadFavoritesList(fromSwipe = false, preserveScroll = true)
                }
                Toast.makeText(
                    this@MainActivity,
                    R.string.favorite_removed,
                    Toast.LENGTH_SHORT,
                ).show()
            }
        }
    }

    /** 历史行 ♡：一键收藏/取消，不打断续播入口。总集数走详情接口，不用进度集号。 */
    private fun toggleHistoryFavorite(series: Series, @Suppress("UNUSED_PARAMETER") currentlyFavorited: Boolean) {
        if (mode != Mode.LIBRARY || librarySegment != LibrarySegmentPolicy.Segment.HISTORY) return
        lifecycleScope.launch {
            val totalEpisodes = runCatching { repo.resolveEpisodeTotal(series.id) }.getOrDefault(0)
            val nowFavorited = repo.toggleFavorite(
                seriesId = series.id,
                seriesTitle = series.title,
                cover = series.cover,
                source = series.source,
                episodeCount = totalEpisodes,
            )
            if (nowFavorited) {
                container.chaseUpdates.seedIfAbsent(series.id, totalEpisodes)
            } else {
                container.chaseUpdates.clear(series.id)
            }
            if (mode != Mode.LIBRARY || librarySegment != LibrarySegmentPolicy.Segment.HISTORY) return@launch
            adapter.setFavorited(series.id, nowFavorited)
            Toast.makeText(
                this@MainActivity,
                if (nowFavorited) R.string.favorite_added else R.string.favorite_removed,
                Toast.LENGTH_SHORT,
            ).show()
        }
    }

    private fun loadFavoritesList(fromSwipe: Boolean, preserveScroll: Boolean = false) {
        val keepScroll = preserveScroll && !fromSwipe && adapter.itemCount > 0
        val savedScroll = if (keepScroll) captureListScrollPosition() else null
        binding.emptyView.visibility = View.GONE
        applyListLoading(
            ListLoadingPolicy.choose(
                swipeRefreshing = fromSwipe || binding.swipeRefresh.isRefreshing,
                clearingList = !keepScroll,
                hasVisibleContent = keepScroll,
            ),
        )
        val token = beginListLoad(clearAdapter = !keepScroll)
        adapter.showResumeHint = false
        adapter.selectionMode = libraryEditMode
        if (!keepScroll) binding.seriesList.scrollToPosition(0)
        listJob = lifecycleScope.launch {
            try {
                container.redfruitAccount.status.value.let { state ->
                    state.favorites?.let { cloudFavs ->
                        lastCloudFavoritesSignature = "${state.librarySyncedRevision}:${cloudFavs.hashCode()}"
                    }
                }
                val favorites = container.redfruitAccount.libraryFavorites()
                    .filter { matchesLibrarySearch(it.seriesTitle) }
                if (token != listGeneration || mode != Mode.LIBRARY ||
                    librarySegment != LibrarySegmentPolicy.Segment.FAVORITES
                ) {
                    return@launch
                }
                favorites.forEach { fav ->
                    container.chaseUpdates.seedIfAbsent(fav.seriesId, fav.episodeCount)
                }
                val historyMap = repo.recentHistory().associateBy { it.seriesId }
                // 追更分段已撤；收藏卡「更新」角标仅用本地游标，不打云端 chase_book
                val chaseIds = emptySet<String>()
                if (libraryLayoutList) {
                    val rows = favorites.map { fav ->
                        favoriteClassicRow(fav, historyMap[fav.seriesId]).copy(
                            selected = fav.seriesId in librarySelectedIds,
                        )
                    }
                    if (token != listGeneration || mode != Mode.LIBRARY ||
                        librarySegment != LibrarySegmentPolicy.Segment.FAVORITES
                    ) {
                        return@launch
                    }
                    val unchanged = keepScroll && rows == libraryItemSnapshot
                    libraryPosterSnapshot = emptyList()
                    libraryItemSnapshot = rows
                    if (!unchanged) {
                        adapter.submit(rows)
                        if (keepScroll) {
                            restoreListScrollPosition(savedScroll)
                        } else {
                            binding.seriesList.scrollToPosition(0)
                        }
                    }
                    binding.emptyView.visibility = if (rows.isEmpty()) View.VISIBLE else View.GONE
                    binding.emptyView.text = libraryEmptyText(R.string.empty_favorites)
                    refreshLibraryEditChrome()
                } else {
                    libraryItemSnapshot = emptyList()
                    val posters = favorites.map { fav ->
                        favoritePosterRow(
                            fav = fav,
                            history = historyMap[fav.seriesId],
                            chaseIds = chaseIds,
                            selected = fav.seriesId in librarySelectedIds,
                        )
                    }
                    val unchanged = keepScroll && posters == libraryPosterSnapshot
                    libraryPosterSnapshot = posters
                    if (token != listGeneration || mode != Mode.LIBRARY ||
                        librarySegment != LibrarySegmentPolicy.Segment.FAVORITES
                    ) {
                        return@launch
                    }
                    if (!unchanged) {
                        adapter.submit(posters)
                        if (keepScroll) {
                            restoreListScrollPosition(savedScroll)
                        } else {
                            binding.seriesList.scrollToPosition(0)
                        }
                    }
                    binding.emptyView.visibility = if (posters.isEmpty()) View.VISIBLE else View.GONE
                    binding.emptyView.text = libraryEmptyText(R.string.empty_favorites)
                    refreshLibraryEditChrome()
                }
            } finally {
                if (token == listGeneration) {
                    applyListLoading(ListLoadingPolicy.Indicator.NONE)
                }
            }
        }
    }

    private fun favoritePosterRow(
        fav: FavoriteEntity,
        history: WatchHistoryEntity?,
        chaseIds: Set<String>,
        selected: Boolean = false,
    ): HomeRow.Poster {
        val total = maxOf(fav.episodeCount, history?.episodeCount ?: 0)
        val localUpdate = ChaseUpdatePolicy.hasUpdate(
            currentEpisodeCount = total,
            lastSerialCount = container.chaseUpdates.lastSerialCount(fav.seriesId),
            seeded = container.chaseUpdates.hasSeed(fav.seriesId),
        )
        return HomeRow.Poster(
            series = Series(
                id = fav.seriesId,
                title = fav.seriesTitle,
                cover = com.hongguo.watch.data.CoverUrls.normalize(fav.cover),
                description = "",
                episodeCount = total,
                source = runCatching { SeriesSource.valueOf(fav.source) }
                    .getOrDefault(SeriesSource.APP),
            ),
            // 收藏区只显示「全X集」，不混入观看历史进度（同步后也不显示「126集/126集」）
            watchedEpisode = null,
            totalEpisodes = total.takeIf { it > 0 },
            hasUpdate = fav.seriesId in chaseIds || localUpdate,
            selected = selected,
        )
    }

    /** 收藏列表模式：点击进详情，不展示历史进度与百分比，只显示「全X集」（对齐三列收藏卡与收藏夹）。 */
    private fun favoriteClassicRow(
        fav: FavoriteEntity,
        history: WatchHistoryEntity?,
    ): HomeRow.Item {
        val total = maxOf(fav.episodeCount, history?.episodeCount ?: 0)
        val meta = ChaseUpdatePolicy.progressLabel(watchedEpisode = null, totalEpisodes = total)
        return HomeRow.Item(
            series = Series(
                id = fav.seriesId,
                title = fav.seriesTitle,
                cover = com.hongguo.watch.data.CoverUrls.normalize(fav.cover),
                description = "",
                episodeCount = total,
                source = runCatching { SeriesSource.valueOf(fav.source) }
                    .getOrDefault(SeriesSource.APP),
            ),
            progressPercent = null,
            watchedEpisode = null,
            totalEpisodes = total.takeIf { it > 0 },
            metaLabel = meta.ifBlank { null },
        )
    }

    private fun refreshFavoritesFilterRow() {
        // 编辑态隐藏全部/收藏夹/编辑芯片行，只留全选栏（对齐历史）
        val show = !useLibraryMenu && mode == Mode.LIBRARY &&
            librarySegment == LibrarySegmentPolicy.Segment.FAVORITES &&
            !libraryEditMode
        binding.favoritesFilterRow.visibility = if (show) View.VISIBLE else View.GONE
        if (show) styleFavoritesFilterChips(foldersSelected = false)
    }

    /** 与历史筛选芯片同一套：选中红描边+红字，未选深灰底灰字。 */
    private fun styleFavoritesFilterChips(foldersSelected: Boolean) {
        fun style(view: TextView, selected: Boolean) {
            view.isSelected = selected
            view.setTextColor(
                ContextCompat.getColor(
                    this,
                    if (selected) R.color.accent else R.color.text_secondary,
                ),
            )
            view.paint.isFakeBoldText = selected
            view.invalidate()
        }
        style(binding.favoritesFilterAll, !foldersSelected)
        style(binding.favoritesFilterFolders, foldersSelected)
        style(binding.favoritesFilterEdit, selected = false)
        binding.favoritesFilterEdit.visibility =
            if (libraryLayoutList) View.GONE else View.VISIBLE
    }

    private fun highlightLibrarySegment(segment: LibrarySegmentPolicy.Segment) {
        val active = ContextCompat.getColor(this, R.color.text_primary)
        val muted = ContextCompat.getColor(this, R.color.text_secondary)
        fun style(view: TextView, selected: Boolean) {
            view.setTextColor(if (selected) active else muted)
            view.setBackgroundResource(
                if (selected) R.drawable.bg_watch_segment else R.drawable.bg_top_tab_idle,
            )
            view.paint.isFakeBoldText = selected
        }
        style(binding.segmentFavorites, segment == LibrarySegmentPolicy.Segment.FAVORITES)
        style(binding.segmentHistory, segment == LibrarySegmentPolicy.Segment.HISTORY)
        style(binding.segmentOffline, segment == LibrarySegmentPolicy.Segment.OFFLINE)
    }

    private fun restoreBrandChrome() = with(binding) {
        brandIcon.visibility = View.VISIBLE
        brandTitle.visibility = View.VISIBLE
        brandTitle.textSize = 15f
        toolbarClock.visibility = View.VISIBLE
        compactLibrarySegment.visibility = View.GONE
        compactLibraryOptions.visibility = View.GONE
        offlineBack.visibility = View.GONE
        offlineStatus.isVisible = false
        emptyView.setCompoundDrawablesRelativeWithIntrinsicBounds(0, 0, 0, 0)
    }

    private fun librarySegmentLabel(segment: LibrarySegmentPolicy.Segment): Int = when (segment) {
        LibrarySegmentPolicy.Segment.FAVORITES -> R.string.segment_favorites
        LibrarySegmentPolicy.Segment.HISTORY -> R.string.segment_history
        LibrarySegmentPolicy.Segment.OFFLINE -> R.string.segment_offline
    }

    private fun updateLibraryHeader() = with(binding) {
        if (mode != Mode.LIBRARY) return@with
        val offline = librarySegment == LibrarySegmentPolicy.Segment.OFFLINE
        val drilled = if (offline) offlineAdapter.currentDrilledGroup() else null
        val history = librarySegment == LibrarySegmentPolicy.Segment.HISTORY
        val picker = roundLayout && drilled == null && !libraryEditMode
        val label = getString(librarySegmentLabel(librarySegment))
        brandIcon.isVisible = false
        offlineBack.isVisible = drilled != null
        brandTitle.isVisible = !picker
        brandTitle.text = drilled?.seriesTitle ?: if (libraryEditMode) label else getString(R.string.tab_library)
        brandTitle.textSize = if (drilled != null) 13f else 15f
        toolbarClock.isVisible = roundLayout || drilled == null
        librarySegmentRow.isVisible = !compactRound && drilled == null && !libraryEditMode
        compactLibrarySegment.isVisible = picker
        compactLibrarySegment.text = label
        compactLibrarySegment.contentDescription = getString(R.string.library_switch_section, label)
        librarySearchToggle.isVisible = !libraryEditMode && drilled == null
        compactLibraryOptions.isVisible = !libraryEditMode && (useLibraryMenu || offline)
        compactLibraryOptions.setImageResource(if (history) R.drawable.ic_library_options else R.drawable.ic_more_vert)
        compactLibraryOptions.contentDescription = getString(R.string.library_options)
        refreshOfflineStatus()
        val emptyIcon = when {
            compactRound || librarySearchOpen -> 0
            offline -> R.drawable.ic_watch_offline
            history -> R.drawable.ic_watch_history
            else -> R.drawable.ic_watch_heart
        }
        emptyView.setCompoundDrawablesRelativeWithIntrinsicBounds(0, emptyIcon, 0, 0)
        compactLibraryOptions.setColorFilter(ContextCompat.getColor(
            this@MainActivity,
            if (history && !historyFilterCriteria.isDefault) R.color.accent else R.color.text_primary,
        ))
        refreshLibrarySearchRowVisibility()
    }

    private fun showCompactLibrarySegments() {
        WatchPanel(this, getString(R.string.library_select_section)).apply {
            LibrarySegmentPolicy.Segment.entries.forEach { segment ->
                option(getString(librarySegmentLabel(segment)), selected = segment == librarySegment) {
                    showLibrary(segment = segment)
                }
            }
            show()
        }
    }

    private fun showCompactLibraryOptions() {
        when (librarySegment) {
            LibrarySegmentPolicy.Segment.OFFLINE -> showOfflineActions()
            else -> {
                WatchPanel(this, getString(librarySegmentLabel(librarySegment))).apply {
                    if (librarySegment == LibrarySegmentPolicy.Segment.HISTORY) {
                        option(getString(R.string.history_filter), selected = !historyFilterCriteria.isDefault) {
                            showHistoryFilterSheet()
                        }
                        option(getString(R.string.library_audio_history_entry)) {
                            openAudiobookHome(AUDIO_CHIP_RECENT)
                        }
                    } else {
                        option(getString(R.string.favorites_folders_title)) {
                            startActivity(Intent(this@MainActivity, FavoritesFoldersActivity::class.java))
                        }
                    }
                    if (selectableLibraryIds().isNotEmpty()) {
                        if (libraryLayoutList) message(getString(R.string.library_list_gesture_hint), sizeSp = 11f)
                        option(getString(R.string.library_edit)) { enterLibraryEditMode() }
                    }
                    show()
                }
            }
        }
    }

    private fun matchesLibrarySearch(title: String): Boolean {
        val q = librarySearchQuery.trim()
        if (q.isEmpty()) return true
        return title.contains(q, ignoreCase = true)
    }

    private fun libraryEmptyText(defaultRes: Int): String = getString(
        when {
            librarySearchQuery.isNotBlank() -> R.string.library_search_empty
            compactRound && defaultRes == R.string.empty_history -> R.string.history_compact_empty
            compactRound && defaultRes == R.string.empty_favorites -> R.string.favorites_compact_empty
            else -> defaultRes
        },
    )

    private fun toggleLibrarySearch() {
        if (mode != Mode.LIBRARY) return
        if (librarySearchOpen) {
            closeLibrarySearch(clearQuery = true)
        } else {
            librarySearchOpen = true
            refreshLibrarySearchRowVisibility()
            binding.librarySearchInput.requestFocus()
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            imm.showSoftInput(binding.librarySearchInput, InputMethodManager.SHOW_IMPLICIT)
        }
    }

    private fun closeLibrarySearch(clearQuery: Boolean) {
        librarySearchOpen = false
        if (clearQuery && librarySearchQuery.isNotEmpty()) {
            librarySearchQuery = ""
            binding.librarySearchInput.setText("")
            if (mode == Mode.LIBRARY) {
                showLibrary(segment = librarySegment)
            }
        }
        refreshLibrarySearchRowVisibility()
        hideKeyboard()
    }

    private fun refreshLibrarySearchRowVisibility() {
        val show = mode == Mode.LIBRARY && librarySearchOpen && !offlineAdapter.isDrilledIn() && !libraryEditMode
        binding.librarySearchRow.visibility = if (show) View.VISIBLE else View.GONE
    }

    private fun applyLibrarySearchQuery(raw: String) {
        librarySearchQuery = raw.trim()
        if (shortWatch) librarySearchOpen = false
        if (mode != Mode.LIBRARY) return
        showLibrary(segment = librarySegment)
    }

    private fun librarySegmentSupportsBatchEdit(): Boolean =
        librarySegment == LibrarySegmentPolicy.Segment.FAVORITES ||
            librarySegment == LibrarySegmentPolicy.Segment.HISTORY ||
            librarySegment == LibrarySegmentPolicy.Segment.OFFLINE

    private fun enterLibraryEditMode(preselect: String? = null) {
        if (!librarySegmentSupportsBatchEdit()) return
        val offlineDrilled = librarySegment == LibrarySegmentPolicy.Segment.OFFLINE &&
            offlineAdapter.isDrilledIn()
        libraryEditMode = true
        updateLibraryHeader()
        librarySelectedIds.clear()
        if (!preselect.isNullOrBlank()) librarySelectedIds += preselect
        adapter.selectionMode = !offlineDrilled && (!libraryLayoutList ||
            librarySegment != LibrarySegmentPolicy.Segment.OFFLINE)
        adapter.swipeActionsEnabled = false
        offlineAdapter.selectionMode = offlineDrilled ||
            (libraryLayoutList && librarySegment == LibrarySegmentPolicy.Segment.OFFLINE)
        if (offlineDrilled) {
            offlineAdapter.selectedEpisodeIds = librarySelectedIds
            offlineAdapter.selectedSeriesIds = emptySet()
        } else {
            offlineAdapter.selectedSeriesIds = librarySelectedIds
            offlineAdapter.selectedEpisodeIds = emptySet()
        }
        when (librarySegment) {
            LibrarySegmentPolicy.Segment.HISTORY ->
                binding.historyFilterChipScroll.visibility = View.GONE
            LibrarySegmentPolicy.Segment.FAVORITES ->
                binding.favoritesFilterRow.visibility = View.GONE
            LibrarySegmentPolicy.Segment.OFFLINE -> Unit
        }
        refreshLibraryEditChrome()
        submitLibrarySelectionRows()
    }

    private fun exitLibraryEditMode(reload: Boolean) {
        val wasEditing = libraryEditMode
        val segment = librarySegment
        libraryEditMode = false
        if (wasEditing) updateLibraryHeader()
        librarySelectedIds.clear()
        adapter.selectionMode = false
        offlineAdapter.selectionMode = false
        offlineAdapter.selectedSeriesIds = emptySet()
        offlineAdapter.selectedEpisodeIds = emptySet()
        adapter.swipeActionsEnabled = mode == Mode.LIBRARY && libraryLayoutList
        binding.libraryEditBar.visibility = View.GONE
        binding.libraryDeleteBar.visibility = View.GONE
        binding.tabBar.isVisible = true
        if (wasEditing && reload && mode == Mode.LIBRARY) {
            when (segment) {
                LibrarySegmentPolicy.Segment.FAVORITES -> {
                    refreshFavoritesFilterRow()
                    loadFavoritesList(fromSwipe = false, preserveScroll = true)
                }
                LibrarySegmentPolicy.Segment.HISTORY -> {
                    binding.historyFilterChipScroll.visibility = if (useLibraryMenu) View.GONE else View.VISIBLE
                    refreshHistoryFilterChips()
                    loadHistoryList(fromSwipe = false, preserveScroll = true)
                }
                LibrarySegmentPolicy.Segment.OFFLINE -> {
                    loadOfflineCacheList(fromSwipe = false, preserveScroll = true)
                }
            }
        }
    }

    private fun refreshLibraryEditChrome() {
        binding.tabBar.isVisible = !libraryEditMode || !librarySegmentSupportsBatchEdit()
        renderAudioMiniBar(container.audiobookPlayer.state.value)
        if (binding.tabBar.isVisible) {
            binding.libraryEditBar.visibility = View.GONE
            binding.libraryDeleteBar.visibility = View.GONE
            return
        }
        binding.libraryEditBar.visibility = View.VISIBLE
        binding.libraryDeleteBar.visibility = View.VISIBLE
        val n = librarySelectedIds.size
        binding.librarySelectedCount.text = getString(R.string.library_selected_count, n)
        val allIds = selectableLibraryIds()
        val allSelected = allIds.isNotEmpty() && librarySelectedIds.containsAll(allIds)
        binding.librarySelectAll.text = getString(
            if (allSelected) R.string.library_deselect_all else R.string.library_select_all,
        )
        binding.libraryDeleteBar.isEnabled = n > 0
        binding.libraryDeleteBar.alpha = if (n > 0) 1f else 0.4f
    }

    private fun toggleLibrarySelection(seriesId: String) {
        if (!libraryEditMode) return
        if (seriesId in librarySelectedIds) librarySelectedIds.remove(seriesId)
        else librarySelectedIds += seriesId
        submitLibrarySelectionRows()
        refreshLibraryEditChrome()
    }

    private fun toggleSelectAllLibrary() {
        if (!libraryEditMode) return
        val allIds = selectableLibraryIds().toList()
        if (librarySelectedIds.containsAll(allIds) && allIds.isNotEmpty()) {
            librarySelectedIds.clear()
        } else {
            librarySelectedIds.clear()
            librarySelectedIds.addAll(allIds)
        }
        submitLibrarySelectionRows()
        refreshLibraryEditChrome()
    }

    private fun selectableLibraryIds(): Set<String> = when {
        librarySegment == LibrarySegmentPolicy.Segment.OFFLINE && offlineAdapter.isDrilledIn() ->
            offlineAdapter.currentDrilledGroup()?.episodes?.map { it.episodeId }?.toSet().orEmpty()
        libraryLayoutList && librarySegment == LibrarySegmentPolicy.Segment.OFFLINE ->
            offlineGroupsSnapshot.map { it.seriesId }.toSet()
        libraryLayoutList -> libraryItemSnapshot.map { it.series.id }.toSet()
        else -> libraryPosterSnapshot.map { it.series.id }.toSet()
    }

    private fun submitLibrarySelectionRows() {
        if (librarySegment == LibrarySegmentPolicy.Segment.OFFLINE && offlineAdapter.isDrilledIn()) {
            offlineAdapter.selectedEpisodeIds = librarySelectedIds
            return
        }
        if (libraryLayoutList && librarySegment == LibrarySegmentPolicy.Segment.OFFLINE) {
            offlineAdapter.selectedSeriesIds = librarySelectedIds
            return
        }
        if (libraryLayoutList) {
            libraryItemSnapshot = libraryItemSnapshot.map { row ->
                row.copy(selected = row.series.id in librarySelectedIds)
            }
            adapter.submit(libraryItemSnapshot)
            return
        }
        if (libraryPosterSnapshot.isEmpty()) return
        val posters = libraryPosterSnapshot.map { row ->
            row.copy(selected = row.series.id in librarySelectedIds)
        }
        libraryPosterSnapshot = posters
        adapter.submit(posters)
    }

    private fun confirmDeleteSelectedLibrary() {
        val ids = librarySelectedIds.toList()
        if (ids.isEmpty()) return
        val segment = librarySegment
        val drilledOffline = if (segment == LibrarySegmentPolicy.Segment.OFFLINE) {
            offlineAdapter.currentDrilledGroup()
        } else {
            null
        }
        val titleRes = when {
            drilledOffline != null -> R.string.offline_episode_batch_delete_confirm_title
            segment == LibrarySegmentPolicy.Segment.HISTORY -> R.string.history_batch_delete_confirm_title
            segment == LibrarySegmentPolicy.Segment.OFFLINE -> R.string.offline_batch_delete_confirm_title
            else -> R.string.library_delete_confirm_title
        }
        val bodyRes = when {
            drilledOffline != null -> R.string.offline_episode_batch_delete_confirm_body
            segment == LibrarySegmentPolicy.Segment.HISTORY -> when {
                container.redfruitAccount.isLoggedIn() && container.redfruitAccount.status.value.autoSyncEnabled ->
                    R.string.history_batch_delete_confirm_body_cloud_sync
                container.redfruitAccount.isLoggedIn() ->
                    R.string.history_batch_delete_confirm_body_logged_in
                else ->
                    R.string.history_batch_delete_confirm_body
            }
            segment == LibrarySegmentPolicy.Segment.OFFLINE -> R.string.offline_batch_delete_confirm_body
            else -> R.string.library_delete_confirm_body
        }
        confirmWatchAction(
            titleRes,
            getString(bodyRes, ids.size),
            R.string.library_delete,
        ) {
            lifecycleScope.launch {
                when {
                    drilledOffline != null -> {
                        ids.forEach { epId ->
                            withContext(Dispatchers.IO) {
                                container.videoCache.remove(drilledOffline.seriesId, epId)
                            }
                        }
                    }
                    segment == LibrarySegmentPolicy.Segment.HISTORY -> {
                        ids.forEach { id ->
                            withContext(Dispatchers.IO) { repo.deleteHistory(id) }
                        }
                    }
                    segment == LibrarySegmentPolicy.Segment.OFFLINE -> {
                        container.downloads.cancel { it.request.seriesId in ids }
                        ids.forEach { id ->
                            withContext(Dispatchers.IO) {
                                container.videoCache.removeSeries(id)
                            }
                        }
                    }
                    else -> {
                        ids.forEach { id ->
                            repo.removeFavorite(id)
                            container.chaseUpdates.clear(id)
                        }
                    }
                }
                val toastRes = if (drilledOffline != null) {
                    R.string.offline_episode_deleted_count
                } else {
                    R.string.library_deleted_count
                }
                Toast.makeText(
                    this@MainActivity,
                    getString(toastRes, ids.size),
                    Toast.LENGTH_SHORT,
                ).show()
                exitLibraryEditMode(reload = true)
            }
        }
    }

    private fun openSeries(series: Series) {
        lifecycleScope.launch {
            if (container.timeLock.isBlocked()) {
                TimeLockGate.showLockDialog(this@MainActivity, container.timeLock)
                return@launch
            }
            // 打开即对齐本地 last_serial_count，清掉「更新」角标（官方打开追更项同理）。
            val total = series.episodeCount.takeIf { it > 0 }
                ?: repo.favorites().firstOrNull { it.seriesId == series.id }?.episodeCount
                ?: 0
            container.chaseUpdates.markSeen(series.id, total)
            // 历史：点封面/标题进详情；「续」走 resumeHistorySeries
            startActivity(
                Intent(this@MainActivity, DetailActivity::class.java).apply {
                    putExtra(DetailActivity.EXTRA_SERIES_ID, series.id)
                    putExtra(DetailActivity.EXTRA_SERIES_TITLE, series.title)
                    putExtra(DetailActivity.EXTRA_COVER, series.cover)
                    putExtra(DetailActivity.EXTRA_INTRO, series.description)
                    putExtra(DetailActivity.EXTRA_SOURCE, series.source.name)
                    series.rankReservation?.let { reservation ->
                        putExtra(DetailActivity.EXTRA_EXPLICITLY_UPCOMING, true)
                        putExtra(DetailActivity.EXTRA_SUBSCRIBE_ITEM_ID, reservation.itemId)
                        reservation.itemType?.let { putExtra(DetailActivity.EXTRA_SUBSCRIBE_ITEM_TYPE, it) }
                        putExtra(DetailActivity.EXTRA_UPCOMING_HINT, reservation.hint)
                    }
                    putStringArrayListExtra(
                        DetailActivity.EXTRA_TAGS,
                        ArrayList(series.tags),
                    )
                },
            )
        }
    }

    private fun resumeHistorySeries(series: Series) {
        lifecycleScope.launch {
            if (container.timeLock.isBlocked()) {
                TimeLockGate.showLockDialog(this@MainActivity, container.timeLock)
                return@launch
            }
            val history = repo.historyFor(series.id)
            startActivity(
                Intent(this@MainActivity, PlayerActivity::class.java).apply {
                    putExtra(PlayerActivity.EXTRA_SERIES_ID, series.id)
                    putExtra(PlayerActivity.EXTRA_SERIES_TITLE, series.title)
                    putExtra(PlayerActivity.EXTRA_COVER, series.cover)
                    putExtra(PlayerActivity.EXTRA_SOURCE, series.source.name)
                    if (history != null) {
                        putExtra(PlayerActivity.EXTRA_EPISODE_ID, history.episodeId)
                        putExtra(PlayerActivity.EXTRA_EPISODE_NUMBER, history.episodeNumber)
                        putExtra(
                            PlayerActivity.EXTRA_START_POSITION_MS,
                            repo.resumePositionMs(history),
                        )
                    }
                },
            )
        }
    }

    private fun highlightBottomTabs(home: Boolean = false, library: Boolean = false, mine: Boolean = false) {
        binding.tabHome.isSelected = home
        binding.tabLibrary.isSelected = library
        binding.tabSettings.isSelected = mine
        binding.tabHome.paint.isFakeBoldText = home
        binding.tabLibrary.paint.isFakeBoldText = library
        binding.tabSettings.paint.isFakeBoldText = mine
    }

    private fun hideKeyboard() {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        imm.hideSoftInputFromWindow(binding.searchInput.windowToken, 0)
        binding.searchInput.clearFocus()
    }

    private enum class Mode { HOME, LIBRARY, MINE }

    private fun requestedLibrarySegment(intent: Intent): LibrarySegmentPolicy.Segment =
        LibrarySegmentPolicy.Segment.entries.firstOrNull {
            it.name == intent.getStringExtra(EXTRA_OPEN_LIBRARY_SEGMENT)
        } ?: LibrarySegmentPolicy.Segment.FAVORITES

    /**
     * 进程首次创建且非系统恢复时盖 [SplashActivity]；门闩每进程只消费一次。
     */
    private fun maybeShowColdStartSplash(savedInstanceState: Bundle?) {
        if (savedInstanceState != null) return
        if (!SplashGate.consumeColdSplash()) return
        startActivity(
            Intent(this, SplashActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NO_ANIMATION),
        )
        @Suppress("DEPRECATION")
        overridePendingTransition(0, 0)
    }

    companion object {
        const val EXTRA_OPEN_LIBRARY_OFFLINE = "open_library_offline"
        const val EXTRA_OPEN_LIBRARY_SEGMENT = "open_library_segment"
        private const val STATE_MODE = "mode"
        private const val STATE_HOME_NAV = "homeNav"
        private const val STATE_CATEGORY = "selectedCategory"
        private const val STATE_LIBRARY = "showLibrary"
        private const val STATE_LIBRARY_SEGMENT = "librarySegment"
        private const val STATE_SEARCH = "searchQuery"
        private const val SEARCH_CHIP_AI = "ai_search"
        private const val SEARCH_CHIP_XIAOGUO = "xiaoguo"
        private const val SEARCH_CHIP_ALL = "all"
        private const val SEARCH_CHIP_SHORT = "short"
        private const val SEARCH_CHIP_COMIC = "comic"
        private const val SEARCH_CHIP_AI_COMIC = "ai_comic"
        private const val SEARCH_CHIP_AUDIO = "audio"
        private const val SEARCH_CHIP_NOVEL = "novel"
        private const val SEARCH_CHIP_ROMANCE = "romance"
        private const val SEARCH_CHIP_COSTUME = "costume"
        private const val AUDIO_CHIP_RECOMMEND = "recommend"
        private const val AUDIO_CHIP_LOCAL_BOOKS = "local_books"
        private const val AUDIO_CHIP_RECENT = "recent"
        private const val AUDIO_CHIP_OFFLINE = "offline"
        private const val AUDIO_CHIP_SUSPENSE = "suspense"
        private const val AUDIO_CHIP_FANTASY = "fantasy"
        private const val AUDIO_CHIP_REBIRTH = "rebirth"
        private const val AUDIO_CHIP_URBAN = "urban"
        private const val AUDIO_CHIP_CROSSTALK = "crosstalk"
    }
}
