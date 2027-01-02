package com.hongguo.watch.ui

import android.Manifest
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.view.doOnLayout
import androidx.core.view.isVisible
import androidx.core.view.updateLayoutParams
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import coil.load
import coil.transform.RoundedCornersTransformation
import com.google.android.material.button.MaterialButton
import com.hongguo.watch.HongguoWatchApp
import com.hongguo.watch.R
import com.hongguo.watch.data.ChaseUpdatePolicy
import com.hongguo.watch.data.ContentRepository
import com.hongguo.watch.data.CoverUrls
import com.hongguo.watch.data.ReservationNotificationCenter
import com.hongguo.watch.data.cache.DownloadStatus
import com.hongguo.watch.data.cache.VideoCacheRequest
import com.hongguo.watch.data.db.WatchHistoryEntity
import com.hongguo.watch.data.model.Episode
import com.hongguo.watch.data.model.SeriesSource
import com.hongguo.watch.data.redfruit.RedfruitCloudLibrary
import com.hongguo.watch.databinding.ActivityDetailBinding
import com.hongguo.watch.player.PanelTouchTrace
import com.hongguo.watch.player.WatchDecodePolicy
import com.hongguo.watch.upstream.UpstreamRoutes
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class DetailActivity : WatchDisplayActivity() {
    private lateinit var binding: ActivityDetailBinding
    private lateinit var toolbarClock: WatchToolbarClock
    private lateinit var adapter: EpisodeAdapter
    private lateinit var relatedAdapter: SeriesListAdapter
    private var relatedById = emptyMap<String, com.hongguo.watch.data.model.RelatedWork>()
    private var explicitlyUpcoming = false
    private var subscribeItemId: String = ""
    private var subscribeItemType: Int = RedfruitCloudLibrary.DEFAULT_SUBSCRIBE_ITEM_TYPE
    private var upcomingHint: String = ""
    private var reserved = false
    private var reserveBusy = false

    private val requestReserveNotifyPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (!granted) {
            Toast.makeText(this, R.string.settings_reservation_permission_denied, Toast.LENGTH_SHORT).show()
        }
    }

    private val container get() = (application as HongguoWatchApp).container
    private val repo get() = container.repository
    private val videoCache get() = container.videoCache
    private val offlineDanmaku get() = container.offlineDanmaku
    private var compactDetail = false

    private var seriesId: String = ""
    private var seriesTitle: String = ""
    private var cover: String = ""
    private var synopsisText: String = ""
    private var synopsisExpanded = false
    private var synopsisExpandable = false
    private var source: SeriesSource = SeriesSource.APP
    private var episodeCount: Int = 0
    private var episodes: List<Episode> = emptyList()
    private var resumeEpisodeId: String? = null
    private var resumePositionMs: Long = 0L
    private var favorited = false
    /** 官方社交收藏人数；0=未知，按钮只显示「收藏」。 */
    private var collectCount: Long = 0L
    private var ascending = true
    private var episodesExpanded = false
    private var selectedRangeIndex = 0
    private var episodePages: List<EpisodeExpandPolicy.Page> = emptyList()
    private var incomingTags: List<String> = emptyList()

    /** 详情页手动下载：多选模式。 */
    private var downloadSelectMode = false
    private var downloadWithDanmaku = true
    private val includeDanmaku: Boolean
        get() = downloadWithDanmaku && UpstreamRoutes.isEnabled("video.danmaku")
    private val downloadChecked = linkedSetOf<String>()
    private val downloads get() = container.downloads
    private var downloadEnqueueJob: Job? = null

    private lateinit var reviewAdapter: EpisodeCommentAdapter
    private var reviewsJob: Job? = null
    private var relatedJob: Job? = null
    private var originalJob: Job? = null
    private var originalLookupJob: Job? = null
    private var reviewsNextCursor: String = ""
    private var reviewsHasMore: Boolean = false
    private var reviewsLoading: Boolean = false
    private var reviewsLoadedOnce: Boolean = false
    private val discussion by lazy { DiscussionPanel(binding.discussion, binding.discussionImage) }
    private var reviewsTotalCount: Long = 0L
    private var reviewsFromEpisodeFallback: Boolean = false
    private var reviewsLoadedWithoutEpisodes: Boolean = false
    private var detailRatingText: String = ""
    private var detailHeatText: String = ""
    private val redfruitAccount get() = container.redfruitAccount

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityDetailBinding.inflate(layoutInflater)
        setContentView(binding.root)
        if (WatchUi.isCompactWatch(this)) WatchUi.applyImmersive(this)
        applyDetailInsets()
        compactDetail = WatchUi.useRoundLayout(this) || WatchUi.availableWidthDp(this) < 256
        if (compactDetail) configureCompactDetail()
        toolbarClock = WatchToolbarClock(this, binding.toolbarClock)

        seriesId = intent.getStringExtra(EXTRA_SERIES_ID).orEmpty()
        explicitlyUpcoming = intent.getBooleanExtra(EXTRA_EXPLICITLY_UPCOMING, false)
        seriesTitle = intent.getStringExtra(EXTRA_SERIES_TITLE).orEmpty()
        cover = intent.getStringExtra(EXTRA_COVER).orEmpty()
        incomingTags = intent.getStringArrayListExtra(EXTRA_TAGS).orEmpty()
        source = runCatching {
            SeriesSource.valueOf(intent.getStringExtra(EXTRA_SOURCE) ?: SeriesSource.APP.name)
        }.getOrDefault(SeriesSource.APP)

        binding.seriesTitle.text = seriesTitle
        binding.pageTitle.text = getString(R.string.detail_title)
        renderSynopsis(intent.getStringExtra(EXTRA_INTRO).orEmpty())
        bindCover(cover)
        bindTags(incomingTags)
        bindHeatAndRating(incomingTags)
        collectCount = collectCountFromTags(incomingTags)
        binding.cover.contentDescription = getString(R.string.cover_preview_action)
        binding.cover.setOnClickListener { showCoverPreview() }
        binding.seriesIntro.setOnClickListener { toggleSynopsisExpansion() }

        binding.backButton.setOnClickListener {
            onBackPressedDispatcher.onBackPressed()
        }
        onBackPressedDispatcher.addCallback(
            this,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    when {
                        binding.discussionImage.root.visibility == View.VISIBLE -> discussion.closeImage()
                        binding.discussion.root.visibility == View.VISIBLE -> closeReviewsSheet()
                        downloadSelectMode -> exitDownloadSelectMode()
                        else -> {
                            isEnabled = false
                            onBackPressedDispatcher.onBackPressed()
                            isEnabled = true
                        }
                    }
                }
            },
        )
        if (explicitlyUpcoming) {
            subscribeItemId = intent.getStringExtra(EXTRA_SUBSCRIBE_ITEM_ID).orEmpty().ifBlank { seriesId }
            subscribeItemType = intent.getIntExtra(
                EXTRA_SUBSCRIBE_ITEM_TYPE,
                RedfruitCloudLibrary.DEFAULT_SUBSCRIBE_ITEM_TYPE,
            )
            upcomingHint = intent.getStringExtra(EXTRA_UPCOMING_HINT).orEmpty()
            reserved = intent.getBooleanExtra(EXTRA_RESERVED, false) ||
                container.reservationMonitor.isTracked(seriesId)
            binding.playNowButton.isVisible = false
            binding.episodeSummary.isVisible = false
            binding.detailActions.isVisible = false
            (binding.episodesLabel.parent as View).isVisible = false
            (binding.episodeGrid.parent as View).isVisible = false
            binding.upcomingNotice.isVisible = true
            binding.upcomingNotice.text = upcomingHint.ifBlank { getString(R.string.detail_upcoming_hint) }
            binding.reserveAction.isVisible = seriesId.isNotBlank()
            renderReserveAction()
            binding.reserveAction.setOnClickListener { toggleUpcomingReservation() }
            if (WatchUi.useRoundLayout(this)) {
                binding.detailScroll.useWatchScroll(binding.detailRoot, cards = true, fixed = setOf(binding.seriesIntro))
            } else binding.detailScroll.useRectangularScroll(fixed = setOf(binding.seriesIntro))
            if (seriesId.isNotBlank()) {
                launchOriginalNovelLookup(null)
            }
            return
        }
        binding.favoriteAction.setOnClickListener { toggleFavorite() }
        binding.errorView.setOnClickListener {
            if (downloadSelectMode) exitDownloadSelectMode()
            loadDetail()
        }
        binding.reviewsAction.setOnClickListener { openReviewsSheet() }
        binding.reviewsAction.contentDescription = getString(R.string.cd_series_reviews)
        binding.reviewsScrim.setOnClickListener { closeReviewsSheet() }
        binding.cacheAction.setOnClickListener {
            if (downloadSelectMode) exitDownloadSelectMode() else enterDownloadSelectMode()
        }
        binding.downloadRangeButton.setOnClickListener { enqueueDownload(mode = DownloadEnqueueMode.CURRENT_RANGE) }
        binding.downloadSelectRangeButton.setOnClickListener { toggleCurrentRangeSelection() }
        binding.downloadSeasonButton.setOnClickListener { enqueueDownload(mode = DownloadEnqueueMode.FULL_SEASON) }
        binding.downloadSelectedButton.setOnClickListener { enqueueDownload(mode = DownloadEnqueueMode.CHECKED) }
        binding.downloadCancelButton.setOnClickListener { exitDownloadSelectMode() }
        binding.downloadDanmakuToggle.setOnClickListener { toggleDownloadWithDanmaku() }
        binding.downloadActiveBanner.setOnClickListener { DownloadsActivity.open(this, seriesId) }
        observeDownloads()
        lifecycleScope.launch {
            downloadWithDanmaku = container.settings.downloadWithDanmakuNow()
            refreshDownloadDanmakuToggle()
        }
        binding.playNowButton.setOnClickListener {
            if (downloadSelectMode) {
                Toast.makeText(this, R.string.download_hint, Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            playPrimary()
        }
        binding.continueButton.setOnClickListener {
            if (downloadSelectMode) {
                Toast.makeText(this, R.string.download_hint, Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            playPrimary(resumePreferred = true)
        }
        binding.orderToggle.setOnClickListener {
            ascending = !ascending
            binding.orderToggle.text = getString(
                if (ascending) R.string.episode_order_asc else R.string.episode_order_desc,
            )
            submitEpisodes()
        }
        binding.expandToggle.setOnClickListener { toggleEpisodeExpand() }

        adapter = EpisodeAdapter { episode ->
            if (downloadSelectMode) {
                toggleDownloadCheck(episode)
            } else {
                openPlayer(episode, resume = false)
            }
        }
        binding.episodeGrid.layoutManager =
            LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, false)
        binding.episodeGrid.adapter = adapter
        binding.episodeGrid.itemAnimator = null
        binding.episodeGrid.isNestedScrollingEnabled = false

        relatedAdapter = SeriesListAdapter { series ->
            val related = relatedById[series.id]
            startActivity(
                Intent(this, DetailActivity::class.java).apply {
                    putExtra(EXTRA_SERIES_ID, series.id)
                    putExtra(EXTRA_SERIES_TITLE, series.title)
                    putExtra(EXTRA_COVER, series.cover)
                    putExtra(EXTRA_INTRO, related?.series?.description ?: series.description)
                    putExtra(EXTRA_EXPLICITLY_UPCOMING, related?.explicitlyUpcoming == true)
                    putExtra(EXTRA_SOURCE, series.source.name)
                    putStringArrayListExtra(EXTRA_TAGS, ArrayList(series.tags))
                },
            )
        }
        binding.relatedList.layoutManager = LinearLayoutManager(this)
        binding.relatedList.adapter = relatedAdapter
        binding.relatedList.itemAnimator = null
        val groups = listOf(binding.relatedList)
        val fixed = setOf(binding.seriesIntro, binding.episodeRangeScroll, binding.episodeGrid.parent as View)
        if (WatchUi.useRoundLayout(this)) {
            binding.detailScroll.useWatchScroll(binding.detailRoot, cards = true, roundGroups = groups, fixed = fixed)
        } else binding.detailScroll.useRectangularScroll(groups = groups, fixed = fixed)

        reviewAdapter = EpisodeCommentAdapter(
            onImageClick = discussion::openImage,
            onLikeClick = { comment -> toggleReviewDigg(comment, like = true) },
            onDislikeClick = { comment -> toggleReviewDigg(comment, like = false) },
            onFooterRetry = { loadReviews(append = true) },
        )
        discussion.bind(
            reviewAdapter, R.string.cd_series_reviews_close, R.string.series_reviews_empty,
            onClose = ::closeReviewsSheet,
            retry = { loadReviews(append = false, force = true) },
            nextPage = { if (reviewsHasMore && !reviewsLoading) loadReviews(append = true) },
        )
        updateReviewsSheetTitle()
        loadDetail()
    }

    private fun applyDetailInsets() {
        WatchUi.applySafePadding(
            binding.detailRoot, topChrome = binding.detailToolbar, scrollBodies = listOf(binding.detailScroll),
        )
    }

    private fun configureCompactDetail() {
        val round = WatchUi.useRoundLayout(this)
        val square = WatchUi.isRectangularWatch(this)
        binding.toolbarClock.isVisible = round || square
        binding.cover.layoutParams = LinearLayout.LayoutParams(WatchUi.dp(this, 39f), WatchUi.dp(this, 52f))
        binding.seriesTitle.textSize = 13f
        binding.episodesMeta.textSize = 10f
        binding.detailFavoriteCount.textSize = 10f
        val available = WatchUi.availableWidthDp(this)
        val actions = listOf(binding.cacheAction, binding.reviewsAction, binding.favoriteAction)
        // 小方表也收紧首屏间距，给靠近下方圆角的选集和排序按钮让出空间。
        if (round || (square && WatchUi.hasShortViewport(this))) {
            binding.playNowButton.updateLayoutParams<LinearLayout.LayoutParams> {
                topMargin = WatchUi.dp(this@DetailActivity, 4f)
                height = WatchUi.dp(this@DetailActivity, if (round) 35f else 36f)
            }
            binding.detailActions.updateLayoutParams<LinearLayout.LayoutParams> {
                topMargin = WatchUi.dp(this@DetailActivity, 4f)
            }
            binding.episodeSummary.updateLayoutParams<LinearLayout.LayoutParams> {
                topMargin = WatchUi.dp(this@DetailActivity, 2f)
            }
            if (square) {
                binding.ratingText.includeFontPadding = false
                binding.heatText.includeFontPadding = false
                binding.seriesIntro.includeFontPadding = false
            }
        }
        if (round) {
            actions.forEach { action ->
                action.icon = null
                action.updateLayoutParams { height = WatchUi.dp(this@DetailActivity, 31f) }
            }
        } else if (available < 206) {
            actions.forEach { action ->
                action.iconGravity = MaterialButton.ICON_GRAVITY_TEXT_TOP
                action.iconPadding = WatchUi.dp(this, 2f)
                action.minHeight = WatchUi.dp(this, 42f)
            }
        }
        if (available < 220) {
            val inset = WatchUi.dp(this, 5f)
            binding.downloadBar.setPadding(inset, inset, inset, inset)
            binding.downloadPanelTitle.textSize = 11f
            binding.downloadDanmakuToggle.setPadding(inset, 0, inset, 0)
            binding.downloadSelectedButton.updateLayoutParams { height = WatchUi.dp(this@DetailActivity, 33f) }
        }
        if (available < 180) {
            // 圆屏上优先完整显示片名和集数，次要信息紧跟选集。
            val content = binding.detailContent
            listOf(binding.detailStats, binding.detailFavoriteCount).forEach { row ->
                (row.parent as ViewGroup).removeView(row)
                row.layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = WatchUi.dp(this@DetailActivity, 3f) }
                content.addView(row, content.indexOfChild(binding.tagRow))
            }
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && WatchUi.isCompactWatch(this)) WatchUi.applyImmersive(this)
    }

    override fun onResume() {
        super.onResume()
        binding.reviewsAction.isVisible = UpstreamRoutes.isEnabled("video.comments")
        binding.downloadDanmakuToggle.isVisible = UpstreamRoutes.isEnabled("video.danmaku")
        if (recreateForDisplaySizeChange()) return
        if (WatchUi.isCompactWatch(this)) WatchUi.applyImmersive(this)
        applyDetailInsets()
        TimeLockGate.enforceIfBlocked(this, container.timeLock)
        if (explicitlyUpcoming) return
        lifecycleScope.launch {
            // 从播放页返回时重读本地历史，续播芯片/选中集才跟最新进度对齐。
            refreshResumeProgress()
            refreshFavoriteUi()
            refreshDownloadChrome()
        }
    }

    private fun loadDetail() {
        relatedJob?.cancel()
        originalJob?.cancel()
        originalLookupJob?.cancel()
        binding.originalNovelCard.isVisible = false
        binding.relatedLabel.isVisible = false
        binding.relatedList.isVisible = false
        binding.loading.visibility = View.VISIBLE
        binding.errorView.isVisible = false
        binding.errorView.setText(R.string.watch_retry_details)
        binding.playNowButton.isVisible = true
        binding.playNowButton.isEnabled = false
        binding.playNowButton.setText(R.string.loading)
        binding.cacheAction.isEnabled = false
        lifecycleScope.launch {
            try {
                val detail = repo.detail(seriesId)
                seriesTitle = detail.series.title
                cover = detail.series.cover
                episodeCount = detail.series.episodeCount
                if (detail.series.collectCount > 0L) {
                    collectCount = detail.series.collectCount
                }
                binding.seriesTitle.text = detail.series.title
                bindCover(cover)
                val intro = detail.series.description.ifBlank { synopsisText }
                renderSynopsis(intro)
                val tags = (incomingTags + detail.series.tags).distinct().filter { it.isNotBlank() }
                if (collectCount <= 0L) {
                    collectCount = collectCountFromTags(tags)
                }
                detailRatingText = detail.series.ratingText
                detailHeatText = detail.series.heatText
                bindTags(tags)
                bindHeatAndRating(tags)
                episodes = detail.episodes
                // 若用户在剧集尚未加载完时抢先点开了剧评且结果为空，待拿到首集 ID 后再补一次兜底集评；
                // 正常情况下不打断已打开的剧评。
                val reopenReviewsForFallback =
                    binding.discussion.root.visibility == View.VISIBLE &&
                        reviewsLoadedWithoutEpisodes &&
                        reviewAdapter.commentCount() == 0 &&
                        episodes.isNotEmpty()
                if (!reopenReviewsForFallback && binding.discussion.root.visibility != View.VISIBLE) {
                    repo.clearSeriesReviewsFor(seriesId)
                    resetReviewsState()
                } else if (reopenReviewsForFallback) {
                    repo.clearSeriesReviewsFor(seriesId)
                    reviewsLoadedOnce = false
                    loadReviews(append = false, force = true)
                }
                val total = ContentRepository.episodeTotal(episodeCount, episodes.size)
                binding.episodesLabel.text = when {
                    episodes.size < total -> getString(R.string.watch_available_episodes, episodes.size, total)
                    compactDetail -> getString(R.string.detail_episodes_count_compact, episodes.size)
                    else -> getString(R.string.episodes_with_total, episodes.size)
                }
                binding.episodesMeta.text = if (total > 0) getString(R.string.episodes_count, total) else ""
                episodePages = EpisodeExpandPolicy.pages(episodes)
                val history = repo.historyFor(seriesId)
                applyResumeHistory(history, updateRange = true)
                binding.expandToggle.visibility =
                    if (EpisodeExpandPolicy.shouldShowExpand(episodes.size)) View.VISIBLE else View.GONE
                if (!EpisodeExpandPolicy.shouldShowExpand(episodes.size)) {
                    episodesExpanded = false
                }
                applyEpisodeLayout()
                submitEpisodes()
                scrollEpisodesToResume()
                refreshFavoriteUi()
                refreshDownloadChrome()
                if (favorited) {
                    repo.refreshFavoriteMetadata(
                        seriesId = seriesId,
                        seriesTitle = seriesTitle,
                        cover = cover,
                        source = source,
                        episodeCount = total,
                    )
                }
                bindOriginalNovel(detail.originalNovel)
                launchOriginalNovelLookup(detail.originalNovel)
                relatedJob = lifecycleScope.launch { loadRelated() }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                android.util.Log.w("DetailActivity", "Failed to load series details", failure)
                binding.errorView.isVisible = true
            } finally {
                val playable = episodes.isNotEmpty()
                val partial = playable && episodes.size < episodeCount
                if (partial) binding.errorView.setText(R.string.watch_incomplete)
                binding.errorView.isVisible = !playable || partial || binding.errorView.isVisible
                binding.playNowButton.isVisible = playable
                if (playable && binding.playNowButton.text == getString(R.string.loading)) {
                    binding.playNowButton.setText(R.string.play_now)
                }
                binding.playNowButton.isEnabled = playable
                binding.cacheAction.isEnabled = playable
                binding.cacheAction.alpha = if (playable) 1f else 0.45f
                binding.loading.visibility = View.GONE
            }
        }
    }

    /** 从 Room 重载本剧观看进度，供返回详情 / 初次 loadDetail 共用。 */
    private suspend fun refreshResumeProgress() {
        if (seriesId.isBlank() || episodes.isEmpty()) return
        val history = repo.historyFor(seriesId)
        val previousEpisodeId = resumeEpisodeId
        val previousPosition = resumePositionMs
        applyResumeHistory(history, updateRange = false)
        submitEpisodes()
        if (resumeEpisodeId != previousEpisodeId || resumePositionMs != previousPosition) {
            scrollEpisodesToResume()
        }
    }

    private fun applyResumeHistory(
        history: WatchHistoryEntity?,
        updateRange: Boolean,
    ) {
        val previousId = resumeEpisodeId
        val resume = history?.let { DetailResumePolicy.resumeEpisode(episodes, it.episodeId, it.episodeNumber) }
        resumeEpisodeId = resume?.id
        resumePositionMs = if (resume != null) repo.resumePositionMs(history) else 0L
        // 手动切过分段后，普通的息屏/返回前台不应把页面抢回历史分段。
        if ((updateRange || previousId != resumeEpisodeId) && episodePages.isNotEmpty()) {
            selectedRangeIndex = EpisodeExpandPolicy.pageIndexForEpisode(resume?.number ?: 0, episodePages)
            if (episodesExpanded) renderEpisodeRanges()
        }
        if (history != null && resume != null) {
            if (compactDetail || WatchUi.isCompactWatch(this)) {
                binding.playNowButton.text = getString(R.string.detail_resume_episode, resume.number)
            } else {
                binding.playNowButton.setText(R.string.play_now)
                binding.continueButton.visibility = View.VISIBLE
                binding.continueButton.text = DetailResumePolicy.continueButtonText(
                    continueLabel = getString(R.string.continue_watch),
                    episodeNumber = resume.number,
                    percent = HistoryFilterPolicy.coverProgressPercent(
                        history.copy(episodeNumber = resume.number),
                        ContentRepository.episodeTotal(episodeCount, episodes.size).takeIf { it > 0 },
                    )?.takeIf { it > 0 },
                    progressMeta = { ep, pct -> getString(R.string.progress_meta, ep, pct) },
                )
            }
        } else {
            val first = episodes.firstOrNull()?.number ?: 1
            binding.playNowButton.text = if (first > 1) {
                getString(R.string.watch_play_episode, first)
            } else getString(R.string.play_now)
            binding.continueButton.visibility = View.GONE
            binding.continueButton.text = getString(R.string.continue_watch)
        }
    }

    private fun toggleEpisodeExpand() {
        episodesExpanded = !episodesExpanded
        applyEpisodeLayout()
        refreshDownloadChrome()
        submitEpisodes()
        if (!episodesExpanded) {
            scrollEpisodesToResume()
        }
    }

    private fun applyEpisodeLayout() {
        val canExpand = EpisodeExpandPolicy.shouldShowExpand(episodes.size)
        binding.expandToggle.visibility = if (canExpand) View.VISIBLE else View.GONE
        binding.expandToggle.text = getString(
            if (episodesExpanded) R.string.episode_collapse else R.string.episode_expand,
        )
        if (episodesExpanded && canExpand) {
            val widthDp = WatchUi.availableWidthDp(this)
            val span = EpisodeExpandPolicy.spanCount(widthDp)
            binding.episodeGrid.layoutManager = GridLayoutManager(this, span)
            binding.episodeRangeScroll.visibility = View.VISIBLE
            renderEpisodeRanges()
        } else {
            binding.episodeGrid.layoutManager =
                LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, false)
            binding.episodeRangeScroll.visibility = View.GONE
        }
    }

    private fun renderEpisodeRanges() {
        binding.episodeRangeRow.removeAllViews()
        if (episodePages.isEmpty()) return
        selectedRangeIndex = selectedRangeIndex.coerceIn(0, episodePages.lastIndex)
        val padH = WatchUi.dp(this, 8f)
        val padV = WatchUi.dp(this, 4f)
        val gap = WatchUi.dp(this, 4f)
        episodePages.forEachIndexed { index, page ->
            val chip = TextView(this).apply {
                text = getString(R.string.episode_range, page.startNumber, page.endNumber)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                includeFontPadding = false
                setPadding(padH, padV, padH, padV)
                setTextColor(
                    ContextCompat.getColor(
                        this@DetailActivity,
                        if (index == selectedRangeIndex) R.color.text_primary else R.color.text_secondary,
                    ),
                )
                background = ContextCompat.getDrawable(
                    this@DetailActivity,
                    if (index == selectedRangeIndex) R.drawable.bg_top_tab_active else R.drawable.bg_top_tab_idle,
                )
                setOnClickListener {
                    // 分段芯片只负责翻页；勾选/下载用「选本段」「下本段」，避免点芯片误取消勾选
                    if (selectedRangeIndex != index) {
                        selectedRangeIndex = index
                        renderEpisodeRanges()
                        submitEpisodes()
                        refreshDownloadChrome()
                    }
                }
            }
            val lp = android.widget.LinearLayout.LayoutParams(
                android.widget.LinearLayout.LayoutParams.WRAP_CONTENT,
                android.widget.LinearLayout.LayoutParams.WRAP_CONTENT,
            )
            if (index > 0) lp.marginStart = gap
            binding.episodeRangeRow.addView(chip, lp)
        }
    }

    private fun submitEpisodes() {
        val visible = when {
            episodesExpanded && episodePages.isNotEmpty() -> {
                val page = episodePages[selectedRangeIndex.coerceIn(0, episodePages.lastIndex)]
                EpisodeExpandPolicy.visibleEpisodes(page, ascending)
            }
            ascending -> episodes
            else -> episodes.asReversed()
        }
        adapter.submit(
            episodes = visible,
            selectedId = resumeEpisodeId,
            gridMode = episodesExpanded,
            selectionMode = downloadSelectMode,
            checkedIds = downloadChecked.toSet(),
            cacheStates = buildCacheStates(visible),
        )
        refreshDownloadSelectedLabel()
    }

    private fun buildCacheStates(visible: List<Episode>): Map<String, EpisodeCacheUi> {
        if (visible.isEmpty()) return emptyMap()
        val ready = videoCache.snapshot().asSequence()
            .filter { it.seriesId == seriesId && it.ready }
            .map { it.episodeId }
            .toHashSet()
        val queued = downloads.tasks.value.asSequence()
            .filter { it.request.seriesId == seriesId && it.status == DownloadStatus.QUEUED }
            .map { it.request.episodeId }
            .toHashSet()
        val out = HashMap<String, EpisodeCacheUi>(visible.size)
        for (ep in visible) {
            out[ep.id] = when {
                ep.id in ready -> EpisodeCacheUi.READY
                ep.id in queued -> EpisodeCacheUi.CACHING
                else -> EpisodeCacheUi.NONE
            }
        }
        return out
    }

    private fun scrollEpisodesToResume() {
        if (episodesExpanded || downloadSelectMode) return
        val ordered = if (ascending) episodes else episodes.asReversed()
        val index = ordered.indexOfFirst { it.id == resumeEpisodeId }.coerceAtLeast(0)
        binding.episodeGrid.post { binding.episodeGrid.scrollToPosition(index) }
    }

    private fun enterDownloadSelectMode() {
        if (episodes.isEmpty()) {
            Toast.makeText(this, R.string.error_generic, Toast.LENGTH_SHORT).show()
            return
        }
        if (!downloadSelectMode) {
            downloadSelectMode = true
            downloadChecked.clear()
            // 默认展开长剧，露出 1–50 / 51–100 分段，便于按段批量
            if (EpisodeExpandPolicy.shouldShowExpand(episodes.size) && !episodesExpanded) {
                episodesExpanded = true
                applyEpisodeLayout()
            }
        }
        refreshDownloadChrome()
        submitEpisodes()
        binding.downloadBar.doOnLayout { bar ->
            if (downloadSelectMode) binding.detailScroll.smoothScrollTo(0, bar.top)
        }
    }

    private fun exitDownloadSelectMode() {
        downloadSelectMode = false
        downloadChecked.clear()
        refreshDownloadChrome()
        submitEpisodes()
    }

    private fun toggleDownloadCheck(episode: Episode) {
        if (episode.id in downloadChecked) {
            downloadChecked.remove(episode.id)
        } else {
            downloadChecked.add(episode.id)
        }
        submitEpisodes()
    }

    private fun currentEpisodePage(): EpisodeExpandPolicy.Page? {
        if (episodePages.isEmpty()) return null
        return episodePages[selectedRangeIndex.coerceIn(0, episodePages.lastIndex)]
    }

    private fun toggleCurrentRangeSelection() {
        val page = currentEpisodePage() ?: return
        EpisodeExpandPolicy.toggleRangeSelection(downloadChecked, page.ids)
        submitEpisodes()
    }

    private fun refreshDownloadChrome() {
        binding.downloadBar.visibility = if (downloadSelectMode) View.VISIBLE else View.GONE
        binding.downloadHint.visibility = View.GONE
        binding.cacheAction.setTextColor(
            ContextCompat.getColor(
                this,
                if (downloadSelectMode) R.color.accent else R.color.text_primary,
            ),
        )
        binding.cacheAction.setIconTintResource(if (downloadSelectMode) R.color.accent else R.color.text_primary)
        binding.cacheAction.text = getString(R.string.download_action)
        // 至少两段时才显示「选本段 / 下本段」（单段与下全季等价）
        val showRangeBatch = downloadSelectMode &&
            episodesExpanded &&
            episodePages.size > 1
        binding.downloadRangeButton.visibility = if (showRangeBatch) View.VISIBLE else View.GONE
        binding.downloadSelectRangeButton.visibility = if (showRangeBatch) View.VISIBLE else View.GONE
        val seasonLp = binding.downloadSeasonButton.layoutParams
        if (seasonLp is android.widget.LinearLayout.LayoutParams) {
            seasonLp.marginStart = if (showRangeBatch) WatchUi.dp(this, 6f) else 0
            binding.downloadSeasonButton.layoutParams = seasonLp
        }
        refreshDownloadSelectedLabel()
        refreshDownloadDanmakuToggle()
        refreshActiveDownloadBanner()
    }

    private fun refreshActiveDownloadBanner() {
        val tasks = downloads.tasks.value.filter { it.request.seriesId == seriesId }
        binding.downloadActiveBanner.isVisible = downloadSelectMode || tasks.isNotEmpty()
        binding.downloadActiveBanner.text = downloadSummary(tasks, downloads.network.value)
    }

    /** 只观察当前剧。画质弹窗随页面暂停而关闭，未作答的集数可在下载列表中确认。 */
    private fun observeDownloads() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.RESUMED) {
                launch {
                    downloads.tasks.map { tasks -> tasks.filter { it.request.seriesId == seriesId } }
                        .distinctUntilChanged().collect {
                            if (episodes.isNotEmpty()) submitEpisodes()
                            refreshActiveDownloadBanner()
                        }
                }
                launch { downloads.network.collect { refreshActiveDownloadBanner() } }
                launch {
                    downloads.tasks.map { tasks ->
                        tasks.firstOrNull { it.request.seriesId == seriesId && it.status == DownloadStatus.QUALITY }
                    }.distinctUntilChanged().collect { task ->
                        if (task != null) confirmDownloadQuality(task)
                    }
                }
            }
        }
    }

    private fun toggleDownloadWithDanmaku() {
        downloadWithDanmaku = !downloadWithDanmaku
        refreshDownloadDanmakuToggle()
        lifecycleScope.launch {
            container.settings.setDownloadWithDanmaku(downloadWithDanmaku)
        }
    }

    private fun refreshDownloadDanmakuToggle() {
        binding.downloadDanmakuToggle.isSelected = downloadWithDanmaku
        binding.downloadDanmakuToggle.setText(
            if (downloadWithDanmaku) R.string.download_danmaku_chip_on else R.string.download_danmaku_chip_off,
        )
        binding.downloadDanmakuToggle.setTextColor(
            ContextCompat.getColor(
                this,
                if (downloadWithDanmaku) R.color.accent else R.color.text_secondary,
            ),
        )
        binding.downloadDanmakuToggle.paint.isFakeBoldText = downloadWithDanmaku
        binding.downloadDanmakuToggle.invalidate()
    }

    private fun refreshDownloadSelectedLabel() {
        if (!downloadSelectMode) return
        val n = downloadChecked.size
        val page = currentEpisodePage()
        val compact = WatchUi.availableWidthDp(this) < 220
        binding.downloadPanelTitle.text = when {
            compact && page != null && binding.downloadRangeButton.isVisible ->
                getString(R.string.episode_range, page.startNumber, page.endNumber)
            compact -> getString(R.string.download_action)
            n > 0 -> getString(R.string.download_panel_selected, n)
            else -> getString(R.string.download_panel_title)
        }
        binding.downloadSelectedButton.text = if (n > 0) {
            getString(R.string.download_selected_count, n)
        } else {
            getString(R.string.download_selected)
        }
        binding.downloadSelectedButton.alpha = if (n > 0) 1f else 0.55f
        val allSelected = page != null && page.episodes.all { it.id in downloadChecked }
        binding.downloadSelectRangeButton.isSelected = allSelected
        binding.downloadSelectRangeButton.contentDescription = if (allSelected) {
            getString(R.string.watch_clear_range)
        } else null
        if (!compact && page != null && binding.downloadRangeButton.isVisible) {
            binding.downloadRangeButton.text =
                getString(R.string.download_range_labeled, page.startNumber, page.endNumber)
            binding.downloadSelectRangeButton.text =
                getString(R.string.download_select_range_labeled, page.startNumber, page.endNumber)
        } else {
            binding.downloadRangeButton.setText(R.string.download_range)
            binding.downloadSelectRangeButton.setText(R.string.download_select_range)
        }
        if (allSelected) binding.downloadSelectRangeButton.setText(R.string.watch_range_selected)
    }

    private enum class DownloadEnqueueMode {
        CHECKED,
        FULL_SEASON,
        CURRENT_RANGE,
    }

    /**
     * 用户发起下载：勾选分集、当前分段或全季。不会自动边播边缓存。
     */
    private fun enqueueDownload(mode: DownloadEnqueueMode) {
        if (episodes.isEmpty()) {
            Toast.makeText(this, R.string.error_generic, Toast.LENGTH_SHORT).show()
            return
        }
        val targets = when (mode) {
            DownloadEnqueueMode.FULL_SEASON -> episodes
            DownloadEnqueueMode.CURRENT_RANGE -> currentEpisodePage()?.episodes.orEmpty()
            DownloadEnqueueMode.CHECKED -> episodes.filter { it.id in downloadChecked }
        }
        if (targets.isEmpty()) {
            Toast.makeText(this, R.string.download_none_selected, Toast.LENGTH_SHORT).show()
            return
        }
        val queuedIds = downloads.tasks.value.asSequence()
            .filter { it.request.seriesId == seriesId }.map { it.request.episodeId }.toHashSet()
        val readyIds = videoCache.listReady().asSequence()
            .filter { it.seriesId == seriesId }.map { it.episodeId }.toHashSet()
        val pending = targets.filterNot { it.id in readyIds || it.id in queuedIds }
        val missingDanmakuForCached = if (includeDanmaku) {
            targets.filter {
                it.id in readyIds && !offlineDanmaku.store.has(seriesId, it.id)
            }
        } else {
            emptyList()
        }
        if (pending.isEmpty()) {
            if (missingDanmakuForCached.isNotEmpty()) {
                missingDanmakuForCached.forEach { ep ->
                    offlineDanmaku.enqueue(seriesId, ep.id)
                }
                Toast.makeText(
                    this,
                    getString(R.string.download_backfill_danmaku, missingDanmakuForCached.size),
                    Toast.LENGTH_SHORT,
                ).show()
            } else if (targets.any { it.id in queuedIds }) {
                DownloadsActivity.open(this, seriesId)
            } else {
                Toast.makeText(this, R.string.download_all_ready, Toast.LENGTH_SHORT).show()
            }
            submitEpisodes()
            return
        }
        if (downloadEnqueueJob?.isActive == true) {
            Toast.makeText(this, R.string.cache_caching, Toast.LENGTH_SHORT).show()
            return
        }
        downloadEnqueueJob = lifecycleScope.launch {
            if (pending.size > LARGE_BATCH_CONFIRM_THRESHOLD && !confirmLargeBatchDownload(pending.size)) {
                return@launch
            }
            val withDanmaku = includeDanmaku
            val requests = pending.map { VideoCacheRequest(seriesId, it.id, seriesTitle, it.number, cover) }
            // 确认后即使立刻退页也保留本次提交。仅本地读设置和保存队列，网络工作不引用页面。
            val queued = withContext(NonCancellable) {
                val settings = container.settings
                val softDecode = WatchDecodePolicy.resolveSoftDecode(applicationContext, settings.decodePathNow())
                val cap = WatchDecodePolicy.effectiveMaxQuality(applicationContext, settings.maxQualityNow(), softDecode)
                val count = downloads.enqueue(requests, cap, withDanmaku)
                missingDanmakuForCached.forEach { offlineDanmaku.enqueue(seriesId, it.id) }
                count
            }
            ensureActive()
            if (mode != DownloadEnqueueMode.FULL_SEASON) {
                downloadChecked.removeAll(pending.mapTo(hashSetOf()) { it.id })
            }
            val message = when {
                downloads.saveFailed.value -> getString(R.string.download_list_save_failed)
                queued == 0 -> getString(R.string.download_list_title)
                withDanmaku -> getString(R.string.download_queued_with_danmaku, queued)
                else -> getString(R.string.download_queued, queued)
            }
            Toast.makeText(this@DetailActivity, message, Toast.LENGTH_SHORT).show()
            submitEpisodes()
            refreshActiveDownloadBanner()
        }
    }

    private suspend fun confirmLargeBatchDownload(count: Int): Boolean {
        val note = getString(
            if (includeDanmaku) R.string.download_with_danmaku_short else R.string.download_video_only_short,
        )
        return awaitWatchApproval(
            R.string.download_large_batch_title,
            getString(R.string.download_large_batch_message, count, note),
            R.string.download_large_batch_confirm,
            R.string.download_cancel,
            tracePanel = PanelTouchTrace.Panel.DOWNLOAD_BATCH_CONFIRM,
        )
    }

    private fun bindCover(url: String) {
        val radius = resources.displayMetrics.density * 8f
        val coverUrl = CoverUrls.normalize(url).ifBlank { url }
        binding.cover.load(coverUrl.ifBlank { null }) {
            size(216, 288)
            crossfade(false)
            transformations(RoundedCornersTransformation(radius))
            placeholder(R.drawable.bg_cover)
            error(R.drawable.bg_cover)
        }
    }

    private fun renderSynopsis(value: String) {
        val next = value.trim()
        if (next == synopsisText && next.isNotBlank()) return
        synopsisText = next
        synopsisExpanded = false
        synopsisExpandable = false
        binding.seriesIntro.setCompoundDrawablesRelativeWithIntrinsicBounds(0, 0, 0, 0)
        binding.seriesIntro.maxLines = SYNOPSIS_COLLAPSED_LINES
        binding.seriesIntro.ellipsize = android.text.TextUtils.TruncateAt.END
        binding.seriesIntro.text = if (synopsisText.isBlank()) {
            ""
        } else {
            getString(R.string.synopsis_label, synopsisText)
        }
        binding.seriesIntro.visibility = if (synopsisText.isBlank()) View.GONE else View.VISIBLE
        binding.seriesIntro.isClickable = synopsisText.isNotBlank()
        if (synopsisText.isNotBlank()) {
            binding.seriesIntro.post { updateSynopsisExpansionControl() }
        }
    }

    private fun toggleSynopsisExpansion() {
        if (synopsisText.isBlank()) return
        if (synopsisExpanded) {
            synopsisExpanded = false
            binding.seriesIntro.maxLines = SYNOPSIS_COLLAPSED_LINES
            binding.seriesIntro.ellipsize = android.text.TextUtils.TruncateAt.END
            binding.seriesIntro.contentDescription = getString(R.string.synopsis_expand)
            binding.seriesIntro.post { updateSynopsisExpansionControl() }
            return
        }
        updateSynopsisExpansionControl()
        if (!synopsisExpandable) return
        synopsisExpanded = true
        binding.seriesIntro.maxLines = Integer.MAX_VALUE
        binding.seriesIntro.ellipsize = null
        updateSynopsisExpansionControl()
    }

    private fun updateSynopsisExpansionControl() = with(binding.seriesIntro) {
        if (!synopsisExpanded) {
            val lastLine = (layout?.lineCount ?: 0) - 1
            synopsisExpandable = lastLine >= SYNOPSIS_COLLAPSED_LINES ||
                (lastLine >= 0 && (layout?.getEllipsisCount(lastLine) ?: 0) > 0)
        }
        val indicator = when {
            synopsisExpanded -> R.drawable.ic_watch_collapse
            synopsisExpandable -> R.drawable.ic_library_expand
            else -> 0
        }
        setCompoundDrawablesRelativeWithIntrinsicBounds(0, 0, indicator, 0)
        isClickable = synopsisExpandable
        isFocusable = synopsisExpandable
        contentDescription = if (synopsisExpandable) {
            val action = getString(if (synopsisExpanded) R.string.synopsis_collapse else R.string.synopsis_expand)
            "$action，$text"
        } else null
    }

    private fun showCoverPreview() {
        val coverUrl = CoverUrls.normalize(cover).ifBlank { cover }
        if (coverUrl.isBlank()) return

        val padding = WatchUi.dp(this, 6f)
        val maxWidth = minOf(
            WatchUi.dialogContentWidthPx(this),
            WatchUi.dp(this, COVER_PREVIEW_MAX_WIDTH_DP),
        ) - 2 * padding
        val maxHeight = (resources.displayMetrics.heightPixels * if (WatchUi.useRoundLayout(this)) 0.72f else 0.85f)
            .toInt()
        val imageWidth = minOf(maxWidth, (maxHeight / COVER_PREVIEW_ASPECT_RATIO).toInt()).coerceAtLeast(1)
        val imageHeight = (imageWidth * COVER_PREVIEW_ASPECT_RATIO).toInt()
        val dialogWidth = imageWidth + 2 * padding
        val image = ImageView(this).apply {
            contentDescription = getString(R.string.cover_preview_title, seriesTitle)
            scaleType = ImageView.ScaleType.FIT_CENTER
            background = ContextCompat.getDrawable(this@DetailActivity, R.drawable.bg_cover)
            clipToOutline = true
            load(coverUrl) {
                size(imageWidth, imageHeight)
                crossfade(false)
                // 避免圆角变换把竖版原图裁到对话框的宽高比，圆角由视图轮廓负责。
                scale(coil.size.Scale.FIT)
                placeholder(R.drawable.bg_cover)
                error(R.drawable.bg_cover)
            }
        }
        val content = FrameLayout(this).apply {
            setPadding(padding, padding, padding, padding)
            setBackgroundResource(R.drawable.bg_alert_dialog)
            addView(
                image,
                FrameLayout.LayoutParams(imageWidth, imageHeight, Gravity.CENTER),
            )
        }
        val dialog = androidx.appcompat.app.AlertDialog.Builder(
            this,
            R.style.Theme_HongguoWatch_AlertDialog,
        ).setView(content).create()
        content.setOnClickListener { dialog.dismiss() }
        dialog.show()
        dialog.window?.let { window ->
            window.setLayout(dialogWidth, WindowManager.LayoutParams.WRAP_CONTENT)
            window.setBackgroundDrawableResource(R.drawable.bg_alert_dialog)
        }
    }

    private fun bindTags(tags: List<String>) {
        binding.tagRow.removeAllViews()
        fun isMeta(value: String): Boolean =
            value.contains("万") || value.contains("收藏") || value.contains("点赞") ||
                value.contains("评分") || value.contains("播放") || value.contains("分")
        val display = tags.filterNot(::isMeta).take(3)
        binding.tagRow.isVisible = display.isNotEmpty()
        val padH = WatchUi.dp(this, 6f)
        val padV = WatchUi.dp(this, 2f)
        val gap = WatchUi.dp(this, 4f)
        display.forEachIndexed { index, label ->
            val chip = TextView(this).apply {
                text = label
                gravity = Gravity.CENTER
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
                setTextColor(ContextCompat.getColor(this@DetailActivity, R.color.accent))
                background = ContextCompat.getDrawable(this@DetailActivity, R.drawable.bg_detail_tag)
                setPadding(padH, padV, padH, padV)
                includeFontPadding = false
            }
            val lp = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                if (compactDetail) 1f else 0f,
            )
            if (index > 0) lp.marginStart = gap
            binding.tagRow.addView(chip, lp)
        }
    }

    private fun bindHeatAndRating(tags: List<String>) {
        val ratingFromTags = tags.firstOrNull {
            it.contains("评分") || (it.contains("分") && it.any(Char::isDigit) && !it.contains("集"))
        }?.let { raw ->
            com.hongguo.watch.data.DetailSecondaryMeta.parseRatingFromLabel(raw)
                ?: raw.replace("评分", "").removeSuffix("分").trim().takeIf { it.any(Char::isDigit) }
        }
        // 「X万收藏」留给收藏按钮，不当热度再画一遍。
        val heatFromTags = tags.firstOrNull {
            !it.contains("收藏") && (
                it.contains("热度") ||
                    it.contains("点赞") ||
                    (it.contains("万") && (it.contains("热") || it.contains("播")))
                )
        }?.removeSuffix("热度")?.trim()
        val rating = detailRatingText.ifBlank { ratingFromTags.orEmpty() }
        val heat = detailHeatText.ifBlank { heatFromTags.orEmpty() }
        binding.detailStats.isVisible = rating.isNotBlank() || heat.isNotBlank()
        if (rating.isNotBlank()) {
            binding.ratingText.visibility = View.VISIBLE
            binding.ratingText.text = getString(R.string.detail_rating, rating)
        } else {
            binding.ratingText.visibility = View.GONE
        }
        if (heat.isNotBlank()) {
            binding.heatText.visibility = View.VISIBLE
            binding.heatText.text = getString(R.string.detail_heat, heat)
        } else {
            binding.heatText.visibility = View.GONE
        }
    }

    private fun openReviewsSheet() {
        if (downloadSelectMode) {
            Toast.makeText(this, R.string.download_hint, Toast.LENGTH_SHORT).show()
            return
        }
        discussion.closeImage()
        discussion.fit()
        binding.reviewsScrim.visibility = View.VISIBLE
        binding.discussion.root.visibility = View.VISIBLE
        if (!reviewsLoadedOnce) {
            loadReviews(append = false)
        } else {
            discussion.content(reviewAdapter.commentCount())
        }
    }

    private fun updateReviewsSheetTitle() {
        discussion.title(
            if (reviewsFromEpisodeFallback) R.string.menu_fallback_reviews else R.string.menu_series_reviews,
            reviewsTotalCount,
        )
    }

    private fun closeReviewsSheet() {
        discussion.closeImage()
        binding.discussion.root.visibility = View.GONE
        binding.reviewsScrim.visibility = View.GONE
    }

    private fun resetReviewsState() {
        reviewsJob?.cancel()
        reviewsJob = null
        reviewsNextCursor = ""
        reviewsHasMore = false
        reviewsLoading = false
        reviewsLoadedOnce = false
        reviewsTotalCount = 0L
        reviewsFromEpisodeFallback = false
        reviewsLoadedWithoutEpisodes = false
        updateReviewsSheetTitle()
        reviewAdapter.clear()
        binding.discussion.threadList.scrollToPosition(0)
        closeReviewsSheet()
    }

    /** 剧评附图全屏：盖住 sheet；关闭后若仍在剧评流程则恢复 sheet。 */
    private val reviewDiggInFlight = mutableSetOf<String>()
    /** 本会话成功点赞态；刷新剧评时盖过服务端/缓存。 */
    private val reviewDiggOverrides = mutableMapOf<String, Boolean>()

    /**
     * @param like true=点赞/取消赞；false=点踩（已赞则先取消赞，并切换本地踩态）。
     * 采用乐观更新：点击瞬间反馈图标与计数，接口失败再回滚。
     * 兜底展示分集评论（fromEpisodeFallback=true）时走 agreeVideoComment，避免 comment_type 不匹配。
     */
    private fun toggleReviewDigg(comment: com.hongguo.watch.upstream.EpisodeComment, like: Boolean) {
        if (!redfruitAccount.hasCloudSession()) {
            val hint = if (redfruitAccount.status.value.needsInitialMergeChoice) R.string.comment_digg_need_merge
                else R.string.comment_digg_need_login
            Toast.makeText(this, hint, Toast.LENGTH_SHORT).show()
            return
        }
        if (seriesId.isBlank() || comment.id.isBlank()) return
        if (!reviewDiggInFlight.add(comment.id)) return
        val snapshot = reviewAdapter.find(comment.id) ?: comment
        val transition = CommentUiFormat.computeDiggTransition(snapshot, like)
        val useVideoCommentApi = reviewsFromEpisodeFallback
        val fallbackEpisodeId = episodes.firstOrNull()?.id.orEmpty()
        // 乐观立即反馈
        reviewAdapter.patch(snapshot.id) { transition.optimisticRow }
        val remoteAgree = transition.remoteAgree
        if (remoteAgree == null) {
            reviewDiggInFlight.remove(comment.id)
            return
        }
        lifecycleScope.launch {
            try {
                if (useVideoCommentApi) {
                    redfruitAccount.agreeVideoComment(
                        commentId = snapshot.id,
                        agree = remoteAgree,
                    )
                    if (fallbackEpisodeId.isNotBlank()) {
                        repo.clearEpisodeCommentsFor(seriesId, fallbackEpisodeId)
                    }
                } else {
                    redfruitAccount.agreePlayletComment(
                        commentId = snapshot.id,
                        agree = remoteAgree,
                    )
                }
                reviewDiggOverrides[snapshot.id] = remoteAgree
                repo.clearSeriesReviewsFor(seriesId)
            } catch (error: Exception) {
                val reason = CommentUiFormat.writeFailure(error)
                reviewAdapter.patch(snapshot.id) { snapshot }
                com.hongguo.watch.player.PlayerDiagLog.e("review digg failed reason=$reason fallback=$useVideoCommentApi")
                if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
                    Toast.makeText(this@DetailActivity, reason.message, Toast.LENGTH_SHORT).show()
                }
            } finally {
                reviewDiggInFlight.remove(comment.id)
            }
        }
    }

    private fun loadReviews(append: Boolean, force: Boolean = false) {
        if (seriesId.isBlank()) return
        if (reviewsLoading) return
        if (append && !reviewsHasMore) return
        if (!append && reviewsLoadedOnce && !force) return
        val cursor = if (append) reviewsNextCursor else ""
        reviewsLoading = true
        if (!append) {
            discussion.loading()
            if (force) reviewAdapter.clear()
        } else {
            reviewAdapter.setFooterState(EpisodeCommentAdapter.FooterState.LOADING)
        }
        val fallbackEpisode = episodes.firstOrNull()?.id.orEmpty()
        reviewsJob?.cancel()
        reviewsJob = lifecycleScope.launch {
            try {
                val page = repo.seriesReviews(
                    seriesId = seriesId,
                    cursor = cursor,
                    fallbackEpisodeId = if (append) "" else fallbackEpisode,
                )
                if (!append) {
                    reviewAdapter.clear()
                    reviewsTotalCount = page.total
                    reviewsFromEpisodeFallback = page.fromEpisodeFallback
                    reviewsLoadedWithoutEpisodes = fallbackEpisode.isBlank()
                    updateReviewsSheetTitle()
                } else if (page.total > reviewsTotalCount) {
                    reviewsTotalCount = page.total
                    updateReviewsSheetTitle()
                }
                reviewsNextCursor = page.nextCursor
                reviewsHasMore = page.hasMore
                reviewsLoadedOnce = true
                reviewAdapter.submit(
                    page.items,
                    append = append,
                    diggOverrides = reviewDiggOverrides,
                )
                reviewAdapter.setFooterState(
                    if (reviewsHasMore) {
                        EpisodeCommentAdapter.FooterState.HIDDEN
                    } else if (reviewAdapter.commentCount() > 0) {
                        EpisodeCommentAdapter.FooterState.END
                    } else {
                        EpisodeCommentAdapter.FooterState.HIDDEN
                    },
                )
                discussion.content(reviewAdapter.commentCount())
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                if (!append && reviewAdapter.commentCount() == 0) {
                    discussion.error()
                } else if (append) {
                    reviewAdapter.setFooterState(EpisodeCommentAdapter.FooterState.ERROR)
                }
            } finally {
                reviewsLoading = false
            }
        }
    }

    private fun bindOriginalNovel(book: com.hongguo.watch.data.reader.Novel?) {
        binding.originalNovelCard.isVisible = book != null
        binding.relatedLabel.setText(if (book == null) R.string.related_section else R.string.reader_related)
        if (book == null) return
        binding.relatedLabel.isVisible = true
        binding.originalNovelTitle.text = book.title
        binding.originalNovelLabel.setText(R.string.reader_original)
        binding.originalNovelCover.loadCoverFast(book.cover, 124, 164, 5f,
            R.drawable.bg_reader_cover, R.drawable.bg_reader_cover, bookCover = true)
        binding.originalNovelCard.setOnClickListener {
            if (originalJob?.isActive == true) return@setOnClickListener
            originalJob = lifecycleScope.launch {
                binding.originalNovelLabel.setText(R.string.reader_original_loading)
                try {
                    val dir = repo.novelDirectory(book)
                    binding.originalNovelTitle.text = dir.book.title
                    if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) showNovel(dir.book)
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    Toast.makeText(this@DetailActivity, "红果原著目录暂不可用，请稍后重试", Toast.LENGTH_SHORT).show()
                } finally {
                    binding.originalNovelLabel.setText(R.string.reader_original)
                }
            }
        }
    }

    private fun launchOriginalNovelLookup(current: com.hongguo.watch.data.reader.Novel?) {
        if (seriesId.isBlank()) return
        if (current != null && current.cover.isNotBlank() && current.title != "查看原著") return
        originalLookupJob?.cancel()
        val targetSeriesId = seriesId
        originalLookupJob = lifecycleScope.launch {
            val resolved = try {
                repo.originalNovel(targetSeriesId)
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                null
            }
            if (resolved != null && targetSeriesId == seriesId && !isFinishing && !isDestroyed) {
                bindOriginalNovel(resolved)
            }
        }
    }

    private suspend fun loadRelated() {
        if (!UpstreamRoutes.isEnabled("video.related")) {
            binding.relatedLabel.isVisible = binding.originalNovelCard.isVisible
            binding.relatedList.isVisible = false
            return
        }
        val rows = try {
            repo.related(seriesId, seriesTitle)
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            emptyList()
        }
        relatedById = rows.associateBy { it.series.id }
        if (rows.isEmpty()) {
            binding.relatedLabel.isVisible = binding.originalNovelCard.isVisible
            binding.relatedList.visibility = View.GONE
            return
        }
        binding.relatedLabel.visibility = View.VISIBLE
        binding.relatedList.visibility = View.VISIBLE
        relatedAdapter.showResumeHint = false
        relatedAdapter.submit(
            rows.map { work ->
                HomeRow.Item(
                    work.series.copy(
                        description = work.label,
                        tags = listOfNotNull(work.seasonLabel.takeIf { it.isNotBlank() }),
                    ),
                )
            },
        )
    }

    private suspend fun refreshFavoriteUi() {
        favorited = repo.isFavorite(seriesId)
        val countLabel = ChaseUpdatePolicy.formatCollectCount(collectCount)
        binding.favoriteAction.setText(if (favorited) R.string.favorite_added else R.string.favorite)
        if (!WatchUi.useRoundLayout(this)) {
            binding.favoriteAction.setIconResource(if (favorited) R.drawable.ic_favorite else R.drawable.ic_watch_heart)
        }
        binding.favoriteAction.setIconTintResource(if (favorited) R.color.accent else R.color.text_primary)
        binding.favoriteAction.setTextColor(
            ContextCompat.getColor(
                this,
                if (favorited) R.color.accent else R.color.text_primary,
            ),
        )
        binding.favoriteAction.contentDescription = binding.favoriteAction.text
        binding.detailFavoriteCount.isVisible = countLabel.isNotEmpty()
        if (countLabel.isNotEmpty()) {
            binding.detailFavoriteCount.text = getString(R.string.favorite_with_count, countLabel)
        }
    }

    private fun collectCountFromTags(tags: List<String>): Long {
        for (tag in tags) {
            val n = ChaseUpdatePolicy.parseCollectCountLabel(tag)
            if (n > 0L) return n
        }
        return 0L
    }

    private fun toggleFavorite() {
        lifecycleScope.launch {
            val total = ContentRepository.episodeTotal(episodeCount, episodes.size)
            favorited = repo.toggleFavorite(
                seriesId = seriesId,
                seriesTitle = seriesTitle,
                cover = cover,
                source = source,
                episodeCount = total,
            )
            if (favorited) container.chaseUpdates.seedIfAbsent(seriesId, total)
            else container.chaseUpdates.clear(seriesId)
            refreshFavoriteUi()
            Toast.makeText(
                this@DetailActivity,
                if (favorited) R.string.favorite_added else R.string.favorite_removed,
                Toast.LENGTH_SHORT,
            ).show()
        }
    }

    private fun playPrimary(resumePreferred: Boolean = true) {
        val target = if (resumePreferred) {
            episodes.firstOrNull { it.id == resumeEpisodeId } ?: episodes.firstOrNull()
        } else {
            episodes.firstOrNull()
        }
        if (target != null) {
            openPlayer(target, resume = resumePreferred && target.id == resumeEpisodeId)
        } else {
            Toast.makeText(this, R.string.error_generic, Toast.LENGTH_SHORT).show()
        }
    }

    private fun openPlayer(episode: Episode, resume: Boolean) {
        lifecycleScope.launch {
            if (container.timeLock.isBlocked()) {
                TimeLockGate.showLockDialog(this@DetailActivity, container.timeLock)
                return@launch
            }
            val position = if (resume && episode.id == resumeEpisodeId) resumePositionMs else 0L
            startActivity(
                Intent(this@DetailActivity, PlayerActivity::class.java).apply {
                    putExtra(PlayerActivity.EXTRA_SERIES_ID, seriesId)
                    putExtra(PlayerActivity.EXTRA_SERIES_TITLE, seriesTitle)
                    putExtra(PlayerActivity.EXTRA_SERIES_TOTAL, episodeCount)
                    putExtra(PlayerActivity.EXTRA_COVER, cover)
                    putExtra(PlayerActivity.EXTRA_SOURCE, source.name)
                    putExtra(PlayerActivity.EXTRA_EPISODE_ID, episode.id)
                    putExtra(PlayerActivity.EXTRA_EPISODE_NUMBER, episode.number)
                    putExtra(PlayerActivity.EXTRA_START_POSITION_MS, position)
                    putStringArrayListExtra(
                        PlayerActivity.EXTRA_EPISODE_IDS,
                        ArrayList(episodes.map { it.id }),
                    )
                    putIntegerArrayListExtra(
                        PlayerActivity.EXTRA_EPISODE_NUMBERS,
                        ArrayList(episodes.map { it.number }),
                    )
                },
            )
        }
    }

    private fun renderReserveAction() {
        val btn = binding.reserveAction
        btn.isEnabled = !reserveBusy
        btn.alpha = if (reserveBusy) 0.6f else 1f
        btn.text = when {
            reserveBusy -> getString(R.string.reservations_action_working)
            reserved -> getString(R.string.detail_reserved_action)
            else -> getString(R.string.detail_reserve_action)
        }
        btn.setBackgroundResource(
            if (reserved) R.drawable.bg_watch_quiet else R.drawable.bg_watch_primary,
        )
    }

    private fun toggleUpcomingReservation() {
        if (reserveBusy || seriesId.isBlank()) return
        val nextSubscribe = !reserved
        reserveBusy = true
        renderReserveAction()
        lifecycleScope.launch {
            try {
                redfruitAccount.awaitRestored()
                val loggedIn = redfruitAccount.hasCloudSession()
                if (loggedIn) {
                    redfruitAccount.setReservation(
                        seriesId = subscribeItemId.ifBlank { seriesId },
                        subscribe = nextSubscribe,
                        itemType = subscribeItemType,
                    )
                }
                reserved = nextSubscribe
                if (nextSubscribe) {
                    container.reservationMonitor.recordPending(
                        seriesId = seriesId,
                        subscribeItemId = subscribeItemId.ifBlank { seriesId },
                        title = seriesTitle.ifBlank { "剧集 $seriesId" },
                        cover = cover,
                        expectedText = upcomingHint,
                        itemType = subscribeItemType,
                        cloudSynced = loggedIn,
                    )
                    container.reservationMonitor.syncSchedule()
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                        !ReservationNotificationCenter.hasRuntimePermission(this@DetailActivity) &&
                        container.settings.reservationNotifyEnabledNow()
                    ) {
                        requestReserveNotifyPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
                    }
                    Toast.makeText(
                        this@DetailActivity,
                        if (loggedIn) R.string.reservations_subscribe_success
                        else R.string.reservations_subscribe_local_success,
                        Toast.LENGTH_SHORT,
                    ).show()
                } else {
                    container.reservationMonitor.recordUntracked(seriesId)
                    Toast.makeText(
                        this@DetailActivity,
                        R.string.reservations_cancel_success,
                        Toast.LENGTH_SHORT,
                    ).show()
                }
                ReservationsActivity.invalidateCache()
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (err: Exception) {
                val msg = err.message?.takeIf { it.isNotBlank() } ?: getString(R.string.error_generic)
                Toast.makeText(
                    this@DetailActivity,
                    getString(R.string.reservations_op_failed, msg),
                    Toast.LENGTH_SHORT,
                ).show()
            } finally {
                reserveBusy = false
                renderReserveAction()
            }
        }
    }

    companion object {
        private const val SYNOPSIS_COLLAPSED_LINES = 2
        private const val LARGE_BATCH_CONFIRM_THRESHOLD = 30
        private const val COVER_PREVIEW_MAX_WIDTH_DP = 280f
        private const val COVER_PREVIEW_ASPECT_RATIO = 4f / 3f

        const val EXTRA_SERIES_ID = "series_id"
        const val EXTRA_SERIES_TITLE = "series_title"
        const val EXTRA_COVER = "cover"
        const val EXTRA_INTRO = "intro"
        const val EXTRA_SOURCE = "source"
        const val EXTRA_TAGS = "tags"
        const val EXTRA_EXPLICITLY_UPCOMING = "explicitly_upcoming"
        const val EXTRA_SUBSCRIBE_ITEM_ID = "subscribe_item_id"
        const val EXTRA_SUBSCRIBE_ITEM_TYPE = "subscribe_item_type"
        const val EXTRA_RESERVED = "reserved"
        const val EXTRA_UPCOMING_HINT = "upcoming_hint"
    }
}
