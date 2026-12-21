// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.ui

import android.content.ActivityNotFoundException
import android.content.Intent
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.view.LayoutInflater
import android.view.ViewGroup
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.isVisible
import androidx.core.view.updateLayoutParams
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.RecyclerView
import com.hongguo.watch.HongguoWatchApp
import com.hongguo.watch.R
import com.hongguo.watch.data.reader.ImportResult
import com.hongguo.watch.data.reader.InvalidBook
import com.hongguo.watch.data.reader.ShelfSummary
import com.hongguo.watch.databinding.ActivityBookshelfBinding
import com.hongguo.watch.databinding.ItemShelfBookBinding
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

class BookshelfActivity : WatchDisplayActivity() {
    private val books get() = (application as HongguoWatchApp).container.books
    private val novelCache get() = (application as HongguoWatchApp).container.novelCache
    private val prefs by lazy { ReadingPrefs(this) }
    private val account get() = (application as HongguoWatchApp).container.redfruitAccount
    private val online get() = NovelShelf(this, account.readerOwner())
    private lateinit var binding: ActivityBookshelfBinding
    private lateinit var rowSwipe: SwipeRevealTouchListener
    private val adapter = ShelfAdapter()
    private var transfer: WatchPanel? = null
    private var work: Job? = null
    private var syncing: Job? = null
    private var editMode = false
    private val selectedKeys = linkedSetOf<String>()

    private val picker = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val uri = result.data?.data
        if (result.resultCode == RESULT_OK && uri != null) importBook(uri)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityBookshelfBinding.inflate(layoutInflater)
        setContentView(binding.root)
        if (WatchUi.isCompactWatch(this)) WatchUi.applyImmersive(this)
        WatchToolbarClock(this, binding.toolbarClock)
        applyShelfChrome()
        binding.shelfList.layoutManager = watchListLayout(binding.root)
        binding.shelfList.enableRectangularMotion()
        binding.shelfList.itemAnimator = null
        binding.shelfList.adapter = adapter
        rowSwipe = SwipeRevealTouchListener(binding.shelfList)
        binding.shelfList.addOnItemTouchListener(rowSwipe)

        binding.backButton.setOnClickListener { onBackPressedDispatcher.onBackPressed() }
        binding.cloudStatus.setOnClickListener { if (syncing?.isActive != true && !editMode) refresh() }
        binding.manageButton.setOnClickListener { enterEditMode() }
        binding.selectAllButton.setOnClickListener { toggleSelectAll() }
        binding.editDoneButton.setOnClickListener { exitEditMode() }
        binding.deleteSelectedButton.setOnClickListener { confirmBatchDelete() }
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (editMode) exitEditMode() else finish()
            }
        })

        binding.storeButton.setOnClickListener {
            if (intent.getBooleanExtra("fromStore", false)) finish()
            else startActivity(Intent(this, NovelStoreActivity::class.java).putExtra("fromShelf", true))
        }
        binding.addButton.setOnClickListener {
            WatchPanel(this, "导入电子书").apply {
                option(getText(R.string.reader_phone)) { phone() }
                option(getText(R.string.reader_local)) { local() }
                option(getText(R.string.reader_try)) { importBook(null) }
                message("支持 24 MB 内的 TXT 和未加密文字版 EPUB。书籍只保存在本机，卸载前请保留原文件。", 11f)
                show()
            }
        }
        WatchUi.fitButtonLabel(binding.fromPhone)
        WatchUi.fitButtonLabel(binding.fromWatch)
        binding.fromPhone.setOnClickListener { phone() }
        binding.fromWatch.setOnClickListener { local() }
        binding.tryBook.setOnClickListener { importBook(null) }
        if (savedInstanceState == null) intent.data?.let { importBook(it) }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                var first = true
                novelCache.revision.collect {
                    if (first) {
                        first = false
                    } else if (!editMode && work?.isActive != true) {
                        refresh()
                    }
                }
            }
        }
    }

    private fun applyShelfChrome() {
        val editing = editMode && binding.shelfEditFooter.isVisible
        WatchUi.applySafePadding(
            binding.root,
            topChrome = binding.shelfTopChrome,
            bottomChrome = if (editing) binding.shelfEditFooter else null,
            pillHeight = if (editing) binding.deleteSelectedButton.minimumHeight else 0,
            scrollBodies = if (editing) emptyList() else listOf(binding.shelfList, binding.intro),
        )
    }

    private fun local() {
        for (action in listOf(Intent.ACTION_OPEN_DOCUMENT, Intent.ACTION_GET_CONTENT)) {
            try {
                val pick = Intent(action).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*")
                    .putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("text/plain", "application/epub+zip", "application/octet-stream"))
                val handler = pick.resolveActivity(packageManager)
                if (handler?.packageName == "com.google.android.wearable.frameworkpackagestubs" ||
                    handler?.className?.contains("PhotoPicker") == true
                ) continue
                picker.launch(pick)
                return
            } catch (_: ActivityNotFoundException) {
                // Some watch ROMs provide only a third-party file chooser.
            } catch (_: SecurityException) {
                // The watch may restrict access to DocumentsUI.
            }
        }
        WatchPanel(this, "导入方式").apply {
            message("系统没有可用的文件选择器。可在文件管理器里打开或分享电子书到红果书架，也可以连同一 Wi-Fi 扫码传书。")
            confirm(getText(R.string.reader_phone)) { phone() }
            show()
        }
    }

    private fun phone() {
        if (transfer?.isShowing == true) return
        transfer = showTransfer(books, ::imported)
    }

    private fun importBook(uri: Uri?) {
        work?.cancel()
        exitEditMode(notify = false)
        busy("正在整理章节…")
        work = lifecycleScope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    if (uri == null) {
                        resources.openRawResource(R.raw.reader_sample).use {
                            books.import("有星星的那一站.txt", it) { ensureActive() }
                        }
                    } else {
                        val label = runCatching {
                            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                                ?.use { if (it.moveToFirst()) it.getString(0) else null }
                        }.getOrNull().orEmpty()
                        val stream = contentResolver.openInputStream(uri) ?: throw InvalidBook("文件无法读取")
                        stream.use { books.import(label, it) { ensureActive() } }
                    }
                }
                imported(result)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val reason = if (e is InvalidBook) e.message else null
                refresh()
                WatchPanel(this@BookshelfActivity, "导入未完成").apply {
                    message(reason ?: "未能读取文件，请检查格式、文件权限和手表剩余空间。")
                    confirm("知道了") {}
                    show()
                }
            }
        }
    }

    private fun imported(result: ImportResult) {
        if (result.duplicate) Toast.makeText(this, "书架中已有这本书，已保留进度", Toast.LENGTH_SHORT).show()
        binding.addButton.isEnabled = true
        open(result.book.id)
    }

    private fun open(id: String) {
        startActivity(Intent(this, BookReaderActivity::class.java).putExtra(BookReaderActivity.ID, id))
    }

    override fun onResume() {
        super.onResume()
        if (work?.isActive != true) refresh()
    }

    override fun onStop() {
        syncing?.cancel()
        transfer?.dismiss()
        transfer = null
        super.onStop()
    }

    private fun busy(text: String) {
        syncing?.cancel()
        rowSwipe.closeOpenRow(animate = false)
        binding.shelfSubBar.isVisible = false
        binding.cloudStatus.isVisible = false
        binding.manageButton.isVisible = false
        binding.addButton.isEnabled = false
        binding.shelfList.isVisible = false
        binding.intro.isVisible = false
        binding.shelfStatus.isVisible = true
        binding.shelfStatus.text = text
    }

    private data class ShelfBook(
        val key: String,
        val updated: Long,
        val local: ShelfSummary? = null,
        val remote: NovelShelf.Entry? = null,
        val cloud: Boolean = false,
        val removable: Boolean = true,
        val cachedChapters: Int = 0,
    )

    internal fun refresh() {
        syncing?.cancel()
        rowSwipe.closeOpenRow(animate = false)
        work = lifecycleScope.launch {
            account.awaitRestored()
            val owner = account.readerOwner()
            val personal = online
            val items = withContext(Dispatchers.IO) {
                (books.list().map { ShelfBook("local:" + it.id, prefs.lastRead(it.id), local = it, removable = true) } +
                    personal.list().map {
                        ShelfBook(
                            key = "net:" + it.book.id,
                            updated = it.updated,
                            remote = it,
                            removable = true,
                            cachedChapters = novelCache.cachedCount(it.book.id),
                        )
                    })
                    .sortedWith(compareByDescending<ShelfBook> { it.remote?.pinned == true }.thenByDescending { it.updated })
            }
            if (account.readerOwner() != owner) return@launch
            showItems(items)
            binding.cloudStatus.isVisible = owner != "guest"
            updateSubBarVisibility()
            if (owner != "guest") syncCloud(owner, items)
        }
    }

    private fun showItems(items: List<ShelfBook>, preserveScroll: Boolean = false) {
        val anchor = if (preserveScroll) {
            (binding.shelfList.layoutManager as? androidx.recyclerview.widget.LinearLayoutManager)
                ?.findFirstVisibleItemPosition() ?: 0
        } else 0
        binding.shelfStatus.isVisible = false
        binding.addButton.isEnabled = true
        binding.intro.isVisible = items.isEmpty()
        binding.shelfList.isVisible = items.isNotEmpty()
        adapter.rows = items
        val validRemovable = items.filter { it.removable }.mapTo(HashSet()) { it.key }
        selectedKeys.retainAll(validRemovable)
        if (editMode && validRemovable.isEmpty()) {
            exitEditMode(notify = false)
        }
        adapter.notifyDataSetChanged()
        if (anchor > 0 && anchor < items.size) {
            binding.shelfList.scrollToPosition(anchor)
        } else if (!preserveScroll) {
            binding.shelfList.scrollToPosition(0)
        }
        updateEditChrome()
        updateSubBarVisibility()
    }

    private fun updateSubBarVisibility() {
        val hasRemovable = adapter.rows.any { it.removable }
        val showCloud = binding.cloudStatus.isVisible && !editMode
        val showManage = hasRemovable && !editMode && binding.shelfList.isVisible
        binding.manageButton.isVisible = showManage
        binding.manageButton.updateLayoutParams<ViewGroup.MarginLayoutParams> {
            marginStart = if (showCloud) WatchUi.dp(this@BookshelfActivity, 8f) else 0
        }
        binding.shelfSubBar.isVisible = !editMode && (showCloud || showManage)
    }

    private fun enterEditMode(preselectKey: String? = null) {
        val removable = adapter.rows.filter { it.removable }
        if (removable.isEmpty()) {
            Toast.makeText(this, R.string.reader_cloud_only_hint, Toast.LENGTH_SHORT).show()
            return
        }
        rowSwipe.closeOpenRow(animate = false)
        editMode = true
        selectedKeys.clear()
        if (preselectKey != null && removable.any { it.key == preselectKey }) {
            selectedKeys += preselectKey
        }
        updateEditChrome()
        adapter.notifyDataSetChanged()
    }

    private fun exitEditMode(notify: Boolean = true) {
        if (!editMode) return
        editMode = false
        selectedKeys.clear()
        updateEditChrome()
        if (notify) adapter.notifyDataSetChanged()
    }

    private fun updateEditChrome() {
        binding.shelfBar.isVisible = !editMode
        binding.shelfEditBar.isVisible = editMode
        binding.shelfEditFooter.isVisible = editMode
        if (editMode) {
            val removableKeys = adapter.rows.filter { it.removable }.map { it.key }
            val count = selectedKeys.size
            val allSelected = removableKeys.isNotEmpty() && selectedKeys.containsAll(removableKeys)
            binding.selectAllButton.setText(
                if (allSelected) R.string.library_deselect_all else R.string.library_select_all,
            )
            binding.selectedCount.text = getString(R.string.reader_selected_count, count)
            binding.deleteSelectedButton.text = getString(R.string.reader_batch_delete, count)
            binding.deleteSelectedButton.isEnabled = count > 0
            binding.deleteSelectedButton.alpha = if (count > 0) 1f else 0.4f
        }
        updateSubBarVisibility()
        applyShelfChrome()
    }

    private fun toggleSelectAll() {
        if (!editMode) return
        val removableKeys = adapter.rows.filter { it.removable }.map { it.key }
        if (removableKeys.isNotEmpty() && selectedKeys.containsAll(removableKeys)) {
            selectedKeys.clear()
        } else {
            selectedKeys.clear()
            selectedKeys.addAll(removableKeys)
        }
        updateEditChrome()
        adapter.notifyDataSetChanged()
    }

    private fun toggleSelection(entry: ShelfBook) {
        if (!editMode) return
        if (!entry.removable) {
            Toast.makeText(this, R.string.reader_cloud_only_hint, Toast.LENGTH_SHORT).show()
            return
        }
        if (!selectedKeys.remove(entry.key)) {
            selectedKeys += entry.key
        }
        updateEditChrome()
        adapter.notifyDataSetChanged()
    }

    private fun confirmBatchDelete() {
        val targets = adapter.rows.filter { it.removable && it.key in selectedKeys }
        if (targets.isEmpty()) return
        confirmWatchAction(
            R.string.reader_remove,
            getString(R.string.reader_batch_delete_confirm, targets.size),
            R.string.reader_remove,
        ) {
            val snapshot = targets.toList()
            exitEditMode(notify = false)
            busy("正在移除…")
            work = lifecycleScope.launch {
                val personal = online
                val removedCount = withContext(Dispatchers.IO) {
                    var count = 0
                    for (item in snapshot) {
                        if (item.local != null) {
                            if (books.remove(item.local.id)) {
                                prefs.clear(item.local.id)
                                count++
                            }
                        } else if (item.remote != null) {
                            personal.remove(item.remote.book)
                            (application as HongguoWatchApp).container.bookDownloads.removeBook(item.remote.book.id, false)
                            novelCache.removeBook(item.remote.book.id)
                            count++
                        }
                    }
                    count
                }
                Toast.makeText(
                    this@BookshelfActivity,
                    getString(R.string.reader_removed_count, removedCount),
                    Toast.LENGTH_SHORT,
                ).show()
                refresh()
            }
        }
    }

    private fun confirmRemoveSingle(entry: ShelfBook) {
        if (entry.local != null) {
            val book = entry.local
            confirmWatchAction(
                R.string.reader_remove,
                "将移除《" + book.title + "》的本机副本、书签和进度。原文件会保留。",
                R.string.reader_remove,
            ) {
                busy("正在移除…")
                work = lifecycleScope.launch {
                    val done = withContext(Dispatchers.IO) { books.remove(book.id) }
                    if (done) prefs.clear(book.id)
                    else Toast.makeText(this@BookshelfActivity, "未能移除，请重试", Toast.LENGTH_SHORT).show()
                    refresh()
                }
            }
        } else if (entry.remote != null && entry.removable) {
            val remote = entry.remote
            confirmWatchAction(
                R.string.reader_remove,
                "将清除《" + remote.book.title + "》的本机进度、书签及离线缓存，红果云端记录会保留。",
                R.string.reader_remove,
            ) {
                lifecycleScope.launch {
                    withContext(Dispatchers.IO) {
                        online.remove(remote.book)
                        (application as HongguoWatchApp).container.bookDownloads.removeBook(remote.book.id, false)
                        novelCache.removeBook(remote.book.id)
                    }
                    refresh()
                }
            }
        }
    }

    private fun syncCloud(owner: String, items: List<ShelfBook>) {
        binding.cloudStatus.text = "正在读取红果书架…"
        syncing = lifecycleScope.launch {
            val history = async { optionalCloud { account.readingProgress() } }
            val shelf = async { optionalCloud { account.readingShelf() } }
            val cursors = history.await()
            val titles = shelf.await()
            if (owner != account.readerOwner()) return@launch
            val newest = cursors.orEmpty().associateBy { it.book.id }
            val combined = items.mapNotNull { it.remote?.let { r -> r.book.id to it } }.toMap().toMutableMap()
            val personal = online
            for (book in (titles.orEmpty() + cursors.orEmpty().map { it.book }).distinctBy { it.id }) {
                val local = combined[book.id]?.remote
                val cursor = newest[book.id]
                val hasLocalRecord = personal.entry(book).updated != 0L
                val cachedCount = withContext(Dispatchers.IO) { novelCache.cachedCount(book.id) }
                val r = if (local != null && local.updated >= (cursor?.timestamp ?: 0L)) local
                else NovelShelf.Entry(
                    local?.book ?: cursor?.book ?: book,
                    cursor?.itemId.orEmpty(),
                    cursor?.chapterTitle.orEmpty(),
                    0,
                    cursor?.timestamp ?: 0,
                    local?.pinned == true,
                )
                combined[book.id] = ShelfBook(
                    key = "net:" + r.book.id,
                    updated = r.updated,
                    remote = r,
                    cloud = true,
                    removable = hasLocalRecord || cachedCount > 0,
                    cachedChapters = cachedCount,
                )
            }
            val sorted = (items.filter { it.local != null } + combined.values)
                .sortedWith(compareByDescending<ShelfBook> { it.remote?.pinned == true }.thenByDescending { it.updated })
            showItems(sorted, preserveScroll = true)
            binding.cloudStatus.text = when {
                cursors == null && titles == null -> "红果书架未加载 · 点此重试"
                cursors == null -> "云书架 ${titles?.size} 本 · 进度重试"
                titles == null -> "进度 ${cursors.size} 本 · 书架重试"
                else -> "云书架 ${titles.size} 本 · 进度 ${cursors.size} 本"
            }
            updateSubBarVisibility()
        }
    }

    private suspend fun <T> optionalCloud(load: suspend () -> T): T? {
        return try {
            withTimeoutOrNull(12_000L) { load() }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            null
        }
    }

    private fun options(entry: ShelfBook) {
        val book = entry.local ?: return
        WatchPanel(this, book.title).apply {
            message(
                listOf(book.author, book.format, "共 " + book.count + " 节")
                    .filter(String::isNotBlank)
                    .joinToString(" · "),
            )
            option("继续阅读", true) { open(book.id) }
            option(getText(R.string.reader_remove)) { confirmRemoveSingle(entry) }
            if (adapter.rows.count { it.removable } > 1) {
                option(getText(R.string.reader_manage)) { enterEditMode(preselectKey = entry.key) }
            }
            show()
        }
    }

    private class Row(val views: ItemShelfBookBinding) : RecyclerView.ViewHolder(views.root)

    private fun options(entry: ShelfBook, remote: NovelShelf.Entry) {
        WatchPanel(this, remote.book.title).apply {
            option("详情和目录") { showNovel(remote.book) }
            option(getText(R.string.reader_listen_book)) {
                AudiobookDetailActivity.openFromNovel(
                    this@BookshelfActivity,
                    remote.book,
                    startChapterId = remote.chapterId.takeIf { it.isNotBlank() },
                )
            }
            val cacheLabel = if (entry.cachedChapters > 0) {
                getString(R.string.reader_offline_cache_count, entry.cachedChapters)
            } else {
                getString(R.string.reader_offline_cache)
            }
            option(cacheLabel) {
                showNovelOfflineCachePanel(
                    novel = remote.book,
                    startChapterId = remote.chapterId.takeIf { it.isNotBlank() },
                ) {
                    refresh()
                }
            }
            option(if (remote.pinned) "取消置顶" else "置顶书籍") {
                val local = online.entry(remote.book)
                online.save(
                    local.copy(
                        pinned = !remote.pinned,
                        updated = local.updated.takeIf { it > 0L } ?: System.currentTimeMillis(),
                    ),
                )
                refresh()
            }
            if (entry.removable) {
                option("清除本机记录") { confirmRemoveSingle(entry) }
            }
            if (adapter.rows.count { it.removable } > 1) {
                option(getText(R.string.reader_manage)) {
                    enterEditMode(preselectKey = entry.key.takeIf { entry.removable })
                }
            }
            show()
        }
    }

    private inner class ShelfAdapter : RecyclerView.Adapter<Row>() {
        var rows = emptyList<ShelfBook>()
        private val coverColors = intArrayOf(0xff8b3d56.toInt(), 0xff53618f.toInt(), 0xff26675f.toInt(), 0xff855533.toInt())
        override fun getItemCount() = rows.size
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
            Row(ItemShelfBookBinding.inflate(LayoutInflater.from(parent.context), parent, false))

        override fun onBindViewHolder(holder: Row, position: Int) = with(holder.views) {
            val entry = rows[position]
            val selected = editMode && entry.key in selectedKeys
            selectionCheck.isVisible = editMode && entry.removable
            selectionCheck.isSelected = selected
            actions.isVisible = !editMode
            rowContent.alpha = if (editMode && !entry.removable) 0.45f else 1f
            root.bindSwipeAction(
                label = R.string.reader_remove,
                onDelete = if (!editMode && entry.removable) ({ confirmRemoveSingle(entry) }) else null,
                pillText = R.string.library_delete,
                itemKey = entry.key,
            )

            entry.remote?.let { item ->
                title.text = item.book.title
                val hasOffline = entry.cachedChapters > 0
                format.text = when {
                    item.pinned -> "置顶"
                    hasOffline -> "离线"
                    entry.cloud -> "云端"
                    else -> "在线"
                }
                format.background = GradientDrawable().apply {
                    cornerRadius = WatchUi.dp(root.context, 4f).toFloat()
                    setColor(
                        when {
                            item.pinned -> 0xff9a3952.toInt()
                            hasOffline -> 0xff1f6f5b.toInt()
                            else -> 0xff316569.toInt()
                        },
                    )
                }
                val baseSummary = item.chapterName.ifBlank { "在线阅读 · 尚未阅读" }
                summary.text = if (hasOffline) "已存${entry.cachedChapters}章 · $baseSummary" else baseSummary
                progress.isVisible = false
                actions.setOnClickListener {
                    if (root.dismissAction()) return@setOnClickListener
                    options(entry, item)
                }
                rowContent.setOnClickListener {
                    if (editMode) {
                        toggleSelection(entry)
                    } else if (!root.dismissAction()) {
                        openNovel(item.book)
                    }
                }
                rowContent.setOnLongClickListener {
                    root.dismissAction()
                    if (!editMode && entry.removable) {
                        enterEditMode(preselectKey = entry.key)
                    } else {
                        options(entry, item)
                    }
                    true
                }
                return@with
            }

            val book = requireNotNull(entry.local)
            title.text = book.title
            format.text = book.format
            format.background = GradientDrawable().apply {
                cornerRadius = WatchUi.dp(root.context, 4f).toFloat()
                setColor(coverColors[book.id.first().code % coverColors.size])
            }
            val percent = prefs.percent(book.id)
            val location = prefs.chapterTitle(book.id)
            val fresh = prefs.lastRead(book.id) == 0L
            summary.text = if (fresh) book.author.ifBlank { "尚未阅读" } else "$percent% · $location"
            progress.isVisible = !fresh
            progress.progress = percent
            actions.setOnClickListener {
                if (root.dismissAction()) return@setOnClickListener
                options(entry)
            }
            rowContent.setOnClickListener {
                if (editMode) {
                    toggleSelection(entry)
                } else if (!root.dismissAction()) {
                    open(book.id)
                }
            }
            rowContent.setOnLongClickListener {
                root.dismissAction()
                if (!editMode) {
                    enterEditMode(preselectKey = entry.key)
                } else {
                    options(entry)
                }
                true
            }
        }
    }
}
