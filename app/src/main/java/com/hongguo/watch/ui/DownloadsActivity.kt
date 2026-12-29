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
import androidx.recyclerview.widget.ConcatAdapter
import androidx.recyclerview.widget.DiffUtil
import com.hongguo.watch.data.cache.BookTask
import com.hongguo.watch.data.cache.BookProgress
import com.hongguo.watch.data.reader.Novel
import com.hongguo.watch.data.reader.NovelGaps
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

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
    private val books get() = (application as HongguoWatchApp).container.bookDownloads
    private val bookAdapter = BookAdapter(::showBookTask) { task ->
        lifecycleScope.launch { books.change(setOf(task.id), null) }
    }
    private val seriesId by lazy { intent.getStringExtra(SERIES) }
    private lateinit var binding: ActivityDownloadsBinding
    private lateinit var rowSwipe: SwipeRevealTouchListener
    private val adapter = DownloadAdapter(
        onClick = ::showTask,
        onRemove = { task ->
            lifecycleScope.launch {
                downloads.cancel { it.batch == task.batch && it.id == task.id }
            }
        },
    )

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
        binding.downloadList.adapter = if (seriesId == null) ConcatAdapter(bookAdapter, adapter) else adapter
        rowSwipe = SwipeRevealTouchListener(binding.downloadList)
        binding.downloadList.addOnItemTouchListener(rowSwipe)
        binding.downloadList.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                if (dy != 0) rowSwipe.closeOpenRow(animate = false)
            }
        })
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
                    }.combine(books.tasks) { videos, batches ->
                        videos to (videos.isEmpty() && (seriesId != null || batches.isEmpty()))
                    }.collect { (items, empty) ->
                        binding.emptyDownloads.isVisible = empty
                        binding.downloadList.isVisible = !empty
                        binding.downloadOptions.visibility =
                            if (empty && seriesId == null) View.INVISIBLE else View.VISIBLE
                        adapter.submitList(items)
                    }
                }
                launch {
                    downloads.saveFailed.combine(books.saveFailed) { video, book -> video || (seriesId == null && book) }
                        .collect { binding.saveError.isVisible = it }
                }
                if (seriesId == null) launch {
                    combine(books.tasks, books.progress, books.network, books.running) { all, progress, net, running ->
                        all.map { BookRow(it, progress[it.id] ?: BookProgress(it.done, 0), net, it.id == running) }
                    }.collect { bookAdapter.submitList(it) }
                }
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

    private fun showBookTask(task: BookTask) {
        val queued = task.status == DownloadStatus.QUEUED
        val activity = this
        val saved = books.progress.value[task.id]?.done ?: task.done
        WatchPanel(this, task.label).apply {
            if (task.voice.isNotBlank()) message("音色 · ${task.voice}")
            task.reasonFor(saved).takeIf { it.isNotBlank() }?.let { reason ->
                // 把总数和分项分行，避免小圆屏将“待核对”拆到两行。
                message(if (!task.audio && reason.startsWith("还缺 ")) reason.replaceFirst(" · ", "\n") else reason)
            }
            if (task.canContinueLaterChapters) {
                val next = task.chapters.firstOrNull { it.id == task.nextChapterId }?.index
                option(next?.let { "从第 $it 章继续" } ?: "缓存后续章节", selected = true) {
                    lifecycleScope.launch { books.continueLaterChapters(task) }
                }
            }
            if (task.canReselect) {
                val missing = task.chapters.size - saved
                val action = if (task.canContinueLaterChapters) "查看未缓存" else "查看缺章"
                if (missing > 0) option("$action · $missing") { showMissing(task) }
                option("重新选章") {
                    val account = (activity.application as HongguoWatchApp).container.redfruitAccount
                    if (task.owner != account.readerOwner()) {
                        android.widget.Toast.makeText(activity, "请先切回下载时的账号", android.widget.Toast.LENGTH_SHORT).show()
                    } else {
                        activity.showNovelOfflineCachePanel(
                            Novel(task.bookId, task.title, task.author, task.cover), selectOnly = true,
                        )
                    }
                }
            }
            option(if (task.canReselect) "补齐全部缺章" else getText(when {
                queued -> R.string.download_pause
                task.status.failed -> R.string.download_retry
                else -> R.string.download_resume
            })) {
                lifecycleScope.launch {
                    books.change(setOf(task.id), if (queued) DownloadStatus.PAUSED else DownloadStatus.QUEUED)
                }
            }
            if (queued && !task.mobile && books.network.value == DownloadNetwork.MOBILE) {
                option("本批允许使用流量") {
                    confirmWatchAction(R.string.book_download_mobile, "这批章节可能消耗较多流量，建议使用 Wi-Fi。", R.string.download_resume) {
                        lifecycleScope.launch { books.allowMobile(task.id) }
                    }
                }
            }
            option(getText(R.string.book_download_remove)) {
                lifecycleScope.launch { books.change(setOf(task.id), null) }
            }
            show()
        }
    }

    private fun showMissing(task: BookTask) {
        val container = (application as HongguoWatchApp).container
        val activity = this
        fun valid() = task.owner == container.redfruitAccount.readerOwner() &&
            books.tasks.value.any { it.id == task.id && it.canReselect }
        fun hint(text: String) = android.widget.Toast.makeText(activity, text, android.widget.Toast.LENGTH_SHORT).show()
        if (!valid()) return hint("任务或账号已变化，请重新打开")
        val wait = WatchPanel(this, "未缓存章节").apply { message("正在核对本机目录…"); show() }
        val job = lifecycleScope.launch {
            val rows = withContext(Dispatchers.IO) {
                val cache = container.novelCache
                NovelGaps.list(task.chapters.map { it.id }, cache.cachedChapterIds(task.bookId), cache.readDirectory(task.bookId))
            }
            if (!wait.isShowing || isFinishing || isDestroyed) return@launch
            wait.dismiss()
            if (!valid()) return@launch hint("任务或账号已变化，请重新打开")
            if (rows.isEmpty()) return@launch hint("本批已全部缓存")
            chapterDirectory(
                rows.size, 0, title = "未缓存 · ${rows.size} 章",
                label = { rows[it].label }, ordinal = { rows[it].number },
            ) { index ->
                val gap = rows[index]
                WatchPanel(activity, gap.label).apply {
                    option("只补这一章", selected = true) {
                        lifecycleScope.launch {
                            if (!valid() || !books.retryChapter(task, gap.id)) hint("任务已变化，请重新打开")
                        }
                    }
                    if (gap.number != null) option("打开本章") {
                        if (valid()) activity.openNovel(Novel(task.bookId, task.title, task.author, task.cover), gap.id)
                        else hint("任务或账号已变化，请重新打开")
                    }
                    show()
                }
            }
        }
        wait.setOnCancelListener { job.cancel() }
    }

    private fun showActions() {
        val items = adapter.currentList
        val batches = bookAdapter.currentList.map { it.task }
        suspend fun changeBooks(status: DownloadStatus?, match: (BookTask) -> Boolean) {
            val ids = batches.filter(match).mapTo(hashSetOf()) { it.id }
            if (ids.isNotEmpty()) books.change(ids, status)
        }
        val selection = items.mapTo(hashSetOf()) { it.batch to it.id }
        fun selected(item: DownloadTask) = (item.batch to item.id) in selection
        WatchPanel(this, getText(R.string.download_list_options)).apply {
            if (seriesId != null) option(getText(R.string.download_list_all)) {
                open(this@DownloadsActivity)
            }
            if (items.any { it.status.failed } || batches.any { it.status.failed }) option(getText(R.string.download_retry_failed)) {
                lifecycleScope.launch {
                    changeBooks(DownloadStatus.QUEUED) { it.status.failed }
                    if (items.isNotEmpty()) downloads.resume { selected(it) && it.status.failed }
                }
            }
            if (items.any { it.status == DownloadStatus.PAUSED } || batches.any { it.status == DownloadStatus.PAUSED }) option(getText(R.string.download_resume_all)) {
                lifecycleScope.launch {
                    changeBooks(DownloadStatus.QUEUED) { it.status == DownloadStatus.PAUSED }
                    if (items.isNotEmpty()) downloads.resume { selected(it) && it.status == DownloadStatus.PAUSED }
                }
            }
            if (items.any { it.status == DownloadStatus.QUEUED } || batches.any { it.status == DownloadStatus.QUEUED }) option(getText(R.string.download_pause_all)) {
                lifecycleScope.launch {
                    changeBooks(DownloadStatus.PAUSED) { it.status == DownloadStatus.QUEUED }
                    if (items.isNotEmpty()) downloads.pause(::selected)
                }
            }
            if (items.isNotEmpty() || batches.isNotEmpty()) option(getText(R.string.download_remove_all)) {
                confirmWatchAction(
                    R.string.download_remove_all, getString(R.string.download_remove_prompt, items.size + batches.size),
                    R.string.download_remove_confirm, R.string.download_keep,
                ) {
                    lifecycleScope.launch {
                        changeBooks(null) { true }
                        if (items.isNotEmpty()) downloads.cancel(::selected)
                    }
                }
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

private class DownloadAdapter(
    private val onClick: (DownloadTask) -> Unit,
    private val onRemove: (DownloadTask) -> Unit,
) :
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
        root.bindSwipeAction(
            label = R.string.download_remove,
            onDelete = { onRemove(item) },
            pillText = R.string.reservations_delete_confirm_action,
            itemKey = "${item.batch}:${item.id}",
        )
        rowContent.setOnClickListener {
            if (root.dismissAction()) return@setOnClickListener
            onClick(item)
        }
    }
}

private data class BookRow(val task: BookTask, val progress: BookProgress, val network: DownloadNetwork, val active: Boolean)

private class BookAdapter(
    private val tap: (BookTask) -> Unit,
    private val remove: (BookTask) -> Unit,
) : ListAdapter<BookRow, DownloadAdapter.Holder>(object : DiffUtil.ItemCallback<BookRow>() {
    override fun areItemsTheSame(oldItem: BookRow, newItem: BookRow) = oldItem.task.id == newItem.task.id
    override fun areContentsTheSame(oldItem: BookRow, newItem: BookRow) = oldItem == newItem
}) {
    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
        DownloadAdapter.Holder(ItemDownloadBinding.inflate(LayoutInflater.from(parent.context), parent, false))

    override fun onBindViewHolder(holder: DownloadAdapter.Holder, position: Int) = with(holder.row) {
        val (item, p, network, active) = getItem(position)
        val ctx = root.context
        val label = when {
            item.status == DownloadStatus.PAUSED -> item.reason.ifBlank { ctx.getString(R.string.download_paused) }
            item.status.failed -> item.reasonFor(p.done).ifBlank { "下载失败" }
            network == DownloadNetwork.OFFLINE -> ctx.getString(R.string.download_wait_network)
            !item.permits(network) -> ctx.getString(R.string.download_wait_wifi)
            !active -> ctx.getString(R.string.download_queue_waiting)
            p.chapter == 0 -> "准备中"
            p.total > 0 -> "第${p.chapter}章 ${(100.0 * p.bytes / p.total).toInt()}%"
            else -> "第${p.chapter}章"
        }
        seriesName.text = item.label
        downloadStatus.text = "${p.done}/${item.chapters.size} 章 · $label"
        downloadStatus.setTextColor(ContextCompat.getColor(ctx, when {
            item.status.failed -> R.color.watch_rose
            active -> R.color.watch_teal
            else -> R.color.watch_label
        }))
        downloadProgress.isVisible = true
        downloadProgress.progress = p.percent(item.chapters.size)
        root.bindSwipeAction(label = R.string.book_download_remove, onDelete = { remove(item) },
            pillText = R.string.reservations_delete_confirm_action, itemKey = item.id)
        rowContent.setOnClickListener { if (!root.dismissAction()) tap(item) }
    }
}
