// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.ui

import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.os.Bundle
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
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.withResumed
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.hongguo.watch.HongguoWatchApp
import com.hongguo.watch.R
import com.hongguo.watch.data.reader.InvalidBook
import com.hongguo.watch.data.reader.Novel
import com.hongguo.watch.data.reader.NovelList
import com.hongguo.watch.data.reader.NovelReadPlan
import com.hongguo.watch.databinding.ActivityNovelStoreBinding
import com.hongguo.watch.databinding.ItemNovelBinding
import com.hongguo.watch.databinding.ItemNovelPosterBinding
import com.hongguo.watch.upstream.UpstreamRoutes
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class NovelStoreActivity : WatchDisplayActivity() {
    private lateinit var binding: ActivityNovelStoreBinding
    private val container get() = (application as HongguoWatchApp).container
    private val repo get() = container.repository
    private val adapter = NovelRows()
    private var job: Job? = null
    private var query = ""
    private var page: NovelList? = null
    private var recommendations: NovelList? = null
    private var listMode = false
    private var columns = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityNovelStoreBinding.inflate(layoutInflater)
        setContentView(binding.root)
        if (WatchUi.isCompactWatch(this)) WatchUi.applyImmersive(this)
        WatchToolbarClock(this, binding.toolbarClock)
        WatchUi.fitBookToolbar(binding.storeTitle, binding.toolbarClock, binding.shelfButton)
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
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                container.settings.libraryLayoutList.collect { applyLayout(it) }
            }
        }
        lifecycleScope.launch {
            applyLayout(runCatching { container.settings.libraryLayoutListNow() }.getOrDefault(false))
            load(savedInstanceState?.getString("search").orEmpty())
        }
    }

    /** 书城与搜索结果共用全局列表 / 海报模式；海报按圆屏 2 列、矩形屏 3 列。 */
    private fun applyLayout(useList: Boolean) {
        val nextColumns = WatchPresentation.novelColumns(
            listMode = useList,
            round = WatchUi.useRoundLayout(this),
            widthDp = WatchUi.availableWidthDp(this),
        )
        if (useList == listMode && nextColumns == columns) return
        val oldManager = binding.books.layoutManager as? LinearLayoutManager
        val anchorPosition = oldManager?.findFirstVisibleItemPosition()?.takeIf { it >= 0 }
        val anchorTop = anchorPosition?.let {
            binding.books.findViewHolderForAdapterPosition(it)?.itemView?.top ?: 0
        } ?: 0
        listMode = useList
        columns = nextColumns
        adapter.listMode = useList
        binding.books.layoutManager = if (useList) {
            watchListLayout(binding.root)
        } else {
            watchPosterLayout(binding.root, nextColumns).apply {
                spanSizeLookup = object : GridLayoutManager.SpanSizeLookup() {
                    override fun getSpanSize(position: Int): Int = adapter.spanSizeFor(position, nextColumns)
                }
            }
        }
        binding.books.recycledViewPool.clear()
        adapter.notifyDataSetChanged()
        if (anchorPosition != null && adapter.itemCount > 0) {
            val target = anchorPosition.coerceIn(0, adapter.itemCount - 1)
            binding.books.post {
                (binding.books.layoutManager as? LinearLayoutManager)
                    ?.scrollToPositionWithOffset(target, anchorTop)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        // 显示尺寸/屏幕形态参数可能在设置里变化；重算列数，保留当前列表模式。
        if (columns != 0) applyLayout(listMode)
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
        var listMode: Boolean = false
        override fun getItemCount() = rows.size + if (page?.more == true) 1 else 0
        override fun getItemViewType(position: Int) = when {
            position >= rows.size -> 2
            listMode -> 0
            else -> 1
        }

        /** 海报模式仅普通书占 1 列，触底提示跨整行。 */
        fun spanSizeFor(position: Int, spanCount: Int): Int =
            if (position >= rows.size) spanCount else 1

        override fun onCreateViewHolder(parent: ViewGroup, type: Int): RecyclerView.ViewHolder {
            val inflater = LayoutInflater.from(parent.context)
            return when (type) {
                0 -> BookRow(ItemNovelBinding.inflate(inflater, parent, false))
                1 -> PosterRow(ItemNovelPosterBinding.inflate(inflater, parent, false))
                else -> object : RecyclerView.ViewHolder(TextView(parent.context).apply {
                    layoutParams = RecyclerView.LayoutParams(-1, WatchUi.dp(context, 35f))
                    gravity = Gravity.CENTER
                    textSize = 12f
                    setTextColor(ContextCompat.getColor(context, R.color.watch_rose))
                    setBackgroundResource(R.drawable.bg_watch_quiet)
                }) {}
            }
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            if (holder !is BookRow && holder !is PosterRow) {
                (holder.itemView as TextView).setText(if (query.isBlank()) R.string.reader_refresh else R.string.reader_load_more)
                holder.itemView.setOnClickListener { if (job?.isActive != true) load(query, true) }
                return
            }
            val item = rows[position]
            when (holder) {
                is BookRow -> with(holder.ui) {
                    title.text = item.title
                    author.text = listOf(if (item.count > 0) "共 " + item.count + " 章" else "", item.author)
                        .filter(String::isNotBlank).joinToString(" · ")
                    cover.loadCoverFast(item.cover, 110, 148, 5f,
                        R.drawable.bg_reader_cover, R.drawable.bg_reader_cover, bookCover = true)
                    root.setOnClickListener { showNovel(item) }
                }
                is PosterRow -> with(holder.ui) {
                    posterTitle.text = item.title
                    posterMeta.text = listOf(
                        item.author,
                        if (item.count > 0) "共 ${item.count} 章" else "",
                    ).filter(String::isNotBlank).joinToString(" · ")
                    posterCover.loadCoverFast(
                        item.cover,
                        width = 180,
                        height = 240,
                        radiusDp = 6f,
                        placeholderRes = R.drawable.bg_reader_cover,
                        errorRes = R.drawable.bg_reader_cover,
                        bookCover = true,
                    )
                    root.setOnClickListener { showNovel(item) }
                }
            }
        }
    }
    private class BookRow(val ui: ItemNovelBinding) : RecyclerView.ViewHolder(ui.root)
    private class PosterRow(val ui: ItemNovelPosterBinding) : RecyclerView.ViewHolder(ui.root) {
        init { ui.fitRoundPoster() }
    }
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
                            val cached = withContext(Dispatchers.IO) { container.novelCache.readDirectory(novel.id) }
                            val dir = NovelReadPlan.directory(
                                !activity.isNetworkOffline(), cached, null, false,
                            ) { container.repository.novelDirectory(novel) }
                            if (!wait.isShowing) return@launch
                            val cachedIds = withContext(Dispatchers.IO) {
                                container.novelCache.chapterIdsForDisplay(novel.id)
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
        novelCacheOption(activity, novel.id) {
            showNovelOfflineCachePanel(
                novel = novel,
                startChapterId = recent.chapterId.takeIf { it.isNotBlank() },
            ) {
                if (activity is BookshelfActivity) activity.refresh()
            }
        }
        if (UpstreamRoutes.isEnabled("novel.related")) {
            option(getString(R.string.novel_related_title)) { showRelatedBooks(novel) }
        }
        if (UpstreamRoutes.isEnabled("novel.comments")) {
            option(getString(R.string.novel_comments_book_entry)) { showNovelComments(novel) }
        }
        if (recent.chapterName.isNotEmpty()) message("上次读到 " + recent.chapterName, 11f)
        if (novel.summary.isNotBlank()) message(novel.summary.take(1200))
        message(if (account.status.value.autoSyncEnabled) "书城、目录和正文均来自红果官方接口，并随红果账号同步阅读进度。"
            else "书城、目录和正文均来自红果官方接口。登录后可按账号权限阅读并同步进度。", 11f)
        show()
    }
}

/** 相关推荐独立页：跟随列表 / 海报（圆屏 2 列、矩形 3 列）模式。 */
internal fun WatchDisplayActivity.showRelatedBooks(novel: Novel) {
    if (!UpstreamRoutes.isEnabled("novel.related")) return
    startActivity(
        Intent(this, NovelRelatedActivity::class.java)
            .putExtra(NovelRelatedActivity.EXTRA_NOVEL, novel.json()),
    )
}

/**
 * 只读官方书评/章评摘要：最多各 3 条，不发布、不点赞，游客也可用。
 * 官方 UGC 暂时不可用时只显示空/失败提示，不弹登录。
 */
internal fun WatchDisplayActivity.showNovelComments(
    novel: Novel,
    chapterId: String? = null,
    chapterTitle: String? = null,
) {
    if (!UpstreamRoutes.isEnabled("novel.comments")) return
    val activity = this
    val repo = (application as HongguoWatchApp).container.repository
    val title = activity.getString(R.string.novel_comments_title)
    val wait = WatchPanel(activity, title).apply {
        message(activity.getString(R.string.novel_comments_loading), 11f)
        show()
    }
    val load = lifecycleScope.launch {
        val book = try {
            repo.novelBookComments(novel, 3)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }
        val chapter = if (!chapterId.isNullOrBlank() && Novel.ID.matches(chapterId)) {
            try {
                repo.novelChapterComments(novel, chapterId, 3)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                null
            }
        } else {
            null
        }
        if (!wait.isShowing) return@launch
        wait.dismiss()
        if (book == null && chapter == null) {
            WatchPanel(activity, title).apply {
                message(activity.getString(R.string.novel_comments_all_failed), 11f)
                show()
            }
            return@launch
        }
        val panel = WatchPanel(activity, title)
        if (book == null) {
            panel.message(activity.getString(R.string.novel_comments_book_failed), 11f)
        } else {
            panel.message(
                activity.getString(R.string.novel_comments_book_section, book.totalCount.toInt()),
                12f,
            )
            if (book.comments.isEmpty()) {
                panel.message(activity.getString(R.string.novel_comments_book_empty), 11f)
            } else {
                book.comments.forEach { item ->
                    panel.message(
                        activity.getString(
                            R.string.novel_comments_line,
                            item.text,
                            item.userName,
                            item.diggCount,
                            item.replyCount,
                        ),
                        11f,
                    )
                }
            }
        }
        if (!chapterId.isNullOrBlank()) {
            if (chapter == null) {
                panel.message(activity.getString(R.string.novel_comments_chapter_failed), 11f)
            } else {
                val chapterName = chapterTitle?.trim().orEmpty()
                panel.message(
                    if (chapterName.isNotEmpty()) {
                        activity.getString(
                            R.string.novel_comments_chapter_section,
                            chapterName,
                            chapter.totalCount.toInt(),
                        )
                    } else {
                        activity.getString(
                            R.string.novel_comments_chapter_section_plain,
                            chapter.totalCount.toInt(),
                        )
                    },
                    12f,
                )
                if (chapter.comments.isEmpty()) {
                    panel.message(activity.getString(R.string.novel_comments_chapter_empty), 11f)
                } else {
                    chapter.comments.forEach { item ->
                        panel.message(
                            activity.getString(
                                R.string.novel_comments_line,
                                item.text,
                                item.userName,
                                item.diggCount,
                                item.replyCount,
                            ),
                            11f,
                        )
                    }
                }
            }
        }
        panel.show()
    }
    wait.setOnCancelListener { load.cancel() }
}

internal fun WatchDisplayActivity.novelCacheLabel(bookId: String, knownCount: Int? = null): String {
    val container = (application as HongguoWatchApp).container
    container.bookDownloads.activeNovel(container.redfruitAccount.readerOwner(), bookId)?.let {
        return getString(R.string.reader_offline_cache_stop, it.done, it.chapters.size)
    }
    val count = knownCount ?: container.novelCache.knownCount(bookId) ?: 0
    return if (count > 0) getString(R.string.reader_offline_cache_count, count)
    else getString(R.string.reader_offline_cache)
}

/** Draw the button immediately on a cold start, and fill in the count without blocking a tap. */
internal fun WatchPanel.novelCacheOption(activity: WatchDisplayActivity, bookId: String, onClick: () -> Unit) {
    val container = (activity.application as HongguoWatchApp).container
    val cache = container.novelCache
    val owner = container.redfruitAccount.readerOwner()
    val button = optionView(activity.novelCacheLabel(bookId), onClick = onClick)
    if (cache.knownCount(bookId) != null) return
    activity.lifecycleScope.launch {
        val count = withContext(Dispatchers.IO) { cache.indexedCount(bookId) }
        if (isShowing && owner == container.redfruitAccount.readerOwner()) {
            button.text = activity.novelCacheLabel(bookId, cache.knownCount(bookId) ?: count)
        }
    }
}

internal fun WatchDisplayActivity.showNovelOfflineCachePanel(
    novel: Novel,
    startChapterId: String? = null,
    selectOnly: Boolean = false,
    countHint: Int? = null,
    onUpdated: () -> Unit = {},
) {
    val activity = this
    val container = (application as HongguoWatchApp).container
    val cache = container.novelCache
    val account = container.redfruitAccount
    val owner = account.readerOwner()

    fun startBatch(batchSize: Int, ids: Set<String>? = null, mobile: Boolean = false) {
        if (owner != account.readerOwner()) {
            Toast.makeText(activity, "账号已切换，请重新选章", Toast.LENGTH_SHORT).show()
            return
        }
        val app = application as HongguoWatchApp
        val shelf = NovelShelf(activity, owner)
        val existing = shelf.entry(novel)
        if (existing.updated == 0L) shelf.save(existing.copy(updated = System.currentTimeMillis()))
        app.queueBook {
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

    fun select(whole: Boolean, refresh: Boolean = false) {
        activity.selectCacheChapters(whole, novel.title, startChapterId, load = {
            val stored = cache.chapterIdsForDisplay(novel.id)
            val snapshot = if (whole || selectOnly || refresh || stored.isEmpty()) null else {
                NovelReadPlan.selectionSnapshot(novel, cache.readDirectory(novel.id), startChapterId, stored)
            }
            val directory = snapshot ?: container.repository.novelDirectory(novel, refresh = refresh)
            directory.chapters.map { CacheChapter(it.id, it.title, it.id in stored) }
        }) { ids, mobile -> startBatch(ids.size, ids, mobile) }
    }

    if (selectOnly) {
        select(false)
        return
    }
    fun showOptions(cachedCount: Int) = WatchPanel(activity, getText(R.string.reader_offline_cache)).apply {
        val active = container.bookDownloads.activeNovel(owner, novel.id)
        if (cachedCount > 0) {
            message("本书已加密缓存 $cachedCount 章，断网可直接在本机阅读。", 11f)
        }
        option(getText(R.string.download_list_title)) { DownloadsActivity.open(activity) }
        if (active != null) {
            option(
                "暂停缓存 · ${active.done}/${active.chapters.size}",
                selected = true,
            ) {
                if (container.bookDownloads.running.value != active.id) return@option
                lifecycleScope.launch {
                    container.bookDownloads.change(setOf(active.id), com.hongguo.watch.data.cache.DownloadStatus.PAUSED)
                    onUpdated()
                }
            }
        } else {
            option("选章缓存", selected = true) { select(false) }
            option("整本缓存") { select(true) }
            option(getText(R.string.reader_offline_cache_next_10)) { startBatch(10) }
            option(getText(R.string.reader_offline_cache_next_30)) { startBatch(30) }
            option(getText(R.string.reader_offline_cache_next_50)) { startBatch(50) }
            if (cachedCount > 0) option("刷新目录再选章") { select(whole = false, refresh = true) }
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
    val known = cache.knownCount(novel.id) ?: countHint
    if (known != null) {
        showOptions(known)
    } else {
        lifecycleScope.launch {
            val count = withContext(Dispatchers.IO) { cache.indexedCount(novel.id) }
            lifecycle.withResumed {
                if (!isFinishing && owner == account.readerOwner()) showOptions(count)
            }
        }
    }
}
