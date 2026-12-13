package com.hongguo.watch.ui

import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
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
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import coil.load
import coil.transform.RoundedCornersTransformation
import com.hongguo.watch.HongguoWatchApp
import com.hongguo.watch.R
import com.hongguo.watch.data.ChaseUpdatePolicy
import com.hongguo.watch.data.ContentRepository
import com.hongguo.watch.data.CoverUrls
import com.hongguo.watch.data.cache.CacheQualityLabel
import com.hongguo.watch.data.cache.DownloadStreamSelector
import com.hongguo.watch.data.cache.VideoCacheManager
import com.hongguo.watch.data.cache.VideoCachePriority
import com.hongguo.watch.data.cache.VideoCacheRequest
import com.hongguo.watch.data.db.WatchHistoryEntity
import com.hongguo.watch.data.model.Episode
import com.hongguo.watch.data.model.SeriesSource
import com.hongguo.watch.databinding.ActivityDetailBinding
import com.hongguo.watch.player.ByteVc2Native
import com.hongguo.watch.player.PlayerDiagLog
import com.hongguo.watch.player.WatchDecodePolicy
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

class DetailActivity : WatchDisplayActivity() {
    private lateinit var binding: ActivityDetailBinding
    private lateinit var toolbarClock: WatchToolbarClock
    private lateinit var adapter: EpisodeAdapter
    private lateinit var relatedAdapter: SeriesListAdapter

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
    private val downloadChecked = linkedSetOf<String>()
    private var downloadStatusJob: Job? = null
    private var downloadEnqueueJob: Job? = null

    private lateinit var reviewAdapter: EpisodeCommentAdapter
    private var reviewsJob: Job? = null
    private var reviewsNextCursor: String = ""
    private var reviewsHasMore: Boolean = false
    private var reviewsLoading: Boolean = false
    private var reviewsLoadedOnce: Boolean = false
    private var reviewsSheetWasOpen: Boolean = false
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
        WatchUi.applySafePadding(binding.detailRoot, topChrome = binding.detailToolbar)
        compactDetail = WatchUi.useRoundLayout(this) || WatchUi.availableWidthDp(this) < 256
        if (compactDetail) configureCompactDetail()
        toolbarClock = WatchToolbarClock(this, binding.toolbarClock)

        seriesId = intent.getStringExtra(EXTRA_SERIES_ID).orEmpty()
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
                        binding.reviewImageViewer.visibility == View.VISIBLE -> closeReviewImageViewer()
                        binding.reviewsSheet.visibility == View.VISIBLE -> closeReviewsSheet()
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
        binding.favoriteAction.setOnClickListener { toggleFavorite() }
        binding.favoriteButton.setOnClickListener { toggleFavorite() }
        binding.reviewsAction.setOnClickListener { openReviewsSheet() }
        binding.reviewsAction.contentDescription = getString(R.string.cd_series_reviews)
        binding.reviewsScrim.setOnClickListener { closeReviewsSheet() }
        binding.reviewsSheetClose.setOnClickListener { closeReviewsSheet() }
        binding.reviewsError.setOnClickListener { loadReviews(append = false, force = true) }
        binding.reviewImageClose.setOnClickListener { closeReviewImageViewer() }
        binding.reviewImageViewer.setOnClickListener { closeReviewImageViewer() }
        binding.reviewImageFull.setOnClickListener { closeReviewImageViewer() }
        binding.cacheAction.setOnClickListener {
            if (downloadSelectMode) exitDownloadSelectMode() else enterDownloadSelectMode()
        }
        binding.downloadRangeButton.setOnClickListener { enqueueDownload(mode = DownloadEnqueueMode.CURRENT_RANGE) }
        binding.downloadSelectRangeButton.setOnClickListener { toggleCurrentRangeSelection() }
        binding.downloadSeasonButton.setOnClickListener { enqueueDownload(mode = DownloadEnqueueMode.FULL_SEASON) }
        binding.downloadSelectedButton.setOnClickListener { enqueueDownload(mode = DownloadEnqueueMode.CHECKED) }
        binding.downloadCancelButton.setOnClickListener { exitDownloadSelectMode() }
        binding.downloadDanmakuToggle.setOnClickListener { toggleDownloadWithDanmaku() }
        binding.downloadActiveBanner.setOnClickListener { stopSeriesDownloads() }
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
            startActivity(
                Intent(this, DetailActivity::class.java).apply {
                    putExtra(EXTRA_SERIES_ID, series.id)
                    putExtra(EXTRA_SERIES_TITLE, series.title)
                    putExtra(EXTRA_COVER, series.cover)
                    putExtra(EXTRA_INTRO, series.description)
                    putExtra(EXTRA_SOURCE, series.source.name)
                    putStringArrayListExtra(EXTRA_TAGS, ArrayList(series.tags))
                },
            )
        }
        binding.relatedList.layoutManager = LinearLayoutManager(this)
        binding.relatedList.adapter = relatedAdapter
        binding.relatedList.itemAnimator = null

        reviewAdapter = EpisodeCommentAdapter(
            onImageClick = ::openReviewImageViewer,
            onLikeClick = { comment -> toggleReviewDigg(comment, like = true) },
            onDislikeClick = { comment -> toggleReviewDigg(comment, like = false) },
            onFooterRetry = { loadReviews(append = true) },
        )
        binding.reviewsList.layoutManager = LinearLayoutManager(this)
        binding.reviewsList.adapter = reviewAdapter
        binding.reviewsList.itemAnimator = null
        binding.reviewsList.addOnScrollListener(
            object : androidx.recyclerview.widget.RecyclerView.OnScrollListener() {
                override fun onScrolled(recyclerView: androidx.recyclerview.widget.RecyclerView, dx: Int, dy: Int) {
                    if (dy <= 0 || !reviewsHasMore || reviewsLoading) return
                    val lm = recyclerView.layoutManager as? LinearLayoutManager ?: return
                    val last = lm.findLastVisibleItemPosition()
                    if (last >= reviewAdapter.commentCount() - 3) {
                        loadReviews(append = true)
                    }
                }
            },
        )

        loadDetail()
    }

    private fun configureCompactDetail() {
        binding.toolbarClock.visibility = View.GONE
        binding.backButton.layoutParams = LinearLayout.LayoutParams(WatchUi.dp(this, 36f), WatchUi.dp(this, 34f))
        binding.detailScroll.layoutParams = (binding.detailScroll.layoutParams as LinearLayout.LayoutParams).apply {
            topMargin = 0
        }
        binding.cover.layoutParams = LinearLayout.LayoutParams(WatchUi.dp(this, 32f), WatchUi.dp(this, 42f))
        binding.detailHero.gravity = Gravity.CENTER_VERTICAL
        binding.seriesTitle.textSize = 13f
        binding.episodesMeta.apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            includeFontPadding = false
            textSize = 10f
            val params = layoutParams as LinearLayout.LayoutParams
            params.topMargin = WatchUi.dp(this@DetailActivity, 2f)
            layoutParams = params
        }

        val content = binding.detailContent
        content.setPadding(content.paddingLeft, 0, content.paddingRight, content.paddingBottom)
        val actions = binding.detailActions
        val primary = binding.playNowButton
        actions.removeView(primary)
        primary.setBackgroundResource(R.drawable.bg_detail_primary)
        primary.maxLines = 1
        primary.ellipsize = TextUtils.TruncateAt.END
        val primaryParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, WatchUi.dp(this, 44f)).apply {
            marginStart = WatchUi.dp(this@DetailActivity, 4f)
            marginEnd = WatchUi.dp(this@DetailActivity, 4f)
        }
        primaryParams.topMargin = WatchUi.dp(this, 4f)
        content.addView(primary, content.indexOfChild(binding.detailHero) + 1, primaryParams)
        content.removeView(actions)
        (actions.layoutParams as? LinearLayout.LayoutParams)?.let { params ->
            params.marginStart = WatchUi.dp(this, 4f)
            params.marginEnd = WatchUi.dp(this, 4f)
            actions.layoutParams = params
        }
        content.addView(actions, content.indexOfChild(primary) + 1)
        listOf(binding.cacheAction, binding.reviewsAction, binding.favoriteAction).forEachIndexed { index, action ->
            action.minimumWidth = 0
            action.setPadding(0, 0, 0, 0)
            action.maxLines = 1
            action.ellipsize = TextUtils.TruncateAt.END
            action.setTextSize(TypedValue.COMPLEX_UNIT_PX, resources.getDimension(R.dimen.watch_meta))
            action.layoutParams = LinearLayout.LayoutParams(0, WatchUi.dp(this, 44f), 1f).apply {
                marginStart = if (index == 0) 0 else WatchUi.dp(this@DetailActivity, 4f)
            }
        }
        // 元信息移到按钮下方，给窄屏首屏的剧名和播放按钮留足空间。
        val summaryRows = listOf(binding.tagRow, binding.detailStats, binding.detailFavoriteCount)
        var index = content.indexOfChild(actions) + 1
        summaryRows.forEach { row ->
            (row.parent as ViewGroup).removeView(row)
            content.addView(row, index++)
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && WatchUi.isCompactWatch(this)) WatchUi.applyImmersive(this)
    }

    override fun onResume() {
        super.onResume()
        if (recreateForDisplaySizeChange()) return
        if (WatchUi.isCompactWatch(this)) WatchUi.applyImmersive(this)
        WatchUi.applySafePadding(binding.detailRoot, topChrome = binding.detailToolbar)
        TimeLockGate.enforceIfBlocked(this, container.timeLock)
        lifecycleScope.launch {
            // 从播放页返回时重读本地历史，续播芯片/选中集才跟最新进度对齐。
            refreshResumeProgress()
            refreshFavoriteUi()
            refreshDownloadChrome()
        }
        ensureDownloadStatusPolling()
    }

    override fun onPause() {
        downloadStatusJob?.cancel()
        downloadStatusJob = null
        super.onPause()
    }

    private fun loadDetail() {
        binding.loading.visibility = View.VISIBLE
        binding.errorView.visibility = View.GONE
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
                    binding.reviewsSheet.visibility == View.VISIBLE &&
                        reviewsLoadedWithoutEpisodes &&
                        reviewAdapter.commentCount() == 0 &&
                        episodes.isNotEmpty()
                if (!reopenReviewsForFallback && binding.reviewsSheet.visibility != View.VISIBLE) {
                    repo.clearSeriesReviewsFor(seriesId)
                    resetReviewsState()
                } else if (reopenReviewsForFallback) {
                    repo.clearSeriesReviewsFor(seriesId)
                    reviewsLoadedOnce = false
                    loadReviews(append = false, force = true)
                }
                binding.episodesLabel.text = getString(
                    if (compactDetail) R.string.detail_episodes_count_compact else R.string.episodes_with_total,
                    episodes.size,
                )
                binding.episodesMeta.text = getString(
                    if (episodes.size >= 20) R.string.detail_meta_done else R.string.detail_meta_ongoing,
                    episodes.size.coerceAtLeast(episodeCount),
                )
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
                    val total = ContentRepository.episodeTotal(episodeCount, episodes.size)
                    repo.refreshFavoriteMetadata(
                        seriesId = seriesId,
                        seriesTitle = seriesTitle,
                        cover = cover,
                        source = source,
                        episodeCount = total,
                    )
                }
                loadRelated()
            } catch (e: Exception) {
                binding.errorView.visibility = View.VISIBLE
                binding.errorView.text =
                    (e.message ?: getString(R.string.error_generic)) + "\n" + getString(R.string.retry)
                binding.errorView.setOnClickListener { loadDetail() }
                Toast.makeText(this@DetailActivity, e.message, Toast.LENGTH_LONG).show()
            } finally {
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
        applyResumeHistory(history, updateRange = episodesExpanded)
        submitEpisodes()
        if (resumeEpisodeId != previousEpisodeId || resumePositionMs != previousPosition) {
            scrollEpisodesToResume()
        }
    }

    private fun applyResumeHistory(
        history: WatchHistoryEntity?,
        updateRange: Boolean,
    ) {
        resumeEpisodeId = history?.episodeId
        resumePositionMs = repo.resumePositionMs(history)
        if (history != null && episodes.isNotEmpty()) {
            if (compactDetail) {
                val resumeEpisode = episodes.firstOrNull { it.id == history.episodeId }
                binding.playNowButton.text = if (resumeEpisode != null && resumeEpisode.number > 0) {
                    getString(R.string.detail_resume_episode, resumeEpisode.number)
                } else {
                    getString(R.string.play_now)
                }
            } else {
                binding.continueButton.visibility = View.VISIBLE
                binding.continueButton.text = DetailResumePolicy.continueButtonText(
                    continueLabel = getString(R.string.continue_watch),
                    episodeNumber = history.episodeNumber,
                    percent = HistoryFilterPolicy.coverProgressPercent(
                        history,
                        ContentRepository.episodeTotal(episodeCount, episodes.size).takeIf { it > 0 },
                    )?.takeIf { it > 0 },
                    progressMeta = { ep, pct -> getString(R.string.progress_meta, ep, pct) },
                )
            }
            if (updateRange && episodePages.isNotEmpty()) {
                selectedRangeIndex = EpisodeExpandPolicy.pageIndexForEpisode(
                    history.episodeNumber,
                    episodePages,
                )
                if (episodesExpanded) renderEpisodeRanges()
            }
        } else {
            binding.playNowButton.setText(R.string.play_now)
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
            val widthDp = (resources.displayMetrics.widthPixels / resources.displayMetrics.density).toInt()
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
            cacheStates = buildCacheStates(),
        )
        refreshDownloadSelectedLabel()
    }

    private fun buildCacheStates(): Map<String, EpisodeCacheUi> {
        if (episodes.isEmpty()) return emptyMap()
        val out = HashMap<String, EpisodeCacheUi>(episodes.size)
        for (ep in episodes) {
            out[ep.id] = when {
                videoCache.isReady(seriesId, ep.id) -> EpisodeCacheUi.READY
                videoCache.isCaching(seriesId, ep.id) -> EpisodeCacheUi.CACHING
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
            Toast.makeText(this, R.string.download_pick_mode, Toast.LENGTH_SHORT).show()
        }
        refreshDownloadChrome()
        submitEpisodes()
        ensureDownloadStatusPolling()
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
        val selected = EpisodeExpandPolicy.toggleRangeSelection(downloadChecked, page.ids)
        submitEpisodes()
        Toast.makeText(
            this,
            if (selected) {
                getString(R.string.download_range_selected, page.startNumber, page.endNumber)
            } else {
                getString(R.string.download_range_cleared)
            },
            Toast.LENGTH_SHORT,
        ).show()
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
        val active = videoCache.activeDownloadCountForSeries(seriesId)
        val preparing = downloadEnqueueJob?.isActive == true
        when {
            active > 0 -> {
                binding.downloadActiveBanner.visibility = View.VISIBLE
                binding.downloadActiveBanner.isSelected = true
                binding.downloadActiveBanner.text = getString(R.string.download_active_status, active)
            }
            preparing -> {
                binding.downloadActiveBanner.visibility = View.VISIBLE
                binding.downloadActiveBanner.isSelected = true
                binding.downloadActiveBanner.text = getString(R.string.download_preparing_status)
            }
            else -> binding.downloadActiveBanner.visibility = View.GONE
        }
    }

    private fun stopSeriesDownloads() {
        val hadPreparing = downloadEnqueueJob?.isActive == true
        downloadEnqueueJob?.cancel()
        downloadEnqueueJob = null
        val cancelled = videoCache.cancelSeriesDownloads(seriesId)
        val stopped = cancelled + if (hadPreparing && cancelled == 0) 1 else 0
        refreshActiveDownloadBanner()
        submitEpisodes()
        if (stopped > 0) {
            Toast.makeText(this, getString(R.string.download_stopped, stopped), Toast.LENGTH_SHORT).show()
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
        binding.downloadPanelTitle.text = if (n > 0) {
            getString(R.string.download_panel_selected, n)
        } else {
            getString(R.string.download_panel_title)
        }
        binding.downloadSelectedButton.text = if (n > 0) {
            getString(R.string.download_selected_count, n)
        } else {
            getString(R.string.download_selected)
        }
        binding.downloadSelectedButton.alpha = if (n > 0) 1f else 0.55f
        val page = currentEpisodePage()
        if (page != null && binding.downloadRangeButton.visibility == View.VISIBLE) {
            binding.downloadRangeButton.text =
                getString(R.string.download_range_labeled, page.startNumber, page.endNumber)
            binding.downloadSelectRangeButton.text =
                getString(R.string.download_select_range_labeled, page.startNumber, page.endNumber)
        } else {
            binding.downloadRangeButton.setText(R.string.download_range)
            binding.downloadSelectRangeButton.setText(R.string.download_select_range)
        }
    }

    private fun ensureDownloadStatusPolling() {
        if (downloadStatusJob?.isActive == true) return
        downloadStatusJob = lifecycleScope.launch {
            while (isActive) {
                if (episodes.isNotEmpty()) {
                    submitEpisodes()
                }
                refreshActiveDownloadBanner()
                val anyCaching = episodes.any { videoCache.isCaching(seriesId, it.id) }
                delay(if (anyCaching || downloadSelectMode) 900L else 2500L)
            }
        }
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
        val pending = targets.filterNot {
            videoCache.isReady(seriesId, it.id) || videoCache.isCaching(seriesId, it.id)
        }
        val missingDanmakuForCached = if (downloadWithDanmaku) {
            targets.filter {
                videoCache.isReady(seriesId, it.id) && !offlineDanmaku.store.has(seriesId, it.id)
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
            refreshActiveDownloadBanner()
            val settings = container.settings
            if (settings.wifiOnlyNow() && !isWifi()) {
                Toast.makeText(this@DetailActivity, R.string.error_wifi_only, Toast.LENGTH_LONG).show()
                return@launch
            }
            val free = videoCache.freeSpaceBytes()
            if (free < VideoCacheManager.STORAGE_HEADROOM_BYTES) {
                Toast.makeText(this@DetailActivity, R.string.cache_low_storage, Toast.LENGTH_LONG).show()
                return@launch
            }
            val softDecode = WatchDecodePolicy.resolveSoftDecode(
                this@DetailActivity,
                settings.decodePathNow(),
            )
            val settingsCap = WatchDecodePolicy.effectiveMaxQuality(
                this@DetailActivity,
                settings.maxQualityNow(),
                softDecode = softDecode,
            )
            val streamSelector = DownloadStreamSelector(
                settingsCap = settingsCap,
                confirmAboveCap = { target -> confirmDownloadAboveCap(target, pending.size > 1) },
                resolve = { episodeId, cap ->
                    repo.stream(
                        seriesId = seriesId,
                        episodeId = episodeId,
                        preferAvc = true,
                        maxHeight = cap,
                        allowAboveCap = false,
                        allowByteVc2 = ByteVc2Native.isSupported(),
                    )
                },
            )
            val queuedIds = ArrayList<String>(pending.size)
            var skippedHighQuality = 0
            var lastError: String? = null
            for (ep in pending) {
                if (!isActive) break
                try {
                    if (videoCache.freeSpaceBytes() < VideoCacheManager.STORAGE_HEADROOM_BYTES) {
                        lastError = getString(R.string.cache_low_storage)
                        break
                    }
                    val pick = streamSelector.select(ep.id)
                    if (pick == null) {
                        skippedHighQuality++
                        continue
                    }
                    if (CacheQualityLabel.exceedsCap(pick.stream.quality, pick.usedMax)) {
                        PlayerDiagLog.w(
                            "download refuse over-cap cache q=${pick.stream.quality} " +
                                "usedMax=${pick.usedMax}p settingsCap=${settingsCap}p",
                        )
                        lastError = getString(
                            R.string.error_no_playable_under_cap,
                            settingsCap,
                        )
                        continue
                    }
                    // 本集知情越级：fragile/手表「硬扛」，高端「临时」；与播放顶栏一致
                    val stream = if (CacheQualityLabel.exceedsCap(pick.stream.quality, settingsCap)) {
                        val note = CacheQualityLabel.EpisodeNote.forDevice(
                            fragileSoc = WatchDecodePolicy.isFragileSoc(),
                            watchLike = WatchDecodePolicy.isWatchLike(this@DetailActivity),
                        )
                        pick.stream.copy(
                            quality = CacheQualityLabel.withEpisodeNote(pick.stream.quality, note),
                        )
                    } else {
                        pick.stream
                    }
                    videoCache.enqueue(
                        request = VideoCacheRequest(
                            seriesId = seriesId,
                            episodeId = ep.id,
                            seriesTitle = seriesTitle,
                            episodeNumber = ep.number,
                            cover = cover,
                        ),
                        stream = stream,
                        priority = VideoCachePriority.CURRENT,
                    )
                    if (downloadWithDanmaku) {
                        offlineDanmaku.enqueue(seriesId, ep.id)
                    }
                    queuedIds += ep.id
                    if (mode != DownloadEnqueueMode.FULL_SEASON) {
                        downloadChecked.remove(ep.id)
                    }
                    submitEpisodes()
                } catch (err: Exception) {
                    if (err is kotlinx.coroutines.CancellationException) throw err
                    lastError = if (VideoCacheManager.isNoSpace(err)) {
                        getString(R.string.cache_low_storage)
                    } else {
                        err.message ?: getString(R.string.error_generic)
                    }
                }
            }
            if (missingDanmakuForCached.isNotEmpty()) {
                missingDanmakuForCached.forEach { ep ->
                    offlineDanmaku.enqueue(seriesId, ep.id)
                }
            }
            val queued = queuedIds.size
            if (queued > 0 && mode != DownloadEnqueueMode.FULL_SEASON) {
                downloadChecked.removeAll(queuedIds.toSet())
            }
            val message = when {
                skippedHighQuality > 0 && queued > 0 ->
                    getString(R.string.download_queued_with_high_quality_skips, queued, skippedHighQuality)
                skippedHighQuality > 0 && lastError != null ->
                    getString(R.string.download_high_quality_skipped_with_error, skippedHighQuality, lastError)
                skippedHighQuality > 0 ->
                    getString(R.string.download_high_quality_skipped, skippedHighQuality)
                queued > 0 -> when (mode) {
                    DownloadEnqueueMode.FULL_SEASON -> getString(
                        if (downloadWithDanmaku) R.string.download_season_queued_with_danmaku else R.string.download_season_queued,
                        queued,
                    )
                    DownloadEnqueueMode.CURRENT_RANGE -> getString(
                        if (downloadWithDanmaku) R.string.download_range_queued_with_danmaku else R.string.download_range_queued,
                        queued,
                    )
                    DownloadEnqueueMode.CHECKED -> getString(
                        if (downloadWithDanmaku) R.string.download_queued_with_danmaku else R.string.download_queued,
                        queued,
                    )
                }
                lastError != null -> getString(R.string.cache_failed, lastError)
                else -> null
            }
            if (message != null) {
                Toast.makeText(
                    this@DetailActivity,
                    message,
                    if (queued == 0) Toast.LENGTH_LONG else Toast.LENGTH_SHORT,
                ).show()
            }
            submitEpisodes()
            refreshActiveDownloadBanner()
            ensureDownloadStatusPolling()
        }
    }

    private suspend fun confirmLargeBatchDownload(count: Int): Boolean =
        suspendCancellableCoroutine { cont ->
            val danmakuNote = getString(
                if (downloadWithDanmaku) R.string.download_with_danmaku_short else R.string.download_video_only_short,
            )
            val dialog = WatchAlertDialogs.builder(this)
                .setTitle(R.string.download_large_batch_title)
                .setMessage(getString(R.string.download_large_batch_message, count, danmakuNote))
                .setPositiveButton(R.string.download_large_batch_confirm) { _, _ ->
                    if (cont.isActive) cont.resume(true)
                }
                .setNegativeButton(R.string.download_cancel) { _, _ ->
                    if (cont.isActive) cont.resume(false)
                }
                .setOnCancelListener {
                    if (cont.isActive) cont.resume(false)
                }
                .create()
            WatchAlertDialogs.show(this, dialog)
            cont.invokeOnCancellation {
                runCatching { dialog.dismiss() }
            }
        }

    private suspend fun confirmDownloadAboveCap(targetQuality: Int, multipleEpisodes: Boolean): Boolean =
        suspendCancellableCoroutine { cont ->
            val message = if (multipleEpisodes) {
                getString(
                    R.string.download_high_quality_batch_message,
                    targetQuality,
                    DownloadStreamSelector.MAX_FALLBACK_QUALITY,
                )
            } else {
                getString(R.string.download_high_quality_single_message, targetQuality)
            }
            val dialog = WatchAlertDialogs.builder(this)
                .setTitle(R.string.download_high_quality_title)
                .setMessage(message)
                .setPositiveButton(
                    if (multipleEpisodes) R.string.download_high_quality_batch_allow else R.string.download_action,
                ) { _, _ ->
                    if (cont.isActive) cont.resume(true)
                }
                .setNegativeButton(R.string.download_high_quality_skip) { _, _ ->
                    if (cont.isActive) cont.resume(false)
                }
                .setOnCancelListener {
                    if (cont.isActive) cont.resume(false)
                }
                .create()
            WatchAlertDialogs.show(this, dialog)
            cont.invokeOnCancellation {
                runCatching { dialog.dismiss() }
            }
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
        binding.seriesIntro.contentDescription = getString(R.string.synopsis_collapse)
    }

    private fun updateSynopsisExpansionControl() {
        if (synopsisExpanded) {
            binding.seriesIntro.contentDescription = getString(R.string.synopsis_collapse)
            return
        }
        val layout = binding.seriesIntro.layout
        val lineCount = layout?.lineCount ?: 0
        val lastLine = lineCount - 1
        synopsisExpandable = lineCount > SYNOPSIS_COLLAPSED_LINES || (
            lastLine >= SYNOPSIS_COLLAPSED_LINES - 1 &&
                layout?.getEllipsisCount(lastLine)?.let { it > 0 } == true
            )
        binding.seriesIntro.contentDescription = if (synopsisExpandable) {
            getString(R.string.synopsis_expand)
        } else {
            null
        }
    }

    private fun showCoverPreview() {
        val coverUrl = CoverUrls.normalize(cover).ifBlank { cover }
        if (coverUrl.isBlank()) return

        val metrics = resources.displayMetrics
        val padding = WatchUi.dp(this, 12f)
        val dialogWidth = minOf(
            WatchUi.dialogContentWidthPx(this),
            WatchUi.dp(this, COVER_PREVIEW_MAX_WIDTH_DP),
        )
        val imageWidth = (dialogWidth - padding * 2).coerceAtLeast(WatchUi.dp(this, 120f))
        val imageHeight = minOf(
            (imageWidth * COVER_PREVIEW_ASPECT_RATIO).toInt(),
            (metrics.heightPixels * COVER_PREVIEW_MAX_HEIGHT_FRACTION).toInt(),
        ).coerceAtLeast(WatchUi.dp(this, 160f))
        val image = ImageView(this).apply {
            contentDescription = getString(R.string.cover_preview_title, seriesTitle)
            scaleType = ImageView.ScaleType.FIT_CENTER
            background = ContextCompat.getDrawable(this@DetailActivity, R.drawable.bg_cover)
            clipToOutline = true
            load(coverUrl) {
                size(imageWidth, imageHeight)
                crossfade(false)
                transformations(RoundedCornersTransformation(resources.displayMetrics.density * 8f))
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
        image.setOnClickListener { dialog.dismiss() }
        dialog.setOnShowListener {
            dialog.window?.let { window ->
                window.setLayout(dialogWidth, WindowManager.LayoutParams.WRAP_CONTENT)
                window.setBackgroundDrawableResource(R.drawable.bg_alert_dialog)
            }
        }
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
        val display = tags.filterNot(::isMeta).take(3).ifEmpty {
            listOf(getString(R.string.chip_short))
        }
        val padH = WatchUi.dp(this, 6f)
        val padV = WatchUi.dp(this, 2f)
        val gap = WatchUi.dp(this, 4f)
        display.forEachIndexed { index, label ->
            val chip = TextView(this).apply {
                text = label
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
        closeReviewImageViewer(restoreSheet = false)
        updateReviewsSheetHeight()
        reviewsSheetWasOpen = true
        binding.reviewsScrim.visibility = View.VISIBLE
        binding.reviewsSheet.visibility = View.VISIBLE
        if (!reviewsLoadedOnce) {
            loadReviews(append = false)
        } else {
            showReviewsContentState()
        }
    }

    private fun updateReviewsSheetHeight() {
        val viewportH = binding.detailRoot.height.takeIf { it > 0 } ?: resources.displayMetrics.heightPixels
        val isLandscape =
            resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE
        val targetH = CommentUiFormat.sheetListHeightPx(
            viewportHeightPx = viewportH,
            isLandscape = isLandscape,
            density = resources.displayMetrics.density,
        )
        val lp = binding.reviewsListContainer.layoutParams
        if (lp != null && lp.height != targetH) {
            lp.height = targetH
            binding.reviewsListContainer.layoutParams = lp
        }
    }

    private fun updateReviewsSheetTitle() {
        val countLabel = CommentUiFormat.formatCount(reviewsTotalCount)
        binding.reviewsSheetTitle.text = when {
            reviewsFromEpisodeFallback && countLabel.isNotEmpty() ->
                getString(R.string.series_reviews_fallback_with_count, countLabel)
            reviewsFromEpisodeFallback ->
                getString(R.string.series_reviews_fallback)
            countLabel.isNotEmpty() ->
                getString(R.string.series_reviews_with_count, countLabel)
            else ->
                getString(R.string.series_reviews)
        }
    }

    private fun closeReviewsSheet() {
        closeReviewImageViewer(restoreSheet = false)
        reviewsSheetWasOpen = false
        binding.reviewsSheet.visibility = View.GONE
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
        binding.reviewsList.scrollToPosition(0)
        closeReviewsSheet()
    }

    /** 剧评附图全屏：盖住 sheet；关闭后若仍在剧评流程则恢复 sheet。 */
    private fun openReviewImageViewer(image: com.hongguo.watch.upstream.EpisodeCommentImage) {
        val candidates = CoverUrls.candidates(image.fullUrl, image.thumbUrl)
        reviewsSheetWasOpen = binding.reviewsSheet.visibility == View.VISIBLE || reviewsSheetWasOpen
        binding.reviewsSheet.visibility = View.GONE
        binding.reviewsScrim.visibility = View.GONE
        binding.reviewImageViewer.visibility = View.VISIBLE
        binding.reviewImageViewer.bringToFront()
        binding.reviewImageViewer.elevation = 48f
        binding.reviewImageError.visibility = View.GONE
        binding.reviewImageLoading.visibility = View.VISIBLE
        binding.reviewImageFull.setImageDrawable(null)
        if (candidates.isEmpty()) {
            binding.reviewImageLoading.visibility = View.GONE
            binding.reviewImageError.visibility = View.VISIBLE
            return
        }
        loadReviewFullImage(candidates, 0)
    }

    private fun loadReviewFullImage(candidates: List<String>, index: Int) {
        val url = candidates.getOrNull(index)
        if (url == null) {
            binding.reviewImageLoading.visibility = View.GONE
            binding.reviewImageError.visibility = View.VISIBLE
            return
        }
        binding.reviewImageFull.load(url) {
            crossfade(false)
            listener(
                onSuccess = { _, _ ->
                    binding.reviewImageLoading.visibility = View.GONE
                    binding.reviewImageError.visibility = View.GONE
                },
                onError = { _, result ->
                    android.util.Log.w(
                        "CommentImage",
                        "review full failed [$index/${candidates.size}] host=${runCatching { java.net.URI(url).host }.getOrNull()} " +
                            "path=${runCatching { java.net.URI(url).path }.getOrNull()} err=${result.throwable}",
                    )
                    if (index + 1 < candidates.size) {
                        loadReviewFullImage(candidates, index + 1)
                    } else {
                        binding.reviewImageLoading.visibility = View.GONE
                        binding.reviewImageError.visibility = View.VISIBLE
                    }
                },
            )
        }
    }

    private fun closeReviewImageViewer(restoreSheet: Boolean = true) {
        if (binding.reviewImageViewer.visibility != View.VISIBLE) return
        binding.reviewImageViewer.visibility = View.GONE
        binding.reviewImageLoading.visibility = View.GONE
        binding.reviewImageError.visibility = View.GONE
        binding.reviewImageFull.setImageDrawable(null)
        if (restoreSheet && reviewsSheetWasOpen) {
            binding.reviewsScrim.visibility = View.VISIBLE
            binding.reviewsSheet.visibility = View.VISIBLE
        }
    }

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
            Toast.makeText(this, R.string.comment_digg_need_login, Toast.LENGTH_SHORT).show()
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
                // 回滚到请求前快照
                reviewAdapter.patch(snapshot.id) { snapshot }
                com.hongguo.watch.player.PlayerDiagLog.e(
                    "review digg failed id=${snapshot.id} book=$seriesId like=$like fallback=$useVideoCommentApi",
                    error,
                )
                Toast.makeText(this@DetailActivity, R.string.comment_digg_failed, Toast.LENGTH_SHORT)
                    .show()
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
            binding.reviewsLoading.visibility = View.VISIBLE
            binding.reviewsEmpty.visibility = View.GONE
            binding.reviewsError.visibility = View.GONE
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
                showReviewsContentState()
            } catch (_: Exception) {
                if (!append && reviewAdapter.commentCount() == 0) {
                    showReviewsError()
                } else if (append) {
                    reviewAdapter.setFooterState(EpisodeCommentAdapter.FooterState.ERROR)
                }
            } finally {
                reviewsLoading = false
                binding.reviewsLoading.visibility = View.GONE
            }
        }
    }

    private fun showReviewsContentState() {
        binding.reviewsLoading.visibility = View.GONE
        binding.reviewsError.visibility = View.GONE
        if (reviewAdapter.commentCount() == 0) {
            binding.reviewsEmpty.visibility = View.VISIBLE
            binding.reviewsList.visibility = View.INVISIBLE
        } else {
            binding.reviewsEmpty.visibility = View.GONE
            binding.reviewsList.visibility = View.VISIBLE
        }
    }

    private fun showReviewsError() {
        binding.reviewsLoading.visibility = View.GONE
        binding.reviewsEmpty.visibility = View.GONE
        binding.reviewsError.visibility = View.VISIBLE
        binding.reviewsList.visibility = View.INVISIBLE
    }

    private suspend fun loadRelated() {
        val rows = runCatching { repo.related(seriesId, seriesTitle) }.getOrDefault(emptyList())
        if (rows.isEmpty()) {
            binding.relatedLabel.visibility = View.GONE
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
        binding.favoriteButton.setImageResource(
            if (favorited) R.drawable.ic_favorite else R.drawable.ic_favorite_border,
        )
        val countLabel = ChaseUpdatePolicy.formatCollectCount(collectCount)
        binding.favoriteAction.text = when {
            compactDetail -> getString(if (favorited) R.string.favorite_added else R.string.favorite)
            countLabel.isNotEmpty() && favorited ->
                getString(R.string.favorite_added_with_count, countLabel)
            countLabel.isNotEmpty() -> getString(R.string.favorite_with_count, countLabel)
            favorited -> getString(R.string.favorite_added)
            else -> getString(R.string.favorite)
        }
        binding.favoriteAction.setTextColor(
            ContextCompat.getColor(
                this,
                if (favorited) R.color.accent else R.color.text_primary,
            ),
        )
        binding.favoriteAction.contentDescription = binding.favoriteAction.text
        binding.detailFavoriteCount.visibility =
            if (compactDetail && countLabel.isNotEmpty()) View.VISIBLE else View.GONE
        if (compactDetail && countLabel.isNotEmpty()) {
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

    private fun isWifi(): Boolean {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val network = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(network) ?: return false
        return caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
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

    companion object {
        private const val SYNOPSIS_COLLAPSED_LINES = 3
        private const val LARGE_BATCH_CONFIRM_THRESHOLD = 30
        private const val COVER_PREVIEW_MAX_WIDTH_DP = 280f
        private const val COVER_PREVIEW_ASPECT_RATIO = 4f / 3f
        private const val COVER_PREVIEW_MAX_HEIGHT_FRACTION = 0.7f

        const val EXTRA_SERIES_ID = "series_id"
        const val EXTRA_SERIES_TITLE = "series_title"
        const val EXTRA_COVER = "cover"
        const val EXTRA_INTRO = "intro"
        const val EXTRA_SOURCE = "source"
        const val EXTRA_TAGS = "tags"
    }
}
