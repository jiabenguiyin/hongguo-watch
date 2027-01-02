package com.hongguo.watch.ui

import android.annotation.SuppressLint
import android.graphics.Outline
import android.text.TextUtils
import android.view.GestureDetector
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.constraintlayout.widget.ConstraintLayout
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import androidx.core.view.updateLayoutParams
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import coil.dispose
import coil.load
import com.hongguo.watch.R
import com.hongguo.watch.data.CoverUrls
import com.hongguo.watch.data.model.Audiobook
import com.hongguo.watch.data.model.Series
import com.hongguo.watch.data.reader.Novel
import com.hongguo.watch.data.ChaseUpdatePolicy
import com.hongguo.watch.databinding.ItemAiSearchPromptBinding
import com.hongguo.watch.databinding.ItemAiSearchResultBinding
import com.hongguo.watch.databinding.ItemAiSearchSummaryBinding
import com.hongguo.watch.databinding.ItemAudiobookBinding
import com.hongguo.watch.databinding.ItemAudiobookPosterBinding
import com.hongguo.watch.databinding.ItemBannerBinding
import com.hongguo.watch.databinding.ItemDiscoveryStripBinding
import com.hongguo.watch.databinding.ItemHotSearchBinding
import com.hongguo.watch.databinding.ItemLibraryPosterBinding
import com.hongguo.watch.databinding.ItemLoadingFooterBinding
import com.hongguo.watch.databinding.ItemNovelBinding
import com.hongguo.watch.databinding.ItemNovelPosterBinding
import com.hongguo.watch.databinding.ItemRoundFeedBinding
import com.hongguo.watch.databinding.ItemSearchHistoryBinding
import com.hongguo.watch.databinding.ItemSectionHeaderBinding
import com.hongguo.watch.databinding.ItemSeriesBinding
import kotlin.math.abs

/**
 * 手表首屏：小尺寸 decode + clip 圆角，避免 Coil RoundedCornersTransformation
 * 在一次绑多行时拖住列表（列表不必等所有封面就绪）。
 *
 * - 只用 [CoverUrls.normalize] 结果，禁止回退到原始 HEIC（手表无解码 → 永久黑块）。
 * - 失败自动重试；仍失败用可见失败底，避免与纯黑「卡住」混淆。
 */
private const val COVER_RETRY_MAX = 2
private const val COVER_RETRY_DELAY_MS = 400L

/** 圆表将书名与章节数放在封面下沿，避免封面和标题相加高过表盘可读区。 */
internal fun ItemNovelPosterBinding.fitRoundPoster() {
    if (!WatchUi.useRoundLayout(root.context)) return
    posterCover.updateLayoutParams<ConstraintLayout.LayoutParams> { dimensionRatio = "H,5:6" }
    posterTitle.minLines = 1
    posterLabels.onRoundCover(posterCover)
}

private fun LinearLayout.onRoundCover(cover: ImageView) {
    val inset = WatchUi.dp(context, 4f)
    updateLayoutParams<ConstraintLayout.LayoutParams> {
        topToBottom = ConstraintLayout.LayoutParams.UNSET
        bottomToBottom = cover.id
        topMargin = 0
    }
    setPadding(inset, inset * 3, inset, inset)
    setBackgroundResource(R.drawable.bg_round_poster_caption)
}

internal fun ImageView.loadCoverFast(
    url: String?,
    width: Int,
    height: Int,
    radiusDp: Float,
    placeholderRes: Int = R.drawable.bg_cover_placeholder,
    errorRes: Int = R.drawable.bg_cover_failed,
    bookCover: Boolean = false,
) {
    val radiusPx = resources.displayMetrics.density * radiusDp
    clipToOutline = true
    outlineProvider = object : ViewOutlineProvider() {
        override fun getOutline(view: View, outline: Outline) {
            outline.setRoundRect(
                0,
                0,
                view.width.coerceAtLeast(1),
                view.height.coerceAtLeast(1),
                radiusPx,
            )
        }
    }
    (getTag(R.id.tag_cover_retry_runnable) as? Runnable)?.let { removeCallbacks(it) }
    setTag(R.id.tag_cover_retry_runnable, null)

    // 勿 ifBlank { raw }：HEIC 无法改写时 normalize 已返回空，回退 raw 会再黑死。
    val displayUrl = CoverUrls.normalize(url.orEmpty()).ifBlank {
        // The official novel sometimes only supplies a HEIC image. Keep its original URL intact
        // on devices that can decode it, and retain a book-specific fallback elsewhere.
        url?.takeIf { bookCover && android.os.Build.VERSION.SDK_INT >= 28 && it.startsWith("https://") }
    }
    if (displayUrl == null) {
        dispose()
        setImageResource(errorRes)
        contentDescription = context.getString(R.string.cover_load_failed_hint)
        return
    }
    contentDescription = null

    fun enqueue(attempt: Int) {
        load(displayUrl) {
            size(width, height)
            if (this@loadCoverFast is BannerCoverView) scale(coil.size.Scale.FILL)
            crossfade(false)
            placeholder(placeholderRes)
            error(errorRes)
            listener(
                onSuccess = { _, _ ->
                    (getTag(R.id.tag_cover_retry_runnable) as? Runnable)?.let { removeCallbacks(it) }
                    setTag(R.id.tag_cover_retry_runnable, null)
                    contentDescription = null
                },
                onError = { _, _ ->
                    if (attempt >= COVER_RETRY_MAX || bookCover) {
                        contentDescription = context.getString(R.string.cover_load_failed_hint)
                        return@listener
                    }
                    val retry = Runnable { enqueue(attempt + 1) }
                    setTag(R.id.tag_cover_retry_runnable, retry)
                    postDelayed(retry, COVER_RETRY_DELAY_MS * (attempt + 1))
                },
            )
        }
    }
    enqueue(0)
}

sealed class HomeRow {
    data class Banner(
        val items: List<Series>,
        val pageIndex: Int = 0,
    ) : HomeRow() {
        init {
            require(items.isNotEmpty()) { "Banner needs at least one series" }
        }
    }

    data class Header(
        val title: String,
        val subtitle: String = "",
        val showMore: Boolean = false,
        val actionLabel: String = "",
        val onAction: (() -> Unit)? = null,
    ) : HomeRow()

    data class Item(
        val series: Series,
        /** 榜单名次；非空时显示左侧序号并隐藏圆形播放。 */
        val rank: Int? = null,
        /** 非 null 时显示行内 ♡；true=已收藏。 */
        val favorited: Boolean? = null,
        /** 0–100；非 null 时显示行内细进度条。 */
        val progressPercent: Int? = null,
        val watchedEpisode: Int? = null,
        val totalEpisodes: Int? = null,
        val selected: Boolean = false,
        val metaLabel: String? = null,
        val roundFeed: Boolean = false,
    ) : HomeRow()

    data class SearchHotWord(
        val rank: Int,
        val title: String,
        val series: Series,
    ) : HomeRow()

    data class SearchDiscoveryStrip(
        val items: List<Series>,
    ) : HomeRow()

    /** 最近搜索关键词；点击复用，长按删除。 */
    data class SearchHistory(
        val queries: List<String>,
        val onPick: (String) -> Unit,
        val onRemove: (String) -> Unit,
    ) : HomeRow()

    /**
     * 库收藏等三列海报。
     * 默认 meta 为进度「已看集/总集」；[metaLabel] 非空时覆盖。
     * [rank] 非空时在封面左上显示名次角标（榜单，不用 meta 塞序号）。
     * [progressPercent] 非空时在封面底边画细进度条（历史）。
     * [recentWatching] 为「最近在看」角标（历史最新一条）。
     */
    data class Poster(
        val series: Series,
        val watchedEpisode: Int? = null,
        val totalEpisodes: Int? = null,
        val hasUpdate: Boolean = false,
        val selected: Boolean = false,
        val metaLabel: String? = null,
        val rank: Int? = null,
        val progressPercent: Int? = null,
        val recentWatching: Boolean = false,
    ) : HomeRow()

    /** AI 搜剧总览卡 / 状态卡 / 降级入口卡（通栏）。 */
    data class AiSummary(
        val title: String,
        val summary: String = "",
        val loading: Boolean = false,
        val actionLabel: String = "",
        val onAction: (() -> Unit)? = null,
        val expanded: Boolean = false,
        val question: Boolean = false,
    ) : HomeRow()

    /** AI 搜剧单部推荐卡（封面 + 评分/集数 + AI 推荐理由，通栏）。 */
    data class AiResult(
        val series: Series,
        val reason: String = "",
    ) : HomeRow()

    /** AI 搜剧快捷示例词（点按即搜，免小屏打字，通栏）。 */
    data class AiPrompt(
        val prompt: String,
        val onTap: (String) -> Unit,
    ) : HomeRow()

    /** 有声书条目卡（通栏，支持听书首页 / 搜索 / 最近听 / 离线缓存）。 */
    data class AudiobookRow(
        val book: Audiobook,
        val badgeText: String = "",
        val metaOverride: String = "",
        val onTap: (Audiobook) -> Unit,
        val onLongPress: ((Audiobook) -> Boolean)? = null,
        val swipeDeleteLabel: Int = R.string.library_delete,
        val onSwipeDelete: ((Audiobook) -> Unit)? = null,
    ) : HomeRow()

    /** 听书频道海报模式；复用 [AudiobookRow] 的回调与元数据。 */
    data class AudiobookPoster(val row: AudiobookRow) : HomeRow()

    /** 小说条目卡（首页搜索「小说」芯片结果与发现）。 */
    data class NovelRow(
        val novel: Novel,
        val onTap: (Novel) -> Unit,
    ) : HomeRow()

    /** 小说搜索结果海报模式；复用 [NovelRow] 回调。 */
    data class NovelPoster(val row: NovelRow) : HomeRow()

    /** 触底续页提示；通栏，不参与 snapshot / 滚动复位。 */
    data object LoadingFooter : HomeRow()
}

class SeriesListAdapter(
    private val onFavoriteClick: ((Series, Boolean) -> Unit)? = null,
    private val onHotWordClick: ((Series) -> Unit)? = null,
    private val onDiscoveryClick: ((Series) -> Unit)? = null,
    private val onHeaderAction: (() -> Unit)? = null,
    /** 历史「续」：续播；缺省与 [onClick] 相同。 */
    private val onResumeClick: ((Series) -> Unit)? = null,
    /** 历史长按删除等。 */
    private val onItemLongClick: ((Series) -> Boolean)? = null,
    /** 库列表左滑后点击删除操作。 */
    private val onItemSwipeDelete: ((Series) -> Unit)? = null,
    private val onSelectionToggle: ((Series) -> Unit)? = null,
    /** 续页失败页脚点击重试。 */
    private val onLoadingFooterClick: (() -> Unit)? = null,
    private val onClick: (Series) -> Unit,
) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
    private val rows = mutableListOf<HomeRow>()
    private var loadingFooterVisible: Boolean = false
    private var loadingFooterMode: HomeFeedLoadMoreUi.State = HomeFeedLoadMoreUi.State.LOADING
    var showResumeHint: Boolean = false
        set(value) {
            if (field != value) {
                field = value
                notifyDataSetChanged()
            }
        }
    /** 收藏批量编辑：海报显示勾选框，点击改选中态。 */
    var selectionMode: Boolean = false
        set(value) {
            if (field != value) {
                field = value
                notifyDataSetChanged()
            }
        }
    var swipeActionsEnabled: Boolean = false
        set(value) {
            if (field != value) {
                field = value
                notifyDataSetChanged()
            }
        }

    fun submit(rows: List<HomeRow>) {
        val keepFooter = loadingFooterVisible
        this.rows.clear()
        this.rows.addAll(rows.filterNot { it is HomeRow.LoadingFooter })
        if (keepFooter) this.rows += HomeRow.LoadingFooter
        notifyDataSetChanged()
    }

    /** 切 Tab 保留用：拷贝当前行（不含续页 footer）。 */
    fun snapshotRows(): List<HomeRow> = rows.filterNot { it is HomeRow.LoadingFooter }

    fun itemAt(position: Int): HomeRow? = rows.getOrNull(position)

    /** Only used by an explicit retry in the assistant. Keep earlier turns and their scroll anchors. */
    fun removeAnswerTail(from: Int) {
        if (from !in rows.indices || rows[from] !is HomeRow.AiSummary && rows[from] !is HomeRow.AiPrompt) return
        val count = rows.size - from
        rows.subList(from, rows.size).clear()
        notifyItemRangeRemoved(from, count)
    }

    /** Update only the current answer. Rebinding previous cards on each token reloads their covers. */
    fun updateAnswer(index: Int, row: HomeRow.AiSummary) {
        if (rows.getOrNull(index) !is HomeRow.AiSummary || rows[index] == row) return
        rows[index] = row
        notifyItemChanged(index)
    }

    /** 不含 LoadingFooter 的内容行数（预取距离用）。 */
    fun contentItemCount(): Int = rows.count { it !is HomeRow.LoadingFooter }

    /**
     * 列表底部续页提示；用 insert/remove，避免 submit 造成跳顶。
     * [mode] 为 [HomeFeedLoadMoreUi.State.HIDDEN] 时摘掉；失败态可点重试。
     */
    fun setLoadingFooterVisible(visible: Boolean) {
        setLoadingFooter(
            if (visible) HomeFeedLoadMoreUi.State.LOADING else HomeFeedLoadMoreUi.State.HIDDEN,
        )
    }

    fun setLoadingFooter(mode: HomeFeedLoadMoreUi.State) {
        val want = mode != HomeFeedLoadMoreUi.State.HIDDEN && contentItemCount() > 0
        val nextMode = if (want) mode else HomeFeedLoadMoreUi.State.HIDDEN
        if (want == loadingFooterVisible) {
            if (!want && rows.lastOrNull() is HomeRow.LoadingFooter) {
                val idx = rows.lastIndex
                rows.removeAt(idx)
                notifyItemRemoved(idx)
                loadingFooterMode = HomeFeedLoadMoreUi.State.HIDDEN
                return
            }
            if (want && loadingFooterMode != nextMode) {
                loadingFooterMode = nextMode
                val idx = rows.indexOfLast { it is HomeRow.LoadingFooter }
                if (idx >= 0) notifyItemChanged(idx)
            }
            return
        }
        if (want) {
            loadingFooterVisible = true
            loadingFooterMode = nextMode
            rows += HomeRow.LoadingFooter
            notifyItemInserted(rows.lastIndex)
        } else {
            loadingFooterVisible = false
            loadingFooterMode = HomeFeedLoadMoreUi.State.HIDDEN
            val idx = rows.indexOfLast { it is HomeRow.LoadingFooter }
            if (idx >= 0) {
                rows.removeAt(idx)
                notifyItemRemoved(idx)
            }
        }
    }

    fun appendItems(items: List<HomeRow.Item>) {
        appendRows(items)
    }

    /** 首页续页：插在 LoadingFooter 之前，避免把提示顶上去再跳。 */
    fun appendRows(more: List<HomeRow>) {
        if (more.isEmpty()) return
        val footerIdx = rows.indexOfLast { it is HomeRow.LoadingFooter }
        if (footerIdx >= 0) {
            rows.addAll(footerIdx, more)
            notifyItemRangeInserted(footerIdx, more.size)
        } else {
            val start = rows.size
            rows.addAll(more)
            notifyItemRangeInserted(start, more.size)
        }
    }

    /** 更新某剧收藏态（历史行 ♡），找不到则忽略。 */
    fun setFavorited(seriesId: String, favorited: Boolean) {
        val index = rows.indexOfFirst { row ->
            row is HomeRow.Item && row.series.id == seriesId && row.favorited != null
        }
        if (index < 0) return
        val old = rows[index] as HomeRow.Item
        if (old.favorited == favorited) return
        rows[index] = old.copy(favorited = favorited)
        notifyItemChanged(index)
    }

    fun itemCountRows(): Int = rows.size

    override fun getItemViewType(position: Int): Int = when (val row = rows[position]) {
        is HomeRow.Banner -> 0
        is HomeRow.Header -> 1
        is HomeRow.Item -> if (row.roundFeed) 7 else 2
        is HomeRow.SearchHotWord -> 3
        is HomeRow.SearchDiscoveryStrip -> 4
        is HomeRow.Poster -> 5
        is HomeRow.LoadingFooter -> 6
        is HomeRow.AiSummary -> 8
        is HomeRow.AiResult -> 9
        is HomeRow.AiPrompt -> 10
    is HomeRow.AudiobookRow -> 11
    is HomeRow.NovelRow -> 12
    is HomeRow.SearchHistory -> 13
    is HomeRow.AudiobookPoster -> 14
    is HomeRow.NovelPoster -> 15
}

    /** GridLayoutManager：海报占 1 列，其它行通栏。 */
    fun spanSizeFor(position: Int, spanCount: Int): Int {
        if (position !in rows.indices) return spanCount
    return if (rows[position] is HomeRow.Poster ||
        rows[position] is HomeRow.AudiobookPoster ||
        rows[position] is HomeRow.NovelPoster
    ) 1 else spanCount
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return when (viewType) {
            0 -> BannerHolder(ItemBannerBinding.inflate(inflater, parent, false), parent)
            1 -> HeaderHolder(ItemSectionHeaderBinding.inflate(inflater, parent, false))
            3 -> HotWordHolder(ItemHotSearchBinding.inflate(inflater, parent, false))
            4 -> DiscoveryStripHolder(ItemDiscoveryStripBinding.inflate(inflater, parent, false))
            5 -> PosterHolder(ItemLibraryPosterBinding.inflate(inflater, parent, false), parent)
            6 -> LoadingFooterHolder(ItemLoadingFooterBinding.inflate(inflater, parent, false))
            7 -> RoundFeedHolder(ItemRoundFeedBinding.inflate(inflater, parent, false))
            8 -> AiSummaryHolder(ItemAiSearchSummaryBinding.inflate(inflater, parent, false))
            9 -> AiResultHolder(ItemAiSearchResultBinding.inflate(inflater, parent, false))
            10 -> AiPromptHolder(ItemAiSearchPromptBinding.inflate(inflater, parent, false))
        11 -> AudiobookHolder(ItemAudiobookBinding.inflate(inflater, parent, false))
        12 -> NovelHolder(ItemNovelBinding.inflate(inflater, parent, false))
        13 -> SearchHistoryHolder(ItemSearchHistoryBinding.inflate(inflater, parent, false))
        14 -> AudiobookPosterHolder(ItemAudiobookPosterBinding.inflate(inflater, parent, false))
        15 -> NovelPosterHolder(ItemNovelPosterBinding.inflate(inflater, parent, false))
        else -> ItemHolder(ItemSeriesBinding.inflate(inflater, parent, false))
        }
    }

    override fun getItemCount(): Int = rows.size

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        when (val row = rows[position]) {
            is HomeRow.Banner -> (holder as BannerHolder).bind(row)
            is HomeRow.Header -> (holder as HeaderHolder).bind(row)
            is HomeRow.Item -> if (holder is RoundFeedHolder) holder.bind(row) else (holder as ItemHolder).bind(row)
            is HomeRow.SearchHotWord -> (holder as HotWordHolder).bind(row)
            is HomeRow.SearchDiscoveryStrip -> (holder as DiscoveryStripHolder).bind(row)
            is HomeRow.Poster -> (holder as PosterHolder).bind(row)
            is HomeRow.LoadingFooter -> (holder as LoadingFooterHolder).bind(loadingFooterMode)
            is HomeRow.AiSummary -> (holder as AiSummaryHolder).bind(row)
            is HomeRow.AiResult -> (holder as AiResultHolder).bind(row)
            is HomeRow.AiPrompt -> (holder as AiPromptHolder).bind(row)
        is HomeRow.AudiobookRow -> (holder as AudiobookHolder).bind(row)
        is HomeRow.AudiobookPoster -> (holder as AudiobookPosterHolder).bind(row.row)
        is HomeRow.NovelRow -> (holder as NovelHolder).bind(row)
        is HomeRow.NovelPoster -> (holder as NovelPosterHolder).bind(row.row)
        is HomeRow.SearchHistory -> (holder as SearchHistoryHolder).bind(row)
        }
    }

    private inner class AiSummaryHolder(
        private val binding: ItemAiSearchSummaryBinding,
    ) : RecyclerView.ViewHolder(binding.root) {
        private val compact = WatchUi.isCompactWatch(binding.root.context)
        init { binding.root.protectRoundReadingColumn() }

        fun bind(row: HomeRow.AiSummary) {
            val continuation = !row.question && row.title.isBlank() && !row.loading && row.actionLabel.isBlank()
            binding.aiBadge.isVisible = !row.question && !continuation
            // Reclaim the one-word heading on watches so a short question and both actions fit.
            val compactQuestion = row.question && compact
            binding.aiSummaryTitle.isVisible = !compactQuestion && !continuation
            binding.aiSummaryBody.contentDescription = if (compactQuestion) "${row.title}，${row.summary}" else null
            binding.root.setBackgroundResource(if (row.question) R.drawable.bg_watch_surface else R.drawable.bg_ai_summary_card)
            binding.aiSummaryBody.maxLines = if (row.expanded) Int.MAX_VALUE else 3
            binding.aiSummaryBody.ellipsize = if (row.expanded) null else android.text.TextUtils.TruncateAt.END
            binding.aiSummaryTitle.text = row.title
            binding.aiSummaryProgress.isVisible = row.loading
            if (row.summary.isBlank()) {
                binding.aiSummaryBody.isVisible = false
                binding.aiSummaryBody.text = ""
            } else {
                binding.aiSummaryBody.isVisible = true
                binding.aiSummaryBody.text = row.summary
            }
            if (row.actionLabel.isNotBlank() && row.onAction != null) {
                binding.aiSummaryAction.isVisible = true
                binding.aiSummaryAction.text = row.actionLabel
                binding.aiSummaryAction.setOnClickListener { row.onAction.invoke() }
                binding.root.setOnClickListener { row.onAction.invoke() }
            } else {
                binding.aiSummaryAction.isVisible = false
                binding.aiSummaryAction.setOnClickListener(null)
                binding.root.setOnClickListener(null)
                binding.root.isClickable = false
            }
        }
    }

    private inner class AiResultHolder(
        private val binding: ItemAiSearchResultBinding,
    ) : RecyclerView.ViewHolder(binding.root) {
        fun bind(row: HomeRow.AiResult) {
            val ctx = binding.root.context
            val series = row.series
            if (WatchUi.useCompactRoundLayout(ctx)) {
                binding.aiResultCover.updateLayoutParams {
                    width = WatchUi.dp(ctx, 32f)
                    height = WatchUi.dp(ctx, 43f)
                }
            }
            binding.aiResultCover.loadCoverFast(
                url = series.cover,
                width = 120,
                height = 160,
                radiusDp = 6f,
            )
            binding.aiResultTitle.text = series.title
            val metaParts = buildList {
                val primaryTag = series.tags.firstOrNull {
                    !it.contains("万") && !it.contains("热度") && !it.contains("播放")
                }
                if (!primaryTag.isNullOrBlank()) add(primaryTag)
                if (series.ratingText.isNotBlank()) add("${series.ratingText}分")
                if (series.episodeCount > 0) add("全${series.episodeCount}集")
                if (series.heatText.isNotBlank()) add("${series.heatText}热度")
            }
            val meta = metaParts.joinToString(" · ").ifBlank { seriesMetaLine(ctx, series) }
            binding.aiResultMeta.text = meta
            binding.aiResultMeta.isVisible = meta.isNotBlank()
            val reason = row.reason.trim()
            if (reason.isNotBlank()) {
                binding.aiResultReason.isVisible = true
                binding.aiResultReason.text = reason
            } else {
                binding.aiResultReason.isVisible = false
                binding.aiResultReason.text = ""
            }
            binding.root.setOnClickListener { onClick(series) }
        }
    }

private inner class AudiobookHolder(
        private val binding: ItemAudiobookBinding,
    ) : RecyclerView.ViewHolder(binding.root) {
        fun bind(row: HomeRow.AudiobookRow) {
            val ctx = binding.root.context
            val book = row.book
            if (WatchUi.useCompactRoundLayout(ctx)) {
                val size = WatchUi.dp(ctx, 34f)
                binding.audioCover.updateLayoutParams { width = size; height = size }
            }
            binding.audioCover.loadCoverFast(book.cover, width = 120, height = 120, radiusDp = 8f)
            binding.audioTitle.text = book.title
            if (row.badgeText.isNotBlank()) {
                binding.audioBadge.isVisible = true
                binding.audioBadge.text = row.badgeText
            } else {
                binding.audioBadge.isVisible = false
            }
        val meta = audiobookMeta(book, row.metaOverride)
            binding.audioMeta.text = meta
            binding.audioMeta.isVisible = meta.isNotBlank()
            binding.root.bindSwipeAction(
                label = row.swipeDeleteLabel,
                onDelete = row.onSwipeDelete?.let { del -> { del(book) } },
            )
            binding.root.setOnClickListener {
                if (binding.root.dismissAction()) return@setOnClickListener
                row.onTap(book)
            }
            binding.root.setOnLongClickListener {
                binding.root.dismissAction()
                row.onLongPress?.invoke(book) == true
            }
    }
}

private inner class AudiobookPosterHolder(
    private val binding: ItemAudiobookPosterBinding,
) : RecyclerView.ViewHolder(binding.root) {
    init {
        if (WatchUi.useRoundLayout(binding.root.context)) {
            binding.audioPosterTitle.minLines = 1
            binding.audioPosterLabels.onRoundCover(binding.audioPosterCover)
        }
    }

    fun bind(row: HomeRow.AudiobookRow) {
        val book = row.book
        binding.audioPosterCover.loadCoverFast(book.cover, width = 180, height = 180, radiusDp = 8f)
        binding.audioPosterTitle.text = book.title
        if (row.badgeText.isNotBlank()) {
            binding.audioPosterBadge.isVisible = true
            binding.audioPosterBadge.text = row.badgeText
        } else {
            binding.audioPosterBadge.isVisible = false
        }
        val meta = audiobookPosterMeta(row)
        binding.audioPosterMeta.text = meta
        binding.audioPosterMeta.isVisible = meta.isNotBlank()
        binding.root.setOnClickListener { row.onTap(book) }
        binding.root.setOnLongClickListener { row.onLongPress?.invoke(book) == true }
    }
}

private fun audiobookMeta(book: Audiobook, override: String): String = override.ifBlank {
    buildList {
        if (book.score.isNotBlank()) add("${book.score}分")
        if (book.chapterCount > 0) add("共${book.chapterCount}章")
        if (book.listenCountText.isNotBlank()) add(book.listenCountText)
        else if (book.author.isNotBlank()) add(book.author)
    }.joinToString(" · ")
}

/** 海报每列窄：最近听只留「第N章 · mm:ss」，离线只留「已缓存N章」，普通书留评分/章数。 */
private fun audiobookPosterMeta(row: HomeRow.AudiobookRow): String {
    val override = row.metaOverride.trim()
    if (override.isNotEmpty()) {
        val parts = override.split(" · ")
        return when {
            override.startsWith("已缓存") -> parts.first()
            override.startsWith("第") -> parts.take(2).joinToString(" · ")
            else -> parts.first()
        }
    }
    val book = row.book
    return buildList {
        if (book.score.isNotBlank()) add("${book.score}分")
        if (book.chapterCount > 0) add("共${book.chapterCount}章")
        if (book.score.isBlank() && book.chapterCount <= 0 && book.author.isNotBlank()) add(book.author)
    }.joinToString(" · ").ifBlank { book.author }
}

private inner class NovelPosterHolder(
    private val binding: ItemNovelPosterBinding,
) : RecyclerView.ViewHolder(binding.root) {
    init { binding.fitRoundPoster() }

    fun bind(row: HomeRow.NovelRow) {
        val novel = row.novel
        binding.posterTitle.text = novel.title
        binding.posterMeta.text = listOf(
            novel.author,
            if (novel.count > 0) "共 ${novel.count} 章" else "",
        ).filter(String::isNotBlank).joinToString(" · ")
        binding.posterCover.loadCoverFast(
            novel.cover,
            width = 180,
            height = 240,
            radiusDp = 6f,
            placeholderRes = R.drawable.bg_reader_cover,
            errorRes = R.drawable.bg_reader_cover,
            bookCover = true,
        )
        binding.root.setOnClickListener { row.onTap(novel) }
    }
}

private inner class NovelHolder(
        private val binding: ItemNovelBinding,
    ) : RecyclerView.ViewHolder(binding.root) {
        fun bind(row: HomeRow.NovelRow) {
            val novel = row.novel
            binding.title.text = novel.title
            binding.author.text = listOf(
                if (novel.count > 0) "共 ${novel.count} 章" else "",
                novel.author,
            ).filter(String::isNotBlank).joinToString(" · ")
            binding.cover.loadCoverFast(
                novel.cover,
                width = 110,
                height = 148,
                radiusDp = 5f,
                placeholderRes = R.drawable.bg_reader_cover,
                errorRes = R.drawable.bg_reader_cover,
                bookCover = true,
            )
            binding.root.setOnClickListener { row.onTap(novel) }
        }
    }

    private inner class AiPromptHolder(
        private val binding: ItemAiSearchPromptBinding,
    ) : RecyclerView.ViewHolder(binding.root) {
        fun bind(row: HomeRow.AiPrompt) {
            binding.aiPromptText.text = row.prompt
            binding.root.setOnClickListener { row.onTap(row.prompt) }
        }
    }

    private inner class LoadingFooterHolder(
        private val binding: ItemLoadingFooterBinding,
    ) : RecyclerView.ViewHolder(binding.root) {
        fun bind(mode: HomeFeedLoadMoreUi.State) {
            val ctx = binding.root.context
            when (mode) {
                HomeFeedLoadMoreUi.State.SLOW -> {
                    binding.loadingFooterProgress.visibility = View.VISIBLE
                    binding.loadingFooterText.setText(R.string.home_feed_loading_slow)
                    binding.loadingFooterText.setTextColor(
                        ContextCompat.getColor(ctx, R.color.text_secondary),
                    )
                    binding.root.isClickable = false
                    binding.root.setOnClickListener(null)
                }
                HomeFeedLoadMoreUi.State.FAILED, HomeFeedLoadMoreUi.State.RETRY_HOME,
                HomeFeedLoadMoreUi.State.CONTINUE -> {
                    binding.loadingFooterProgress.visibility = View.GONE
                    binding.loadingFooterText.setText(when (mode) {
                        HomeFeedLoadMoreUi.State.RETRY_HOME -> R.string.recommend_retry
                        HomeFeedLoadMoreUi.State.CONTINUE -> R.string.recommend_continue
                        else -> R.string.home_feed_load_failed
                    })
                    binding.loadingFooterText.setTextColor(
                        ContextCompat.getColor(ctx, R.color.accent),
                    )
                    binding.root.isClickable = true
                    binding.root.setOnClickListener { onLoadingFooterClick?.invoke() }
                }
                else -> {
                    binding.loadingFooterProgress.visibility = View.VISIBLE
                    binding.loadingFooterText.setText(R.string.home_feed_loading_more)
                    binding.loadingFooterText.setTextColor(
                        ContextCompat.getColor(ctx, R.color.text_secondary),
                    )
                    binding.root.isClickable = false
                    binding.root.setOnClickListener(null)
                }
            }
        }
    }

    private inner class BannerHolder(
        private val binding: ItemBannerBinding,
        parent: ViewGroup,
    ) : RecyclerView.ViewHolder(binding.root) {
        init {
            val context = binding.root.context
            binding.root.clipToOutline = true
            // 矮方屏按导航栏之间的实际可用高度收紧横幅，保留集数和轮播点。
            val height = WatchPresentation.bannerHeight(
                viewport = parent.height.takeIf { it > 0 } ?: parent.measuredHeight,
                minimum = WatchUi.dp(context, 64f),
                normal = WatchUi.dp(context, 112f),
            )
            binding.root.updateLayoutParams { this.height = height }
            if (WatchUi.isRectangularWatch(context)) {
                binding.bannerTitle.apply {
                    textSize = 13f
                    includeFontPadding = false
                    // 有足够高度再折行，保留集数、轮播点和封面。
                    maxLines = if (height >= 2 * lineHeight + binding.bannerMeta.lineHeight + WatchUi.dp(context, 32f)) 2 else 1
                }
            } else if (height < WatchUi.dp(context, 90f)) binding.bannerTitle.textSize = 13f
        }

        private var items: List<Series> = emptyList()
        private var pageIndex: Int = 0
        private var downX = 0f
        private var downY = 0f
        private var trackingHorizontal = false
        private val gesture = GestureDetector(
            binding.root.context,
            object : GestureDetector.SimpleOnGestureListener() {
                override fun onDown(e: MotionEvent): Boolean = true

                override fun onSingleTapUp(e: MotionEvent): Boolean {
                    items.getOrNull(pageIndex)?.let(onClick)
                    return true
                }

                override fun onFling(
                    e1: MotionEvent?,
                    e2: MotionEvent,
                    velocityX: Float,
                    velocityY: Float,
                ): Boolean {
                    if (items.size <= 1) return false
                    if (abs(velocityX) < abs(velocityY) || abs(velocityX) < 400f) return false
                    if (velocityX < 0) showPage(pageIndex + 1) else showPage(pageIndex - 1)
                    return true
                }
            },
        )

        @SuppressLint("ClickableViewAccessibility")
        fun bind(row: HomeRow.Banner) {
            items = row.items
            pageIndex = row.pageIndex.coerceIn(0, items.lastIndex)
            renderCurrent()
            binding.root.setOnClickListener(null)
            binding.root.setOnTouchListener { v, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        downX = event.x
                        downY = event.y
                        trackingHorizontal = false
                        v.parent?.requestDisallowInterceptTouchEvent(true)
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dx = abs(event.x - downX)
                        val dy = abs(event.y - downY)
                        if (!trackingHorizontal && (dx > 12f || dy > 12f)) {
                            trackingHorizontal = dx >= dy
                            v.parent?.requestDisallowInterceptTouchEvent(trackingHorizontal)
                        }
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        if (!trackingHorizontal && items.size > 1) {
                            val dx = event.x - downX
                            if (abs(dx) > 48f && abs(dx) > abs(event.y - downY)) {
                                if (dx < 0) showPage(pageIndex + 1) else showPage(pageIndex - 1)
                                v.parent?.requestDisallowInterceptTouchEvent(false)
                                return@setOnTouchListener true
                            }
                        }
                        v.parent?.requestDisallowInterceptTouchEvent(false)
                    }
                }
                gesture.onTouchEvent(event)
            }
        }

        private fun showPage(target: Int) {
            if (items.isEmpty()) return
            val next = ((target % items.size) + items.size) % items.size
            if (next == pageIndex) return
            pageIndex = next
            renderCurrent()
        }

        private fun renderCurrent() {
            val series = items.getOrNull(pageIndex) ?: return
            binding.bannerTitle.text = series.title
            binding.bannerMeta.text = seriesMetaLine(binding.root.context, series)
            // 圆角走 clipToOutline，避免 Coil transform 在手表上拖住绑行
            binding.bannerCover.loadCoverFast(
                url = series.cover,
                width = 480,
                height = 270,
                radiusDp = 14f,
                placeholderRes = R.drawable.bg_banner,
                errorRes = R.drawable.bg_banner,
            )
            renderDots(binding.bannerDots, pageIndex, items.size)
        }

        private fun renderDots(row: LinearLayout, index: Int, count: Int) {
            row.removeAllViews()
            if (count < 2) return
            val pages = count.coerceAtMost(5)
            val selected = index.coerceIn(0, pages - 1)
            val gap = (row.resources.displayMetrics.density * 4f).toInt()
            val size = WatchUi.dp(row.context, 4f)
            repeat(pages) { i ->
                val dot = ImageView(row.context).apply {
                    setBackgroundResource(R.drawable.bg_banner_dot)
                    isSelected = i == selected
                    layoutParams = LinearLayout.LayoutParams(if (isSelected) size * 3 else size, size).apply {
                        if (i > 0) marginStart = gap
                    }
                }
                row.addView(dot)
            }
        }
    }

    private inner class HeaderHolder(
        private val binding: ItemSectionHeaderBinding,
    ) : RecyclerView.ViewHolder(binding.root) {
        fun bind(row: HomeRow.Header) {
            binding.sectionTitle.text = row.title
            if (row.subtitle.isBlank()) {
                binding.sectionSubtitle.visibility = View.GONE
                binding.sectionSubtitle.text = ""
            } else {
                binding.sectionSubtitle.visibility = View.VISIBLE
                binding.sectionSubtitle.text = row.subtitle
            }
            val action = row.actionLabel.ifBlank {
                if (row.showMore) binding.root.context.getString(R.string.section_more) else ""
            }
            if (action.isNotBlank()) {
                binding.sectionMore.visibility = View.VISIBLE
                binding.sectionMore.text = action
                binding.sectionMore.setOnClickListener {
                    row.onAction?.invoke() ?: onHeaderAction?.invoke()
                }
            } else {
                binding.sectionMore.visibility = View.GONE
                binding.sectionMore.setOnClickListener(null)
            }
        }
    }

    private inner class HotWordHolder(
        private val binding: ItemHotSearchBinding,
    ) : RecyclerView.ViewHolder(binding.root) {
        fun bind(row: HomeRow.SearchHotWord) {
            binding.hotRank.text = row.rank.toString()
            binding.hotTitle.text = row.title
            binding.hotRank.setTextColor(
                ContextCompat.getColor(
                    binding.root.context,
                    RankBadgeStyle.listTextColorRes(row.rank),
                ),
            )
            binding.root.setOnClickListener {
                (onHotWordClick ?: onClick).invoke(row.series)
            }
        }
    }

private inner class DiscoveryStripHolder(
        private val binding: ItemDiscoveryStripBinding,
    ) : RecyclerView.ViewHolder(binding.root) {
        fun bind(row: HomeRow.SearchDiscoveryStrip) {
            val container = binding.discoveryRow
            container.removeAllViews()
            val inflater = LayoutInflater.from(binding.root.context)
            row.items.forEach { series ->
                val poster = inflater.inflate(R.layout.item_discovery_poster, container, false)
                val image = poster.findViewById<ImageView>(R.id.poster)
                image.loadCoverFast(
                    url = series.cover,
                    width = 216,
                    height = 288,
                    radiusDp = 6f,
                )
                poster.setOnClickListener {
                    (onDiscoveryClick ?: onClick).invoke(series)
                }
                container.addView(poster)
            }
    }
}

private inner class SearchHistoryHolder(
    private val binding: ItemSearchHistoryBinding,
) : RecyclerView.ViewHolder(binding.root) {
    fun bind(row: HomeRow.SearchHistory) {
        val ctx = binding.root.context
        binding.searchHistoryRow.removeAllViews()
        row.queries.forEach { query ->
            val chip = TextView(ctx).apply {
                text = query
                setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 10.5f)
                setTextColor(ContextCompat.getColor(ctx, R.color.text_primary))
                val padH = WatchUi.dp(ctx, 8f)
                setPadding(padH, WatchUi.dp(ctx, 2f), padH, WatchUi.dp(ctx, 2f))
                background = ContextCompat.getDrawable(ctx, R.drawable.bg_home_sub_chip)
                minHeight = WatchUi.dp(ctx, 24f)
                gravity = android.view.Gravity.CENTER
                includeFontPadding = false
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                maxWidth = WatchUi.dp(ctx, 170f)
                contentDescription = ctx.getString(R.string.search_history_remove) + "：" + query
                setOnClickListener { row.onPick(query) }
                setOnLongClickListener {
                    row.onRemove(query)
                    true
                }
            }
            binding.searchHistoryRow.addView(
                chip,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { marginEnd = WatchUi.dp(ctx, 5f) },
            )
        }
    }
}

private inner class PosterHolder(
        private val binding: ItemLibraryPosterBinding,
        private val parent: ViewGroup,
    ) : RecyclerView.ViewHolder(binding.root) {
        private val rectangular = WatchUi.isRectangularWatch(parent.context)

        init {
            val context = binding.root.context
            if (WatchUi.useRoundLayout(context)) {
                // 圆屏的两列海报在图内显示标题，勾选标记让到右上角。
                binding.posterCover.updateLayoutParams<ConstraintLayout.LayoutParams> { dimensionRatio = "H,5:6" }
                binding.posterLabels.onRoundCover(binding.posterCover)
                binding.posterCheck.updateLayoutParams<ConstraintLayout.LayoutParams> {
                    bottomToBottom = ConstraintLayout.LayoutParams.UNSET
                    topToTop = R.id.posterCover
                }
            } else if (rectangular) {
                binding.posterTitle.includeFontPadding = false
                binding.posterMeta.includeFontPadding = false
            }
        }

        private fun fitPoster() {
            val grid = (parent as? RecyclerView)?.layoutManager as? GridLayoutManager ?: return
            val width = (grid.width - grid.paddingLeft - grid.paddingRight) / grid.spanCount -
                binding.root.paddingLeft - binding.root.paddingRight
            if (width <= 0 || grid.height <= 0) return
            val caption = binding.posterTitle.lineHeight * 2 + binding.posterMeta.lineHeight +
                WatchUi.dp(parent.context, 13f)
            val target = WatchPresentation.posterHeight(width, grid.height, caption)
            if (binding.posterCover.layoutParams.height != target) {
                binding.posterCover.updateLayoutParams<ConstraintLayout.LayoutParams> {
                    dimensionRatio = null
                    height = target
                }
            }
        }

        fun bind(row: HomeRow.Poster) {
            if (rectangular) fitPoster()
            val series = row.series
            // Keep rank metrics aligned even when one title fits on a single line.
            val titleLines = if (rectangular && row.rank != null) 2 else 1
            if (binding.posterTitle.minLines != titleLines) binding.posterTitle.minLines = titleLines
            binding.posterTitle.text = series.title
            val total = row.totalEpisodes?.takeIf { it > 0 } ?: series.episodeCount
            val meta = row.metaLabel?.takeIf { it.isNotBlank() }
                ?: ChaseUpdatePolicy.progressLabel(row.watchedEpisode, total)
            if (meta.isBlank()) {
                binding.posterMeta.visibility = View.GONE
                binding.posterMeta.text = ""
            } else {
                binding.posterMeta.visibility = View.VISIBLE
                binding.posterMeta.text = meta
            }
            val percent = row.progressPercent?.takeIf { it > 0 }
            if (percent != null) {
                binding.posterProgress.visibility = View.VISIBLE
                binding.posterProgress.progress = percent.coerceIn(1, 100)
            } else {
                binding.posterProgress.visibility = View.GONE
            }
            val rankValue = row.rank?.takeIf { it > 0 }
            if (rankValue != null) {
                binding.posterRankBadge.visibility = View.VISIBLE
                binding.posterRankBadge.text = rankValue.toString()
                binding.posterRankBadge.setBackgroundResource(
                    RankBadgeStyle.posterBackgroundRes(rankValue),
                )
                binding.posterRankBadge.setTextColor(
                    ContextCompat.getColor(
                        binding.root.context,
                        RankBadgeStyle.posterTextColorRes(rankValue),
                    ),
                )
                binding.posterRankBadge.textSize =
                    if (RankBadgeStyle.isPodium(rankValue)) 12f else 11f
            } else {
                binding.posterRankBadge.visibility = View.GONE
            }
            // 有名次角标时让位封面左上，不叠「最近在看」
            binding.recentWatchingBadge.visibility =
                if (!selectionMode && rankValue == null && row.recentWatching) {
                    View.VISIBLE
                } else {
                    View.GONE
                }
            binding.updateBadge.visibility =
                if (!selectionMode && row.hasUpdate) View.VISIBLE else View.GONE
            if (selectionMode) {
                binding.posterCheck.visibility = View.VISIBLE
                binding.posterCheck.isSelected = row.selected
                binding.posterCheck.setImageResource(
                    if (row.selected) R.drawable.ic_check_white else 0,
                )
            } else {
                binding.posterCheck.visibility = View.GONE
                binding.posterCheck.isSelected = false
            }
            binding.posterCover.loadCoverFast(
                url = series.cover,
                width = 180,
                height = 240,
                radiusDp = 8f,
                errorRes = if (WatchUi.useRoundLayout(binding.root.context)) {
                    R.drawable.bg_round_feed
                } else R.drawable.bg_cover_failed,
            )
            binding.root.setOnClickListener {
                if (selectionMode) {
                    onSelectionToggle?.invoke(series)
                } else {
                    onClick(series)
                }
            }
            binding.root.setOnLongClickListener {
                if (selectionMode) {
                    onSelectionToggle?.invoke(series)
                    true
                } else {
                    onItemLongClick?.invoke(series) == true
                }
            }
        }
    }

    /** 圆屏首页只保留海报、片名和集数。榜单序号放在海报内，整行可点。 */
    private inner class RoundFeedHolder(
        private val binding: ItemRoundFeedBinding,
    ) : RecyclerView.ViewHolder(binding.root) {
        fun bind(row: HomeRow.Item) = with(binding) {
            val series = row.series
            val context = root.context
            cover.loadCoverFast(series.cover, width = 120, height = 160, radiusDp = 12f)
            title.text = series.title
            meta.text = row.metaLabel ?: if (series.episodeCount > 0) {
                context.getString(R.string.episodes_count, series.episodeCount)
            } else seriesMetaLine(context, series)
            meta.isVisible = meta.text.isNotBlank()
            rank.isVisible = row.rank != null
            row.rank?.let { number ->
                rank.text = number.toString()
                rank.setBackgroundResource(RankBadgeStyle.posterBackgroundRes(number))
                rank.setTextColor(ContextCompat.getColor(context, RankBadgeStyle.posterTextColorRes(number)))
            }
            root.setOnClickListener { onClick(series) }
        }
    }

    private inner class ItemHolder(
        private val binding: ItemSeriesBinding,
    ) : RecyclerView.ViewHolder(binding.root) {
        fun bind(row: HomeRow.Item) {
            val series = row.series
            val context = binding.root.context
            if (WatchUi.useCompactRoundLayout(context)) {
                val compactHistory = showResumeHint
                val coverWidth = when {
                    compactHistory -> 32f
                    row.rank == null -> 36f
                    else -> 40f
                }
                binding.cover.layoutParams = binding.cover.layoutParams.apply {
                    width = WatchUi.dp(context, coverWidth)
                    height = WatchUi.dp(context, coverWidth * 1.32f)
                }
                binding.rowContent.setBackgroundResource(
                    if (compactHistory) R.drawable.bg_watch_surface else R.drawable.bg_swipe_row,
                )
            }
            val rank = row.rank
            binding.title.text = series.title

            val rankValue = rank?.takeIf { it > 0 }
            if (rankValue != null) {
                binding.rankBadge.visibility = View.VISIBLE
                binding.rankBadge.text = rankValue.toString()
                binding.rankBadge.setTextColor(
                    ContextCompat.getColor(
                        binding.root.context,
                        RankBadgeStyle.listTextColorRes(rankValue),
                    ),
                )
                binding.rankBadge.textSize =
                    if (RankBadgeStyle.isPodium(rankValue)) 15f else 12f
            } else {
                binding.rankBadge.visibility = View.GONE
            }

            fun isHeatTag(value: String): Boolean =
                value.contains("万") ||
                    value.contains("收藏") ||
                    value.contains("点赞") ||
                    value.contains("评分") ||
                    value.contains("播放")
            val heat = series.tags.firstOrNull(::isHeatTag)
            val genre = series.tags.firstOrNull { !isHeatTag(it) }
            val ranked = rankValue != null
            val progressMeta = progressMetaLine(binding.root.context, row)
            val meta = when {
                !row.metaLabel.isNullOrBlank() -> row.metaLabel
                progressMeta != null -> progressMeta
                showResumeHint && series.description.isNotBlank() -> series.description
                ranked && series.episodeCount > 0 && !heat.isNullOrBlank() ->
                    binding.root.context.getString(R.string.rank_meta, series.episodeCount, heat)
                ranked && series.episodeCount > 0 && !genre.isNullOrBlank() ->
                    binding.root.context.getString(R.string.rank_meta, series.episodeCount, genre)
                ranked && !heat.isNullOrBlank() -> heat
                else -> seriesMetaLine(binding.root.context, series)
            }
            binding.meta.text = meta
            binding.meta.visibility = if (meta.isBlank()) View.GONE else View.VISIBLE

            val percent = row.progressPercent?.takeIf { it > 0 }
            if (percent != null) {
                binding.watchProgress.visibility = View.VISIBLE
                binding.watchProgress.progress = percent.coerceIn(1, 100)
            } else {
                binding.watchProgress.visibility = View.GONE
            }

            binding.cover.loadCoverFast(
                url = series.cover,
                width = 120,
                height = 160,
                radiusDp = 6f,
            )

            val favorited = row.favorited
            if (!selectionMode && favorited != null && onFavoriteClick != null) {
                binding.favoriteButton.visibility = View.VISIBLE
                binding.favoriteButton.setImageResource(
                    if (favorited) R.drawable.ic_favorite else R.drawable.ic_favorite_border,
                )
                binding.favoriteButton.contentDescription = context.getString(
                    if (favorited) R.string.favorite_remove_action else R.string.cd_favorite,
                )
                binding.favoriteButton.setOnClickListener {
                    if (binding.root.dismissAction()) return@setOnClickListener
                    onFavoriteClick.invoke(series, favorited)
                }
            } else {
                binding.favoriteButton.visibility = View.GONE
                binding.favoriteButton.setOnClickListener(null)
            }

            // 历史的播放键直接续播，点标题或封面仍进详情。
            val actionVisible = !selectionMode && !ranked &&
                (showResumeHint || !WatchUi.useCompactRoundLayout(context))
            binding.playButton.visibility = if (actionVisible) View.VISIBLE else View.GONE
            binding.playButton.setOnClickListener(null)
            if (actionVisible) {
                val resume = showResumeHint
                binding.playButton.setImageResource(
                    if (resume) R.drawable.ic_watch_play else R.drawable.ic_watch_next,
                )
                binding.playButton.setBackgroundResource(
                    if (resume) R.drawable.bg_watch_circle else R.drawable.bg_icon_borderless,
                )
                binding.playButton.contentDescription = context.getString(
                    if (resume) R.string.continue_watch else R.string.detail_title,
                )
                binding.playButton.setOnClickListener {
                    if (binding.root.dismissAction()) return@setOnClickListener
                    if (resume) (onResumeClick ?: onClick).invoke(series) else onClick(series)
                }
            }

            binding.selectionCheck.visibility = if (selectionMode) View.VISIBLE else View.GONE
            binding.selectionCheck.isSelected = row.selected
            binding.selectionCheck.setImageResource(
                if (row.selected) R.drawable.ic_check_white else 0,
            )
            binding.root.bindSwipeAction(
                label = if (showResumeHint) R.string.history_swipe_delete else R.string.favorite_remove_action,
                onDelete = onItemSwipeDelete?.takeIf { swipeActionsEnabled && !selectionMode }?.let { delete ->
                    { delete(series) }
                },
            )
            binding.root.setOnClickListener {
                if (binding.root.dismissAction()) return@setOnClickListener
                if (selectionMode) {
                    onSelectionToggle?.invoke(series)
                } else {
                    onClick(series)
                }
            }
            binding.root.setOnLongClickListener {
                binding.root.dismissAction()
                if (selectionMode) {
                    onSelectionToggle?.invoke(series)
                    true
                } else {
                    onItemLongClick?.invoke(series) == true
                }
            }
        }
    }

    companion object {
        fun seriesMetaLine(context: android.content.Context, series: Series): String {
            fun isHeatTag(value: String): Boolean =
                value.contains("万") ||
                    value.contains("收藏") ||
                    value.contains("点赞") ||
                    value.contains("评分") ||
                    value.contains("播放")
            val genres = series.tags.filterNot(::isHeatTag).take(2)
            return when {
                genres.isNotEmpty() && series.episodeCount > 0 ->
                    context.getString(
                        R.string.series_meta_tags,
                        genres.joinToString(" · "),
                        series.episodeCount,
                    )
                series.episodeCount > 0 -> "全${series.episodeCount}集"
                genres.isNotEmpty() -> genres.joinToString(" · ")
                series.description.isNotBlank() -> series.description
                else -> ""
            }
        }

        fun progressMetaLine(context: android.content.Context, row: HomeRow.Item): String? {
            val watched = row.watchedEpisode
            val total = row.totalEpisodes
            val percent = row.progressPercent?.takeIf { it > 0 }
            return when {
                watched != null && total != null && total > 0 && watched <= total && percent != null ->
                    context.getString(R.string.progress_watched, watched, total, percent)
                watched != null && total != null && total > 0 && watched <= total ->
                    context.getString(R.string.redfruit_cloud_episode_progress, watched, total)
                watched != null && percent != null ->
                    context.getString(R.string.progress_meta, watched, percent)
                watched != null ->
                    context.getString(R.string.progress_watched_ep, watched)
                else -> null
            }
        }
    }
}
