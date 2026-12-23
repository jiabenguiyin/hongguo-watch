// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.ui

import android.os.Bundle
import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.hongguo.watch.HongguoWatchApp
import com.hongguo.watch.R
import com.hongguo.watch.data.reader.Novel
import com.hongguo.watch.data.reader.NovelRelatedSource
import com.hongguo.watch.databinding.ActivityNovelRelatedBinding
import com.hongguo.watch.databinding.ItemNovelBinding
import com.hongguo.watch.databinding.ItemNovelPosterBinding
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 相关推荐页：跟随「列表模式」全局偏好。
 * 列表模式用 [item_novel] 行；海报模式按形状分列（圆屏/窄屏 2 列、矩形屏 3 列）。
 */
class NovelRelatedActivity : WatchDisplayActivity() {
    private lateinit var binding: ActivityNovelRelatedBinding
    private lateinit var toolbarClock: WatchToolbarClock
    private val adapter = RelatedAdapter()
    private val container get() = (application as HongguoWatchApp).container
    private val repo get() = container.repository
    private var source: Novel? = null
    private var loadJob: Job? = null
    private var loadFailed = false
    private var listMode = false
    private var columns = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        source = intent.getStringExtra(EXTRA_NOVEL)?.let(Novel::restore)
        if (source == null) {
            finish()
            return
        }
        binding = ActivityNovelRelatedBinding.inflate(layoutInflater)
        setContentView(binding.root)
        if (WatchUi.isCompactWatch(this)) WatchUi.applyImmersive(this)
        toolbarClock = WatchToolbarClock(this, binding.toolbarClock)
        WatchUi.applySafePadding(
            binding.root,
            topChrome = binding.relatedBar,
            scrollBodies = listOf(binding.relatedList),
        )
        binding.backButton.setOnClickListener { finish() }
        binding.relatedList.adapter = adapter
        binding.relatedList.enableRectangularMotion()
        binding.relatedStatus.setOnClickListener { if (loadFailed) load() }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                container.settings.libraryLayoutList.collect { applyLayout(it) }
            }
        }
        load()
    }

    override fun onResume() {
        super.onResume()
        toolbarClock.refresh()
    }

    override fun onDestroy() {
        loadJob?.cancel()
        super.onDestroy()
    }

    /** 同库页海报规则：圆屏/极窄 2 列，矩形宽屏 3 列；列表模式走行布局。 */
    private fun applyLayout(useList: Boolean) {
        val nextColumns = WatchPresentation.novelColumns(
            listMode = useList,
            round = WatchUi.useRoundLayout(this),
            widthDp = WatchUi.availableWidthDp(this),
        )
        if (useList == listMode && nextColumns == columns) return
        listMode = useList
        columns = nextColumns
        binding.relatedList.layoutManager = if (useList) {
            watchListLayout(binding.root)
        } else {
            GridLayoutManager(this, nextColumns)
        }
        binding.relatedList.recycledViewPool.clear()
        adapter.listMode = useList
        adapter.notifyDataSetChanged()
    }

    private fun load() {
        val novel = source ?: return
        loadJob?.cancel()
        loadFailed = false
        adapter.rows = emptyList()
        adapter.notifyDataSetChanged()
        binding.relatedHint.isVisible = false
        binding.relatedList.isVisible = false
        binding.relatedStatus.isVisible = true
        binding.relatedStatus.text = getString(R.string.novel_related_loading)
        loadJob = lifecycleScope.launch {
            try {
                val related = withContext(Dispatchers.IO) { repo.novelRelated(novel) }
                if (related.books.isEmpty()) {
                    binding.relatedHint.isVisible = false
                    binding.relatedList.isVisible = false
                    binding.relatedStatus.isVisible = true
                    binding.relatedStatus.text = getString(R.string.novel_related_empty)
                } else {
                    binding.relatedStatus.isVisible = false
                    binding.relatedHint.text = if (related.source == NovelRelatedSource.STORE) {
                        getString(R.string.novel_related_more_hint, related.books.size)
                    } else {
                        getString(
                            R.string.novel_related_page_hint,
                            novel.title,
                            related.books.size,
                        )
                    }
                    binding.relatedHint.isVisible = true
                    binding.relatedList.isVisible = true
                    adapter.rows = related.books
                    adapter.notifyDataSetChanged()
                    binding.relatedList.scrollToPosition(0)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                loadFailed = true
                binding.relatedHint.isVisible = false
                binding.relatedList.isVisible = false
                binding.relatedStatus.isVisible = true
                binding.relatedStatus.text = getString(R.string.novel_related_failed)
            }
        }
    }

    private inner class RelatedAdapter : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        var rows: List<Novel> = emptyList()
        var listMode: Boolean = false

        override fun getItemCount(): Int = rows.size

        override fun getItemViewType(position: Int): Int = if (listMode) 0 else 1

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            val inflater = LayoutInflater.from(parent.context)
            return if (viewType == 0) {
                ListHolder(ItemNovelBinding.inflate(inflater, parent, false))
            } else {
                PosterHolder(ItemNovelPosterBinding.inflate(inflater, parent, false))
            }
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            val novel = rows[position]
            when (holder) {
                is ListHolder -> holder.bind(novel)
                is PosterHolder -> holder.bind(novel)
            }
        }

        private inner class ListHolder(
            private val ui: ItemNovelBinding,
        ) : RecyclerView.ViewHolder(ui.root) {
            fun bind(novel: Novel) {
                ui.title.text = novel.title
                ui.author.text = listOf(
                    if (novel.count > 0) "共 ${novel.count} 章" else "",
                    novel.author,
                ).filter(String::isNotBlank).joinToString(" · ")
                ui.cover.loadCoverFast(
                    novel.cover,
                    width = 110,
                    height = 148,
                    radiusDp = 5f,
                    placeholderRes = R.drawable.bg_reader_cover,
                    errorRes = R.drawable.bg_reader_cover,
                    bookCover = true,
                )
                ui.root.setOnClickListener { showNovel(novel) }
            }
        }

        private inner class PosterHolder(
            private val ui: ItemNovelPosterBinding,
        ) : RecyclerView.ViewHolder(ui.root) {
            fun bind(novel: Novel) {
                ui.posterTitle.text = novel.title
                ui.posterMeta.text = listOf(
                    novel.author,
                    if (novel.count > 0) "共 ${novel.count} 章" else "",
                ).filter(String::isNotBlank).joinToString(" · ")
                ui.posterCover.loadCoverFast(
                    novel.cover,
                    width = 180,
                    height = 240,
                    radiusDp = 6f,
                    placeholderRes = R.drawable.bg_reader_cover,
                    errorRes = R.drawable.bg_reader_cover,
                    bookCover = true,
                )
                ui.root.setOnClickListener { showNovel(novel) }
            }
        }
    }

    companion object {
        internal const val EXTRA_NOVEL = "novel"
    }
}
