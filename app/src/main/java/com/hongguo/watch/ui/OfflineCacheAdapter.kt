package com.hongguo.watch.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.hongguo.watch.R
import com.hongguo.watch.data.cache.CacheQualityLabel
import com.hongguo.watch.data.cache.CachedDanmakuMeta
import com.hongguo.watch.data.cache.VideoCacheEntry
import com.hongguo.watch.data.cache.VideoCacheManager
import com.hongguo.watch.data.cache.VideoCacheSeriesGroup
import com.hongguo.watch.data.cache.VideoCacheSpaceSummary
import com.hongguo.watch.databinding.ItemOfflineCacheBinding
import com.hongguo.watch.databinding.ItemOfflineHeaderBinding

/**
 * 库 · 离线段：空间摘要头 + 按剧分组；点进某部后按集数顺序列出分集。
 */
class OfflineCacheAdapter(
    private val onOpenSeries: (VideoCacheSeriesGroup) -> Unit,
    private val onResumeSeries: (VideoCacheSeriesGroup) -> Unit,
    private val onBackToSeries: () -> Unit,
    private val onEnterEpisodeMultiSelect: () -> Unit,
    private val onPlay: (VideoCacheEntry) -> Unit,
    private val onDeleteEpisode: (VideoCacheEntry) -> Unit,
    private val onDeleteSeries: (VideoCacheSeriesGroup) -> Unit,
    private val onClearAll: () -> Unit,
    private val onUpdateSeriesDanmaku: (VideoCacheSeriesGroup) -> Unit = {},
    private val onUpdateAllDanmaku: () -> Unit = {},
    private val onCancelDownloads: () -> Unit = {},
    private val onLongPressSeries: (VideoCacheSeriesGroup) -> Boolean = { false },
    private val onLongPressEpisode: (VideoCacheEntry) -> Boolean = { false },
    private val onSelectionToggleSeries: (VideoCacheSeriesGroup) -> Unit = {},
    private val onSelectionToggleEpisode: (VideoCacheEntry) -> Unit = {},
) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
    private var summary: VideoCacheSpaceSummary = VideoCacheSpaceSummary(0, 0, 0, 0)
    private var groups: List<VideoCacheSeriesGroup> = emptyList()
    private var resumeTargets: Map<String, OfflineResumeTarget> = emptyMap()
    private var danmakuMeta: Map<String, CachedDanmakuMeta> = emptyMap()
    private var danmakuRefreshStatus: String? = null
    private var activeDownloadCount: Int = 0
    private var drillIn: VideoCacheSeriesGroup? = null
    var selectionMode: Boolean = false
        set(value) {
            if (field != value) {
                field = value
                notifyDataSetChanged()
            }
        }
    var selectedSeriesIds: Set<String> = emptySet()
        set(value) {
            val next = value.toSet()
            if (field != next) {
                field = next
                notifyDataSetChanged()
            }
        }
    var selectedEpisodeIds: Set<String> = emptySet()
        set(value) {
            val next = value.toSet()
            if (field != next) {
                field = next
                notifyDataSetChanged()
            }
        }

    fun submit(
        summary: VideoCacheSpaceSummary,
        groups: List<VideoCacheSeriesGroup>,
        resumeTargets: Map<String, OfflineResumeTarget> = this.resumeTargets,
        danmakuMeta: Map<String, CachedDanmakuMeta> = this.danmakuMeta,
        danmakuRefreshStatus: String? = this.danmakuRefreshStatus,
        activeDownloadCount: Int = this.activeDownloadCount,
    ) {
        this.summary = summary
        this.groups = groups
        this.resumeTargets = resumeTargets
        this.danmakuMeta = danmakuMeta
        this.danmakuRefreshStatus = danmakuRefreshStatus
        this.activeDownloadCount = activeDownloadCount
        val openId = drillIn?.seriesId
        drillIn = openId?.let { id -> groups.firstOrNull { it.seriesId == id } }
        notifyDataSetChanged()
    }

    fun setActiveDownloadCount(count: Int) {
        if (activeDownloadCount == count) return
        activeDownloadCount = count
        if (itemCount > 0) notifyItemChanged(0)
    }

    fun setDanmakuRefreshStatus(status: String?) {
        if (danmakuRefreshStatus == status) return
        danmakuRefreshStatus = status
        if (itemCount > 0) notifyItemChanged(0)
    }

    fun openSeries(group: VideoCacheSeriesGroup) {
        drillIn = group
        notifyDataSetChanged()
    }

    fun closeSeries() {
        if (drillIn == null) return
        drillIn = null
        notifyDataSetChanged()
    }

    fun isDrilledIn(): Boolean = drillIn != null

    fun currentDrilledGroup(): VideoCacheSeriesGroup? = drillIn

    override fun getItemViewType(position: Int): Int = when {
        position == 0 -> TYPE_HEADER
        drillIn != null -> TYPE_EPISODE
        else -> TYPE_SERIES
    }

    override fun getItemCount(): Int {
        val open = drillIn
        return if (open != null) 1 + open.episodes.size else 1 + groups.size
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return when (viewType) {
            TYPE_HEADER -> HeaderHolder(ItemOfflineHeaderBinding.inflate(inflater, parent, false))
            TYPE_SERIES -> SeriesHolder(ItemOfflineCacheBinding.inflate(inflater, parent, false))
            else -> EpisodeHolder(ItemOfflineCacheBinding.inflate(inflater, parent, false))
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        when (holder) {
            is HeaderHolder -> holder.bind(
                summary = summary,
                seriesCount = groups.size,
                drillIn = drillIn,
                drillResumeTarget = drillIn?.let { resumeTargets[it.seriesId] },
                danmakuMeta = danmakuMeta,
                danmakuRefreshStatus = danmakuRefreshStatus,
                activeDownloadCount = activeDownloadCount,
                selectionMode = selectionMode,
                onClearAll = onClearAll,
                onBackToSeries = onBackToSeries,
                onResumeSeries = onResumeSeries,
                onEnterEpisodeMultiSelect = onEnterEpisodeMultiSelect,
                onUpdateSeriesDanmaku = onUpdateSeriesDanmaku,
                onUpdateAllDanmaku = onUpdateAllDanmaku,
                onCancelDownloads = onCancelDownloads,
            )
            is SeriesHolder -> {
                val group = groups[position - 1]
                holder.bind(
                    group = group,
                    resumeTarget = resumeTargets[group.seriesId],
                    selectionMode = selectionMode,
                    selected = group.seriesId in selectedSeriesIds,
                    onOpen = onOpenSeries,
                    onResume = onResumeSeries,
                    onDelete = onDeleteSeries,
                    onLongPress = onLongPressSeries,
                    onSelectionToggle = onSelectionToggleSeries,
                )
            }
            is EpisodeHolder -> {
                val open = drillIn ?: return
                val entry = open.episodes[position - 1]
                val resumeTarget = resumeTargets[open.seriesId]
                val isResumed = resumeTarget?.fromHistory == true &&
                    resumeTarget.entry.episodeId == entry.episodeId
                holder.bind(
                    entry = entry,
                    isResumedEpisode = isResumed,
                    resumeProgressPercent = if (isResumed) resumeTarget?.progressPercent else null,
                    danmakuMeta = danmakuMeta[entry.id],
                    selectionMode = selectionMode,
                    selected = entry.episodeId in selectedEpisodeIds,
                    onPlay = onPlay,
                    onDelete = onDeleteEpisode,
                    onLongPress = onLongPressEpisode,
                    onSelectionToggle = onSelectionToggleEpisode,
                )
            }
        }
    }

    class HeaderHolder(
        private val binding: ItemOfflineHeaderBinding,
    ) : RecyclerView.ViewHolder(binding.root) {
        fun bind(
            summary: VideoCacheSpaceSummary,
            seriesCount: Int,
            drillIn: VideoCacheSeriesGroup?,
            drillResumeTarget: OfflineResumeTarget?,
            danmakuMeta: Map<String, CachedDanmakuMeta>,
            danmakuRefreshStatus: String?,
            activeDownloadCount: Int,
            selectionMode: Boolean,
            onClearAll: () -> Unit,
            onBackToSeries: () -> Unit,
            onResumeSeries: (VideoCacheSeriesGroup) -> Unit,
            onEnterEpisodeMultiSelect: () -> Unit,
            onUpdateSeriesDanmaku: (VideoCacheSeriesGroup) -> Unit,
            onUpdateAllDanmaku: () -> Unit,
            onCancelDownloads: () -> Unit,
        ) {
            val ctx = binding.root.context
            binding.usageLabel.text = ctx.getString(
                R.string.video_cache_usage,
                summary.usedLabel,
                summary.budgetLabel,
            )
            binding.usageBar.progress = summary.usedPercentOfBudget
            binding.freeLabel.text = ctx.getString(R.string.offline_free_space, summary.freeLabel)
            if (activeDownloadCount > 0 && !selectionMode) {
                binding.downloadingStatusButton.visibility = View.VISIBLE
                binding.downloadingStatusButton.isSelected = true
                binding.downloadingStatusButton.text =
                    ctx.getString(R.string.offline_downloading_banner, activeDownloadCount)
                binding.downloadingStatusButton.setOnClickListener { onCancelDownloads() }
            } else {
                binding.downloadingStatusButton.visibility = View.GONE
            }
            if (drillIn != null) {
                val cachedDanmakuCount = drillIn.episodes.count { danmakuMeta[it.id] != null }
                val baseCount = ctx.getString(
                    R.string.offline_series_episode_count,
                    drillIn.seriesTitle,
                    drillIn.episodeCount,
                )
                binding.countLabel.text = if (cachedDanmakuCount > 0) {
                    baseCount + ctx.getString(
                        R.string.offline_danmaku_series_summary,
                        cachedDanmakuCount,
                        drillIn.episodeCount,
                    )
                } else {
                    baseCount
                }
                binding.topActionsRow.visibility = View.GONE
                binding.emptyHint.visibility = View.GONE
                if (selectionMode) {
                    binding.resumeSeriesButton.visibility = View.GONE
                    binding.drillActionsRow.visibility = View.GONE
                    binding.updateSeriesDanmakuButton.visibility = View.GONE
                } else {
                    val target = drillResumeTarget
                    val firstEp = target?.entry?.episodeNumber
                        ?: drillIn.episodes.firstOrNull()?.episodeNumber
                    if (firstEp != null) {
                        binding.resumeSeriesButton.visibility = View.VISIBLE
                        binding.resumeSeriesButton.text = when {
                            target?.fromHistory == true && target.progressPercent != null ->
                                ctx.getString(
                                    R.string.offline_resume_series_button_pct,
                                    firstEp,
                                    target.progressPercent,
                                )
                            target?.fromHistory == true ->
                                ctx.getString(R.string.offline_resume_series_button, firstEp)
                            else ->
                                ctx.getString(R.string.offline_play_series_button, firstEp)
                        }
                        binding.resumeSeriesButton.setOnClickListener { onResumeSeries(drillIn) }
                    } else {
                        binding.resumeSeriesButton.visibility = View.GONE
                    }
                    binding.drillActionsRow.visibility = View.VISIBLE
                    binding.backSeriesButton.setOnClickListener { onBackToSeries() }
                    binding.multiSelectButton.isEnabled = drillIn.episodes.isNotEmpty()
                    binding.multiSelectButton.alpha = if (drillIn.episodes.isNotEmpty()) 1f else 0.45f
                    binding.multiSelectButton.setOnClickListener { onEnterEpisodeMultiSelect() }

                    binding.updateSeriesDanmakuButton.visibility = View.VISIBLE
                    binding.updateSeriesDanmakuButton.isEnabled = drillIn.episodes.isNotEmpty()
                    binding.updateSeriesDanmakuButton.alpha = if (drillIn.episodes.isNotEmpty()) 1f else 0.45f
                    binding.updateSeriesDanmakuButton.isSelected = danmakuRefreshStatus != null
                    binding.updateSeriesDanmakuButton.text = when {
                        danmakuRefreshStatus != null -> danmakuRefreshStatus
                        cachedDanmakuCount > 0 -> ctx.getString(
                            R.string.offline_danmaku_update_series_count,
                            cachedDanmakuCount,
                            drillIn.episodeCount,
                        )
                        else -> ctx.getString(R.string.offline_danmaku_download_series)
                    }
                    binding.updateSeriesDanmakuButton.setOnClickListener {
                        onUpdateSeriesDanmaku(drillIn)
                    }
                }
            } else {
                binding.countLabel.text = ctx.getString(
                    R.string.offline_series_count,
                    seriesCount,
                    summary.entryCount,
                )
                binding.resumeSeriesButton.visibility = View.GONE
                binding.drillActionsRow.visibility = View.GONE
                binding.updateSeriesDanmakuButton.visibility = View.GONE
                val hasEntries = summary.entryCount > 0
                binding.updateAllDanmakuButton.text =
                    danmakuRefreshStatus ?: ctx.getString(R.string.offline_danmaku_update_all)
                binding.updateAllDanmakuButton.isEnabled = hasEntries
                binding.updateAllDanmakuButton.alpha = if (hasEntries) 1f else 0.45f
                binding.updateAllDanmakuButton.isSelected = danmakuRefreshStatus != null
                binding.updateAllDanmakuButton.setOnClickListener { onUpdateAllDanmaku() }
                binding.clearAllButton.text = ctx.getString(R.string.clear_video_cache)
                binding.clearAllButton.isEnabled = hasEntries
                binding.clearAllButton.alpha = if (hasEntries) 1f else 0.45f
                binding.clearAllButton.setOnClickListener { onClearAll() }
                binding.emptyHint.visibility =
                    if (!hasEntries) View.VISIBLE else View.GONE
                binding.topActionsRow.visibility =
                    if (selectionMode) View.GONE else View.VISIBLE
            }
        }
    }

    class SeriesHolder(
        private val binding: ItemOfflineCacheBinding,
    ) : RecyclerView.ViewHolder(binding.root) {
        fun bind(
            group: VideoCacheSeriesGroup,
            resumeTarget: OfflineResumeTarget?,
            selectionMode: Boolean,
            selected: Boolean,
            onOpen: (VideoCacheSeriesGroup) -> Unit,
            onResume: (VideoCacheSeriesGroup) -> Unit,
            onDelete: (VideoCacheSeriesGroup) -> Unit,
            onLongPress: (VideoCacheSeriesGroup) -> Boolean,
            onSelectionToggle: (VideoCacheSeriesGroup) -> Unit,
        ) {
            val ctx = binding.root.context
            binding.title.text = group.seriesTitle
            binding.meta.text = when {
                resumeTarget?.fromHistory == true && resumeTarget.progressPercent != null ->
                    ctx.getString(
                        R.string.offline_series_meta_resume_pct,
                        group.episodeCount,
                        group.sizeLabel,
                        resumeTarget.entry.episodeNumber,
                        resumeTarget.progressPercent,
                    )
                resumeTarget?.fromHistory == true ->
                    ctx.getString(
                        R.string.offline_series_meta_resume,
                        group.episodeCount,
                        group.sizeLabel,
                        resumeTarget.entry.episodeNumber,
                    )
                else ->
                    ctx.getString(
                        R.string.offline_series_meta,
                        group.episodeCount,
                        group.sizeLabel,
                    )
            }
            binding.playHint.text = ctx.getString(
                if (resumeTarget?.fromHistory == true) R.string.resume_hint else R.string.play_hint_short,
            )
            binding.selectionCheck.visibility = if (selectionMode) View.VISIBLE else View.GONE
            binding.selectionCheck.isSelected = selected
            binding.selectionCheck.setImageResource(
                if (selected) R.drawable.ic_check_white else 0,
            )
            binding.playHint.visibility = if (selectionMode) View.GONE else View.VISIBLE
            binding.playHint.setOnClickListener {
                if (binding.root.dismissAction()) return@setOnClickListener
                if (!selectionMode) onResume(group)
            }
            binding.root.bindSwipeAction(
                label = R.string.offline_series_swipe_delete,
                onDelete = if (selectionMode) null else ({ onDelete(group) }),
            )
            binding.root.setOnClickListener {
                if (binding.root.dismissAction()) return@setOnClickListener
                if (selectionMode) onSelectionToggle(group) else onOpen(group)
            }
            binding.root.setOnLongClickListener {
                binding.root.dismissAction()
                if (selectionMode) {
                    onSelectionToggle(group)
                    true
                } else {
                    onLongPress(group)
                }
            }
        }
    }

    class EpisodeHolder(
        private val binding: ItemOfflineCacheBinding,
    ) : RecyclerView.ViewHolder(binding.root) {
        fun bind(
            entry: VideoCacheEntry,
            isResumedEpisode: Boolean,
            resumeProgressPercent: Int?,
            danmakuMeta: CachedDanmakuMeta?,
            selectionMode: Boolean,
            selected: Boolean,
            onPlay: (VideoCacheEntry) -> Unit,
            onDelete: (VideoCacheEntry) -> Unit,
            onLongPress: (VideoCacheEntry) -> Boolean,
            onSelectionToggle: (VideoCacheEntry) -> Unit,
        ) {
            val ctx = binding.root.context
            binding.title.text = ctx.getString(R.string.offline_episode_title, entry.episodeNumber)
            val quality = CacheQualityLabel.sanitize(entry.quality).ifBlank { "—" }
            val size = VideoCacheManager.formatBytes(entry.sizeBytes)
            val baseMeta = when {
                isResumedEpisode && resumeProgressPercent != null ->
                    ctx.getString(
                        R.string.offline_episode_meta_resume_pct,
                        size,
                        quality,
                        resumeProgressPercent,
                    )
                isResumedEpisode ->
                    ctx.getString(
                        R.string.offline_episode_meta_resume,
                        size,
                        quality,
                    )
                else ->
                    ctx.getString(
                        R.string.offline_episode_meta,
                        size,
                        quality,
                    )
            }
            binding.meta.text = if (danmakuMeta != null) {
                val badge = if (danmakuMeta.itemCount > 0) {
                    ctx.getString(R.string.offline_danmaku_badge, danmakuMeta.itemCount)
                } else {
                    ctx.getString(R.string.offline_danmaku_badge_empty)
                }
                "$baseMeta · $badge"
            } else {
                baseMeta
            }
            binding.playHint.text = ctx.getString(
                if (isResumedEpisode) R.string.resume_hint else R.string.play_hint_short,
            )
            binding.selectionCheck.visibility = if (selectionMode) View.VISIBLE else View.GONE
            binding.selectionCheck.isSelected = selected
            binding.selectionCheck.setImageResource(
                if (selected) R.drawable.ic_check_white else 0,
            )
            binding.playHint.visibility = if (selectionMode) View.GONE else View.VISIBLE
            binding.root.bindSwipeAction(
                label = R.string.offline_episode_swipe_delete,
                onDelete = if (selectionMode) null else ({ onDelete(entry) }),
            )
            binding.root.setOnClickListener {
                if (binding.root.dismissAction()) return@setOnClickListener
                if (selectionMode) onSelectionToggle(entry) else onPlay(entry)
            }
            binding.root.setOnLongClickListener {
                binding.root.dismissAction()
                if (selectionMode) {
                    onSelectionToggle(entry)
                    true
                } else {
                    onLongPress(entry)
                }
            }
            binding.playHint.setOnClickListener { binding.root.performClick() }
        }
    }

    companion object {
        private const val TYPE_HEADER = 0
        private const val TYPE_SERIES = 1
        private const val TYPE_EPISODE = 2
    }
}
