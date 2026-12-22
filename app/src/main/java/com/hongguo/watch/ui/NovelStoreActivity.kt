// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.ui

import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.os.Bundle
import android.util.Log
import android.view.Gravity
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.RecyclerView
import com.hongguo.watch.HongguoWatchApp
import com.hongguo.watch.R
import com.hongguo.watch.data.reader.InvalidBook
import com.hongguo.watch.data.reader.Novel
import com.hongguo.watch.data.reader.NovelList
import com.hongguo.watch.databinding.ActivityNovelStoreBinding
import com.hongguo.watch.databinding.ItemNovelBinding
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class NovelStoreActivity : WatchDisplayActivity() {
    private lateinit var binding: ActivityNovelStoreBinding
    private val repo get() = (application as HongguoWatchApp).container.repository
    private val adapter = NovelRows()
    private var job: Job? = null
    private var query = ""
    private var page: NovelList? = null
    private var recommendations: NovelList? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityNovelStoreBinding.inflate(layoutInflater)
        setContentView(binding.root)
        if (WatchUi.isCompactWatch(this)) WatchUi.applyImmersive(this)
        WatchToolbarClock(this, binding.toolbarClock)
        WatchUi.applySafePadding(binding.root, topChrome = binding.storeBar, scrollBodies = listOf(binding.books))
        binding.backButton.setOnClickListener { if (query.isBlank()) finish() else load("") }
        binding.shelfButton.setOnClickListener {
            if (intent.getBooleanExtra("fromShelf", false)) finish()
            else startActivity(Intent(this, BookshelfActivity::class.java).putExtra("fromStore", true))
        }
        binding.books.layoutManager = watchListLayout(binding.root)
        binding.books.enableRectangularMotion()
        binding.books.itemAnimator = null
        binding.books.adapter = adapter
        binding.searchRow.requestFocus()
        binding.search.setOnClickListener { submit() }
        binding.query.setOnEditorActionListener { _, action, event ->
            if (action == EditorInfo.IME_ACTION_SEARCH ||
                (event?.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN)
            ) {
                submit()
                true
            } else false
        }
        binding.status.setOnClickListener { if (job?.isActive != true) load(query) }
        load(savedInstanceState?.getString("search").orEmpty())
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString("search", query)
        super.onSaveInstanceState(outState)
    }

    private fun submit() {
        (getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager)
            ?.hideSoftInputFromWindow(binding.query.windowToken, 0)
        binding.searchRow.requestFocus()
        load(binding.query.text.toString().trim())
    }

    private fun render(list: NovelList) {
        page = list
        binding.books.isVisible = list.books.isNotEmpty()
        binding.status.isVisible = list.books.isEmpty()
        binding.status.text = if (query.isBlank()) "暂时没有推荐，点此重试" else "没找到文字版，换个书名试试"
        adapter.rows = list.books
        adapter.notifyDataSetChanged()
        binding.books.scrollToPosition(0)
    }

    private fun load(term: String, more: Boolean = false) {
        job?.cancel()
        query = term
        binding.storeTitle.setText(if (term.isEmpty()) R.string.reader_store else R.string.reader_store_feed)
        if (term.isEmpty()) binding.query.setText("")
        val prior = if (more) page else null
        if (prior == null && term.isEmpty() && recommendations != null) {
            render(requireNotNull(recommendations))
            return
        }
        if (prior == null) {
            binding.books.isVisible = false
            binding.status.isVisible = true
            binding.status.text = "正在找书…"
        }
        job = lifecycleScope.launch {
            try {
                val result = repo.novelList(term, prior?.next ?: 0, prior?.session.orEmpty())
                val loaded = when {
                    prior == null -> result
                    term.isNotBlank() -> result.copy(books = (prior.books + result.books).distinctBy { it.id },
                        more = result.more && result.books.any { added -> prior.books.none { it.id == added.id } })
                    result.books.isEmpty() -> prior.copy(more = false)
                    else -> result
                }
                if (term.isEmpty()) recommendations = loaded
                render(loaded)
                if (prior != null && term.isNotBlank()) binding.books.scrollToPosition(prior.books.lastIndex.coerceAtLeast(0))
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                if (prior == null) binding.status.text = "加载失败，点此重试\n本地书可在书架打开"
                else Toast.makeText(this@NovelStoreActivity, "网络不稳定，请稍后重试", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private inner class NovelRows : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        var rows = emptyList<Novel>()
        override fun getItemCount() = rows.size + if (page?.more == true) 1 else 0
        override fun getItemViewType(position: Int) = if (position == rows.size) 1 else 0

        override fun onCreateViewHolder(parent: ViewGroup, type: Int): RecyclerView.ViewHolder {
            if (type == 0) return BookRow(ItemNovelBinding.inflate(LayoutInflater.from(parent.context), parent, false))
            return object : RecyclerView.ViewHolder(TextView(parent.context).apply {
                layoutParams = RecyclerView.LayoutParams(-1, WatchUi.dp(context, 35f))
                gravity = Gravity.CENTER
                textSize = 12f
                setTextColor(ContextCompat.getColor(context, R.color.watch_rose))
                setBackgroundResource(R.drawable.bg_watch_quiet)
            }) {}
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            if (holder !is BookRow) {
                (holder.itemView as TextView).setText(if (query.isBlank()) R.string.reader_refresh else R.string.reader_load_more)
                holder.itemView.setOnClickListener { if (job?.isActive != true) load(query, true) }
                return
            }
            val item = rows[position]
            with(holder.ui) {
                title.text = item.title
                author.text = listOf(if (item.count > 0) "共 " + item.count + " 章" else "", item.author)
                    .filter(String::isNotBlank).joinToString(" · ")
                cover.loadCoverFast(item.cover, 110, 148, 5f,
                    R.drawable.bg_reader_cover, R.drawable.bg_reader_cover, bookCover = true)
                root.setOnClickListener { showNovel(item) }
            }
        }
    }
    private class BookRow(val ui: ItemNovelBinding) : RecyclerView.ViewHolder(ui.root)
}

internal fun WatchDisplayActivity.openNovel(novel: Novel, chapter: String? = null) {
    startActivity(Intent(this, BookReaderActivity::class.java)
        .putExtra(BookReaderActivity.FROM_STORE, this is NovelStoreActivity)
        .putExtra(BookReaderActivity.FROM_DRAMA, this is DetailActivity)
        .putExtra(BookReaderActivity.ONLINE, novel.json())
        .putExtra(BookReaderActivity.CHAPTER, chapter))
}

internal fun WatchDisplayActivity.showNovel(novel: Novel) {
    val activity = this
    val account = (application as HongguoWatchApp).container.redfruitAccount
    val shelf = NovelShelf(this, account.readerOwner())
    val recent = shelf.entry(novel)
    val saved = recent.updated > 0
    val panel = WatchPanel(this, "小说详情")
    with(panel) {
        body(TextView(context).apply {
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            text = novel.title
            setTextColor(ContextCompat.getColor(context, R.color.text_primary))
        })
        val meta = listOf(novel.author, if (novel.count > 0) "共 " + novel.count + " 章" else "")
            .filter(String::isNotBlank).joinToString(" · ")
        if (meta.isNotEmpty()) message(meta, 11f)
        option(if (recent.chapterId.isNotEmpty()) "继续阅读" else "开始阅读", true) { openNovel(novel) }
        val shelfLabel = if (recent.pinned) "取消置顶" else if (saved) "置顶书籍" else "加入书架"
        val gridLabels = buildList {
            add(getString(R.string.reader_listen_book))
            add("目录")
            add(shelfLabel)
            if (account.isLoggedIn()) add("红果云书架")
        }
        optionsGrid(gridLabels) {
            when (it) {
                0 -> AudiobookDetailActivity.openFromNovel(
                    activity,
                    novel,
                    startChapterId = recent.chapterId.takeIf { cid -> cid.isNotBlank() },
                )
                1 -> {
                    val wait = WatchPanel(activity, "章节目录").apply { message("正在加载目录…"); show() }
                    val load = lifecycleScope.launch {
                        try {
                            val container = (application as HongguoWatchApp).container
                            val dir = runCatching { container.repository.novelDirectory(novel) }.getOrNull()
                                ?: withContext(Dispatchers.IO) { container.novelCache.readDirectory(novel.id) }
                                ?: throw InvalidBook("目录加载失败，请检查网络")
                            if (!wait.isShowing) return@launch
                            val cachedIds = withContext(Dispatchers.IO) {
                                container.novelCache.cachedChapterIds(novel.id)
                            }
                            wait.dismiss()
                            val current = dir.chapters.indexOfFirst { c -> c.id == recent.chapterId }
                            chapterDirectory(
                                dir.chapters.size,
                                current,
                                label = { i ->
                                    val ch = dir.chapters[i]
                                    if (ch.id in cachedIds) "${ch.title} · 离线" else ch.title
                                },
                            ) { index ->
                                openNovel(dir.book, dir.chapters[index].id)
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            wait.dismiss()
                            Toast.makeText(activity, (e as? InvalidBook)?.message ?: "目录加载失败，请重试", Toast.LENGTH_SHORT).show()
                        }
                    }
                    wait.setOnCancelListener { load.cancel() }
                }
                2 -> {
                    shelf.save(recent.copy(pinned = !recent.pinned, updated = recent.updated.takeIf { it > 0L }
                        ?: System.currentTimeMillis()))
                    Toast.makeText(activity, if (recent.pinned) "已取消置顶" else "已加入书架并置顶", Toast.LENGTH_SHORT).show()
                    if (activity is BookshelfActivity) activity.refresh()
                }
                3 -> {
                    lifecycleScope.launch {
                        try {
                            account.addReadingBook(novel)
                            Toast.makeText(activity, "已提交到红果书架", Toast.LENGTH_SHORT).show()
                            if (activity is BookshelfActivity) activity.refresh()
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            Toast.makeText(activity, "云书架未确认，请稍后重试", Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            }
        }
        val cache = (application as HongguoWatchApp).container.novelCache
        val cachedCount = cache.cachedCount(novel.id)
        val activeProg = cache.progress.value.takeIf { it.active && it.bookId == novel.id }
        val cacheLabel = when {
            activeProg != null -> getString(R.string.reader_offline_cache_stop, activeProg.doneCount, activeProg.totalCount)
            cachedCount > 0 -> getString(R.string.reader_offline_cache_count, cachedCount)
            else -> getString(R.string.reader_offline_cache)
        }
        option(cacheLabel) {
            showNovelOfflineCachePanel(
                novel = novel,
                startChapterId = recent.chapterId.takeIf { it.isNotBlank() },
            ) {
                if (activity is BookshelfActivity) activity.refresh()
            }
        }
        option(getString(R.string.novel_related_title)) { showRelatedBooks(novel) }
        if (recent.chapterName.isNotEmpty()) message("上次读到 " + recent.chapterName, 11f)
        if (novel.summary.isNotBlank()) message(novel.summary.take(1200))
        message(if (account.status.value.autoSyncEnabled) "书城、目录和正文均来自红果官方接口，并随红果账号同步阅读进度。"
            else "书城、目录和正文均来自红果官方接口。登录后可按账号权限阅读并同步进度。", 11f)
        show()
    }
}

/** 轻量相关推荐：网络只在用户点开时请求；最多 5 本，不加载大图。 */
internal fun WatchDisplayActivity.showRelatedBooks(novel: Novel) {
    val activity = this
    val wait = WatchPanel(activity, getString(R.string.novel_related_title)).apply {
        message(getString(R.string.novel_related_loading), 11f)
        show()
    }
    val load = lifecycleScope.launch {
        try {
            val related = withContext(Dispatchers.IO) {
                (application as HongguoWatchApp).container.repository.novelRelated(novel)
            }
            if (!wait.isShowing) return@launch
            wait.dismiss()
            val panel = WatchPanel(activity, related.title.ifBlank { getString(R.string.novel_related_title) })
            if (related.books.isEmpty()) {
                panel.message(getString(R.string.novel_related_empty), 11f)
            } else {
                panel.message(getString(R.string.novel_related_hint, novel.title), 11f)
                related.books.forEach { book ->
                    val meta = listOf(book.author, if (book.count > 0) "共 ${book.count} 章" else "")
                        .filter(String::isNotBlank).joinToString(" · ")
                    panel.option(if (meta.isBlank()) book.title else "${book.title} · $meta") {
                        showNovel(book)
                    }
                }
            }
            panel.show()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            if (wait.isShowing) wait.dismiss()
            Log.w("NovelRelated", "related failed: ${error.message}", error)
            Toast.makeText(activity, error.message ?: "相关推荐暂时不可用", Toast.LENGTH_SHORT).show()
        }
    }
    wait.setOnCancelListener { load.cancel() }
}

internal fun WatchDisplayActivity.showNovelOfflineCachePanel(
    novel: Novel,
    startChapterId: String? = null,
    onUpdated: () -> Unit = {},
) {
    val activity = this
    val container = (application as HongguoWatchApp).container
    val cache = container.novelCache
    val account = container.redfruitAccount
    val cachedCount = cache.cachedCount(novel.id)
    val active = cache.progress.value.takeIf { it.active && it.bookId == novel.id }

    fun startBatch(batchSize: Int, ids: Set<String>? = null, mobile: Boolean = false) {
        val app = application as HongguoWatchApp
        val shelf = NovelShelf(activity, account.readerOwner())
        val existing = shelf.entry(novel)
        if (existing.updated == 0L) shelf.save(existing.copy(updated = System.currentTimeMillis()))
        app.queueBook {
            val owner = account.readerOwner()
            val selected = ids ?: run {
                val dir = container.repository.novelDirectory(novel)
                val start = dir.chapters.indexOfFirst { it.id == startChapterId }.coerceAtLeast(0)
                val stored = cache.cachedChapterIds(novel.id)
                dir.chapters.asSequence().drop(start).filterNot { it.id in stored }
                    .take(batchSize).map { it.id }.toCollection(linkedSetOf())
            }
            com.hongguo.watch.data.cache.BookTask(
                novel.id, novel.title, owner,
                selected.mapIndexed { i, id -> com.hongguo.watch.data.model.AudiobookChapter(id, i + 1, "", novel.id) },
                cover = novel.cover, author = novel.author, mobile = mobile,
            )
        }
    }

    fun select(whole: Boolean) {
        activity.selectCacheChapters(whole, novel.title, startChapterId, load = {
            val directory = container.repository.novelDirectory(novel)
            val stored = cache.cachedChapterIds(novel.id)
            directory.chapters.map { CacheChapter(it.id, it.title, it.id in stored) }
        }) { ids, mobile -> startBatch(ids.size, ids, mobile) }
    }

    WatchPanel(this, getText(R.string.reader_offline_cache)).apply {
        if (cachedCount > 0) {
            message("本书已加密缓存 $cachedCount 章，断网可直接在本机阅读。", 11f)
        }
        option(getText(R.string.download_list_title)) { DownloadsActivity.open(activity) }
        if (active != null) {
            option(
                "暂停缓存 · ${active.doneCount}/${active.totalCount}",
                selected = true,
            ) {
                val batch = container.bookDownloads.tasks.value.firstOrNull {
                    it.id == container.bookDownloads.running.value && !it.audio && it.bookId == novel.id
                }?.id ?: return@option
                lifecycleScope.launch {
                    container.bookDownloads.change(setOf(batch), com.hongguo.watch.data.cache.DownloadStatus.PAUSED)
                    onUpdated()
                }
            }
        } else {
            option("选章缓存", selected = true) { select(false) }
            option("整本缓存") { select(true) }
            option(getText(R.string.reader_offline_cache_next_10)) { startBatch(10) }
            option(getText(R.string.reader_offline_cache_next_30)) { startBatch(30) }
            option(getText(R.string.reader_offline_cache_next_50)) { startBatch(50) }
        }
        if (cachedCount > 0) {
            option(getText(R.string.reader_offline_cache_clear)) {
                confirmWatchAction(
                    R.string.reader_offline_cache_clear,
                    "清除《${novel.title}》的 $cachedCount 章本机加密离线缓存？阅读进度与书签会保留。",
                    R.string.library_delete,
                ) {
                    lifecycleScope.launch {
                        container.bookDownloads.removeBook(novel.id, false)
                        withContext(Dispatchers.IO) { cache.removeBook(novel.id) }
                        Toast.makeText(activity, R.string.reader_offline_cache_cleared, Toast.LENGTH_SHORT).show()
                        onUpdated()
                    }
                }
            }
        }
        message(getText(R.string.reader_offline_cache_note), 11f)
        show()
    }
}
