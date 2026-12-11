package com.hongguo.watch.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.hongguo.watch.R
import com.hongguo.watch.data.cache.CacheQualityLabel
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
    private val onBackToSeries: () -> Unit,
    private val onPlay: (VideoCacheEntry) -> Unit,
    private val onDeleteEpisode: (VideoCacheEntry) -> Unit,
    private val onDeleteSeries: (VideoCacheSeriesGroup) -> Unit,
    private val onClearAll: () -> Unit,
    private val onLongPressSeries: (VideoCacheSeriesGroup) -> Boolean = { false },
    private val onLongPressEpisode: (VideoCacheEntry) -> Boolean = { false },
    private val onSelectionToggleSeries: (VideoCacheSeriesGroup) -> Unit = {},
) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
    private var summary: VideoCacheSpaceSummary = VideoCacheSpaceSummary(0, 0, 0, 0)
    private var groups: List<VideoCacheSeriesGroup> = emptyList()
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

    fun submit(summary: VideoCacheSpaceSummary, groups: List<VideoCacheSeriesGroup>) {
        this.summary = summary
        this.groups = groups
        val openId = drillIn?.seriesId
        drillIn = openId?.let { id -> groups.firstOrNull { it.seriesId == id } }
        notifyDataSetChanged()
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
                selectionMode = selectionMode,
                onClearAll = onClearAll,
                onBackToSeries = onBackToSeries,
            )
            is SeriesHolder -> holder.bind(
                group = groups[position - 1],
                selectionMode = selectionMode,
                selected = groups[position - 1].seriesId in selectedSeriesIds,
                onOpen = onOpenSeries,
                onDelete = onDeleteSeries,
                onLongPress = onLongPressSeries,
                onSelectionToggle = onSelectionToggleSeries,
            )
            is EpisodeHolder -> {
                val open = drillIn ?: return
                holder.bind(
                    entry = open.episodes[position - 1],
                    onPlay = onPlay,
                    onDelete = onDeleteEpisode,
                    onLongPress = onLongPressEpisode,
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
            selectionMode: Boolean,
            onClearAll: () -> Unit,
            onBackToSeries: () -> Unit,
        ) {
            val ctx = binding.root.context
            binding.usageLabel.text = ctx.getString(
                R.string.video_cache_usage,
                summary.usedLabel,
                summary.budgetLabel,
            )
            binding.usageBar.progress = summary.usedPercentOfBudget
            binding.freeLabel.text = ctx.getString(R.string.offline_free_space, summary.freeLabel)
            binding.clearAllButton.visibility = android.view.View.VISIBLE
            if (drillIn != null) {
                binding.countLabel.text = ctx.getString(
                    R.string.offline_series_episode_count,
                    drillIn.seriesTitle,
                    drillIn.episodeCount,
                )
                binding.clearAllButton.text = ctx.getString(R.string.offline_back_series)
                binding.clearAllButton.isEnabled = true
                binding.clearAllButton.alpha = 1f
                binding.clearAllButton.setOnClickListener { onBackToSeries() }
                binding.emptyHint.visibility = android.view.View.GONE
            } else {
                binding.countLabel.text = ctx.getString(
                    R.string.offline_series_count,
                    seriesCount,
                    summary.entryCount,
                )
                binding.clearAllButton.text = ctx.getString(R.string.clear_video_cache)
                binding.clearAllButton.isEnabled = summary.entryCount > 0
                binding.clearAllButton.alpha = if (summary.entryCount > 0) 1f else 0.45f
                binding.clearAllButton.setOnClickListener { onClearAll() }
                binding.emptyHint.visibility =
                    if (summary.entryCount == 0) android.view.View.VISIBLE else android.view.View.GONE
                binding.clearAllButton.visibility =
                    if (selectionMode) android.view.View.GONE else android.view.View.VISIBLE
            }
        }
    }

    class SeriesHolder(
        private val binding: ItemOfflineCacheBinding,
    ) : RecyclerView.ViewHolder(binding.root) {
        fun bind(
            group: VideoCacheSeriesGroup,
            selectionMode: Boolean,
            selected: Boolean,
            onOpen: (VideoCacheSeriesGroup) -> Unit,
            onDelete: (VideoCacheSeriesGroup) -> Unit,
            onLongPress: (VideoCacheSeriesGroup) -> Boolean,
            onSelectionToggle: (VideoCacheSeriesGroup) -> Unit,
        ) {
            val ctx = binding.root.context
            binding.title.text = group.seriesTitle
            binding.meta.text = ctx.getString(
                R.string.offline_series_meta,
                group.episodeCount,
                group.sizeLabel,
            )
            binding.playHint.text = ctx.getString(R.string.open_hint)
            binding.selectionCheck.visibility = if (selectionMode) View.VISIBLE else View.GONE
            binding.selectionCheck.isSelected = selected
            binding.selectionCheck.setImageResource(
                if (selected) R.drawable.ic_check_white else 0,
            )
            binding.playHint.visibility = if (selectionMode) View.GONE else View.VISIBLE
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
            onPlay: (VideoCacheEntry) -> Unit,
            onDelete: (VideoCacheEntry) -> Unit,
            onLongPress: (VideoCacheEntry) -> Boolean,
        ) {
            val ctx = binding.root.context
            binding.title.text = ctx.getString(R.string.offline_episode_title, entry.episodeNumber)
            val quality = CacheQualityLabel.sanitize(entry.quality).ifBlank { "—" }
            val size = VideoCacheManager.formatBytes(entry.sizeBytes)
            binding.meta.text = ctx.getString(
                R.string.offline_episode_meta,
                size,
                quality,
            )
            binding.playHint.text = ctx.getString(R.string.resume_hint)
            binding.selectionCheck.visibility = View.GONE
            binding.playHint.visibility = View.VISIBLE
            binding.root.bindSwipeAction(R.string.offline_episode_swipe_delete) { onDelete(entry) }
            binding.root.setOnClickListener {
                if (!binding.root.dismissAction()) onPlay(entry)
            }
            binding.root.setOnLongClickListener {
                binding.root.dismissAction()
                onLongPress(entry)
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
