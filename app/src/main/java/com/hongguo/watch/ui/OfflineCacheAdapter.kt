package com.hongguo.watch.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.view.isVisible
import androidx.recyclerview.widget.RecyclerView
import com.hongguo.watch.R
import com.hongguo.watch.data.cache.CacheQualityLabel
import com.hongguo.watch.data.cache.CachedDanmakuMeta
import com.hongguo.watch.data.cache.VideoCacheEntry
import com.hongguo.watch.data.cache.VideoCacheManager
import com.hongguo.watch.data.cache.VideoCacheSeriesGroup
import com.hongguo.watch.databinding.ItemOfflineCacheBinding
import com.hongguo.watch.databinding.ItemOfflineHeaderBinding

/**
 * 库 · 离线段：先按剧分组，进入分集后把续播放在最前面。
 */
class OfflineCacheAdapter(
    private val onOpenSeries: (VideoCacheSeriesGroup) -> Unit,
    private val onResumeSeries: (VideoCacheSeriesGroup) -> Unit,
    private val onPlay: (VideoCacheEntry) -> Unit,
    private val onDeleteEpisode: (VideoCacheEntry) -> Unit,
    private val onDeleteSeries: (VideoCacheSeriesGroup) -> Unit,
    private val onLongPressSeries: (VideoCacheSeriesGroup) -> Boolean = { false },
    private val onLongPressEpisode: (VideoCacheEntry) -> Boolean = { false },
    private val onSelectionToggleSeries: (VideoCacheSeriesGroup) -> Unit = {},
    private val onSelectionToggleEpisode: (VideoCacheEntry) -> Unit = {},
) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
    private var groups: List<VideoCacheSeriesGroup> = emptyList()
    private var resumeTargets: Map<String, OfflineResumeTarget> = emptyMap()
    private var danmakuMeta: Map<String, CachedDanmakuMeta> = emptyMap()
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
        groups: List<VideoCacheSeriesGroup>,
        resumeTargets: Map<String, OfflineResumeTarget> = this.resumeTargets,
        danmakuMeta: Map<String, CachedDanmakuMeta> = this.danmakuMeta,
    ) {
        this.groups = groups
        this.resumeTargets = resumeTargets
        this.danmakuMeta = danmakuMeta
        val openId = drillIn?.seriesId
        drillIn = openId?.let { id -> groups.firstOrNull { it.seriesId == id } }
        notifyDataSetChanged()
    }

    fun cachedDanmakuCount(group: VideoCacheSeriesGroup): Int =
        group.episodes.count { it.id in danmakuMeta }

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

    private val hasResumeHeader: Boolean
        get() = !selectionMode && drillIn?.episodes?.isNotEmpty() == true

    override fun getItemViewType(position: Int): Int = when {
        position == 0 && hasResumeHeader -> TYPE_HEADER
        drillIn != null -> TYPE_EPISODE
        else -> TYPE_SERIES
    }

    override fun getItemCount(): Int =
        (drillIn?.episodes?.size ?: groups.size) + if (hasResumeHeader) 1 else 0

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
            is HeaderHolder -> drillIn?.let { group ->
                holder.bind(group, resumeTargets[group.seriesId], onResumeSeries)
            }
            is SeriesHolder -> {
                val group = groups[position]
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
                val entry = open.episodes[if (hasResumeHeader) position - 1 else position]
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
            group: VideoCacheSeriesGroup,
            target: OfflineResumeTarget?,
            onResume: (VideoCacheSeriesGroup) -> Unit,
        ) {
            val episode = target?.entry ?: group.episodes.first()
            val context = binding.root.context
            binding.resumeSeriesButton.text = when {
                target?.fromHistory != true -> context.getString(R.string.watch_play_episode, episode.episodeNumber)
                target.progressPercent != null -> context.getString(
                    R.string.offline_resume_series_button_pct, episode.episodeNumber, target.progressPercent,
                )
                else -> context.getString(R.string.watch_offline_resume, episode.episodeNumber)
            }
            binding.root.setOnClickListener { onResume(group) }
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
            binding.seriesCover.isVisible = !selectionMode && WatchUi.availableWidthDp(ctx) >= 180
            if (binding.seriesCover.isVisible) {
                binding.seriesCover.loadCoverFast(group.cover, width = 108, height = 144, radiusDp = 6f)
            }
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
            binding.playHint.contentDescription = ctx.getString(
                if (resumeTarget?.fromHistory == true) R.string.redfruit_cloud_action_resume else R.string.play_now,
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
            val baseMeta = ctx.getString(R.string.offline_episode_meta, quality, size)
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
            binding.episodeProgress.isVisible = isResumedEpisode && resumeProgressPercent != null
            binding.episodeProgress.progress = resumeProgressPercent ?: 0
            binding.playHint.setBackgroundResource(
                if (isResumedEpisode) R.drawable.bg_watch_primary else R.drawable.bg_watch_circle,
            )
            binding.playHint.contentDescription = ctx.getString(
                if (isResumedEpisode) R.string.watch_offline_resume else R.string.watch_play_episode,
                entry.episodeNumber,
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
