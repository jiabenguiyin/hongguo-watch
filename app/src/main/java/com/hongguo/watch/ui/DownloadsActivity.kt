// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.ui

import com.hongguo.watch.player.PanelTouchTrace

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.hongguo.watch.HongguoWatchApp
import com.hongguo.watch.R
import com.hongguo.watch.data.cache.DownloadNetwork
import com.hongguo.watch.data.cache.DownloadProgress
import com.hongguo.watch.data.cache.DownloadStatus
import com.hongguo.watch.data.cache.DownloadStep
import com.hongguo.watch.data.cache.DownloadStreamSelector
import com.hongguo.watch.data.cache.DownloadTask
import com.hongguo.watch.data.cache.VideoCacheManager
import com.hongguo.watch.databinding.ActivityDownloadsBinding
import com.hongguo.watch.databinding.ItemDownloadBinding
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

internal fun Context.downloadSummary(tasks: List<DownloadTask>, network: DownloadNetwork): String {
    if (tasks.isEmpty()) return getString(R.string.download_list_title)
    val failed = tasks.count { it.status.failed }
    val status = when {
        tasks.any { it.status == DownloadStatus.QUALITY } -> getString(R.string.download_need_quality)
        tasks.all { it.status == DownloadStatus.PAUSED } -> getString(R.string.download_paused)
        tasks.any { it.status == DownloadStatus.QUEUED } && !network.available ->
            getString(if (network == DownloadNetwork.WAIT_WIFI) R.string.download_wait_wifi else R.string.download_wait_network)
        failed > 0 -> getString(R.string.download_failed_count, failed)
        else -> return getString(R.string.download_list_count, tasks.size)
    }
    return getString(R.string.download_list_status, status)
}

internal suspend fun Activity.confirmDownloadQuality(task: DownloadTask) {
    val message = if (task.multiple) {
        getString(R.string.download_high_quality_batch_message, task.offered, DownloadStreamSelector.MAX_FALLBACK_QUALITY)
    } else getString(R.string.download_high_quality_single_message, task.offered)
    val allow = awaitWatchApproval(
        R.string.download_high_quality_title, message,
        if (task.multiple) R.string.download_high_quality_batch_allow else R.string.download_action,
        R.string.download_high_quality_skip,
        tracePanel = PanelTouchTrace.Panel.DOWNLOAD_QUALITY_CONFIRM,
    )
    (application as HongguoWatchApp).container.downloads.answerQuality(task.batch, allow)
}

class DownloadsActivity : WatchDisplayActivity() {
    private val downloads get() = (application as HongguoWatchApp).container.downloads
    private val seriesId by lazy { intent.getStringExtra(SERIES) }
    private lateinit var binding: ActivityDownloadsBinding
    private val adapter = DownloadAdapter(::showTask)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityDownloadsBinding.inflate(layoutInflater)
        setContentView(binding.root)
        if (WatchUi.isCompactWatch(this)) WatchUi.applyImmersive(this)
        WatchUi.applySafePadding(
            binding.root, topChrome = binding.downloadToolbar, scrollBodies = listOf(binding.downloadList),
        )
        WatchToolbarClock(this, binding.toolbarClock)
        if (seriesId != null) binding.downloadTitle.setText(R.string.download_series_list)
        WatchUi.fitButtonLabel(binding.downloadTitle)
        binding.backButton.setOnClickListener { finish() }
        binding.downloadOptions.setOnClickListener { showActions() }
        binding.downloadList.layoutManager = watchListLayout(binding.root)
        binding.downloadList.enableRectangularMotion()
        binding.downloadList.itemAnimator = null
        binding.downloadList.adapter = adapter
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    // 跨季同时下载时，两条进度都放在列表开头。百分比变化不重新排序。
                    val active = downloads.progress.map { rows -> rows.mapValues { it.value.batch } }.distinctUntilChanged()
                    downloads.tasks.combine(active) { all, running ->
                        val visible = if (seriesId == null) all else all.filter { it.request.seriesId == seriesId }
                        val (working, waiting) = visible.partition {
                            it.status == DownloadStatus.QUEUED && running[it.id] == it.batch
                        }
                        working + waiting
                    }.collect { items ->
                        binding.emptyDownloads.isVisible = items.isEmpty()
                        binding.downloadList.isVisible = items.isNotEmpty()
                        binding.downloadOptions.visibility =
                            if (items.isEmpty() && seriesId == null) View.INVISIBLE else View.VISIBLE
                        adapter.submitList(items)
                    }
                }
                launch { downloads.saveFailed.collect { binding.saveError.isVisible = it } }
                launch {
                    downloads.progress.combine(downloads.network) { progress, network -> progress to network }
                        .collect { (progress, network) -> adapter.updateProgress(progress, network) }
                }
            }
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && WatchUi.isCompactWatch(this)) WatchUi.applyImmersive(this)
    }

    private fun showTask(task: DownloadTask) {
        val request = task.request
        val title = getString(R.string.download_item_title, request.seriesTitle, request.episodeNumber)
        fun matches(item: DownloadTask) = item.batch == task.batch && item.id == task.id
        WatchPanel(this, title, tracePanel = PanelTouchTrace.Panel.DOWNLOAD_TASK).apply {
            when (task.status) {
                DownloadStatus.QUEUED -> option(getText(R.string.download_pause), traceButton = PanelTouchTrace.Button.PAUSE) {
                    lifecycleScope.launch { downloads.pause(::matches) }
                }
                DownloadStatus.QUALITY -> option(getText(R.string.download_quality_action), selected = true, traceButton = PanelTouchTrace.Button.QUALITY) {
                    lifecycleScope.launch { confirmDownloadQuality(task) }
                }
                else -> option(getText(
                    if (task.status.failed) R.string.download_retry else R.string.download_resume,
                ), selected = true, traceButton = if (task.status.failed) PanelTouchTrace.Button.RETRY else PanelTouchTrace.Button.RESUME) {
                    lifecycleScope.launch { downloads.resume(::matches) }
                }
            }
            option(getText(R.string.download_remove), traceButton = PanelTouchTrace.Button.CANCEL_DOWNLOAD) {
                lifecycleScope.launch { downloads.cancel(::matches) }
            }
            show()
        }
    }

    private fun showActions() {
        val items = adapter.currentList
        val selection = items.mapTo(hashSetOf()) { it.batch to it.id }
        fun selected(item: DownloadTask) = (item.batch to item.id) in selection
        WatchPanel(this, getText(R.string.download_list_options)).apply {
            if (seriesId != null) option(getText(R.string.download_list_all)) {
                open(this@DownloadsActivity)
            }
            if (items.any { it.status.failed }) option(getText(R.string.download_retry_failed)) {
                lifecycleScope.launch { downloads.resume { selected(it) && it.status.failed } }
            }
            if (items.any { it.status == DownloadStatus.PAUSED }) option(getText(R.string.download_resume_all)) {
                lifecycleScope.launch { downloads.resume { selected(it) && it.status == DownloadStatus.PAUSED } }
            }
            if (items.any { it.status == DownloadStatus.QUEUED }) option(getText(R.string.download_pause_all)) {
                lifecycleScope.launch { downloads.pause(::selected) }
            }
            if (items.isNotEmpty()) option(getText(R.string.download_remove_all)) {
                confirmWatchAction(
                    R.string.download_remove_all, getString(R.string.download_remove_prompt, items.size),
                    R.string.download_remove_confirm, R.string.download_keep,
                ) { lifecycleScope.launch { downloads.cancel(::selected) } }
            }
            show()
        }
    }

    companion object {
        private const val SERIES = "series"
        fun open(context: Context, seriesId: String? = null) {
            context.startActivity(Intent(context, DownloadsActivity::class.java).putExtra(SERIES, seriesId))
        }
    }
}

private class DownloadAdapter(private val onClick: (DownloadTask) -> Unit) :
    ListAdapter<DownloadTask, DownloadAdapter.Holder>(object : DiffUtil.ItemCallback<DownloadTask>() {
        override fun areItemsTheSame(oldItem: DownloadTask, newItem: DownloadTask) =
            oldItem.id == newItem.id && oldItem.batch == newItem.batch
        override fun areContentsTheSame(oldItem: DownloadTask, newItem: DownloadTask) = oldItem == newItem
    }) {
    class Holder(val row: ItemDownloadBinding) : RecyclerView.ViewHolder(row.root)
    private var progress: Map<String, DownloadProgress> = emptyMap()
    private var network = DownloadNetwork.OFFLINE

    fun updateProgress(next: Map<String, DownloadProgress>, state: DownloadNetwork) {
        val previous = progress
        progress = next
        val changed = network != state
        network = state
        if (changed) {
            notifyItemRangeChanged(0, itemCount)
        } else {
            currentList.forEachIndexed { index, task ->
                if (previous[task.id] != next[task.id]) notifyItemChanged(index)
            }
        }
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
        Holder(ItemDownloadBinding.inflate(LayoutInflater.from(parent.context), parent, false))

    override fun onBindViewHolder(holder: Holder, position: Int) = with(holder.row) {
        val item = getItem(position)
        val ctx = root.context
        val active = progress[item.id]?.takeIf { it.batch == item.batch && item.status == DownloadStatus.QUEUED }
        val percent = active?.takeIf { it.total > 0 }?.let {
            (it.bytes.toDouble() / it.total * 100).toInt().coerceIn(0, 100)
        }
        val label = when {
            item.status == DownloadStatus.PAUSED -> ctx.getString(R.string.download_paused)
            item.status == DownloadStatus.QUALITY -> ctx.getString(R.string.download_need_quality)
            item.status == DownloadStatus.SOURCE_FAILED -> ctx.getString(R.string.download_failed_source)
            item.status == DownloadStatus.TRANSFER_FAILED -> ctx.getString(R.string.download_failed_transfer)
            item.status == DownloadStatus.NO_SPACE -> ctx.getString(R.string.download_need_space)
            network == DownloadNetwork.WAIT_WIFI -> ctx.getString(R.string.download_wait_wifi)
            network == DownloadNetwork.OFFLINE -> ctx.getString(R.string.download_wait_network)
            active == null -> ctx.getString(R.string.download_queue_waiting)
            active.step == DownloadStep.RESOLVING -> ctx.getString(R.string.download_resolving)
            active.step == DownloadStep.RETRY -> ctx.getString(R.string.download_retrying, active.retry)
            percent != null -> ctx.getString(R.string.download_progress_percent, percent)
            active.bytes > 0 -> ctx.getString(R.string.download_progress_unknown, VideoCacheManager.formatBytes(active.bytes))
            else -> ctx.getString(R.string.download_writing)
        }
        val color = when {
            item.status.failed -> R.color.watch_rose
            item.status == DownloadStatus.QUALITY || active?.step == DownloadStep.RETRY -> R.color.watch_gold
            active != null -> R.color.watch_teal
            else -> R.color.watch_label
        }
        seriesName.text = item.request.seriesTitle.ifBlank { item.request.seriesId }
        downloadStatus.text = ctx.getString(R.string.download_item_state, item.request.episodeNumber, label)
        downloadStatus.setTextColor(ContextCompat.getColor(ctx, color))
        downloadProgress.isVisible = percent != null
        downloadProgress.progress = percent ?: 0
        root.setOnClickListener { onClick(item) }
    }
}
