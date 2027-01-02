// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.ui

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.drawable.GradientDrawable
import android.net.ConnectivityManager
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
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
import com.hongguo.watch.data.ContentFetch
import com.hongguo.watch.player.PlayerDiagLog
import com.hongguo.watch.data.ReadingStatsStore
import com.hongguo.watch.data.cache.DownloadNetwork
import com.hongguo.watch.data.reader.ImportResult
import com.hongguo.watch.data.reader.InvalidBook
import com.hongguo.watch.data.reader.ShelfSummary
import com.hongguo.watch.data.redfruit.NovelHistory
import com.hongguo.watch.data.redfruit.NovelRecordKind
import com.hongguo.watch.data.redfruit.RemovalIssue
import com.hongguo.watch.data.redfruit.SyncIssue
import com.hongguo.watch.data.reader.NovelOfflineCache
import com.hongguo.watch.data.reader.Novel
import com.hongguo.watch.data.reader.novelCoverBitmap
import com.hongguo.watch.databinding.ActivityBookshelfBinding
import com.hongguo.watch.databinding.ItemShelfBookBinding
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

class BookshelfActivity : WatchDisplayActivity() {
    private val books get() = (application as HongguoWatchApp).container.books
    private val novelCache get() = (application as HongguoWatchApp).container.novelCache
    private val prefs by lazy { ReadingPrefs(this) }
    private val readingStats by lazy { ReadingStatsStore(applicationContext) }
    private var readingStatsTotal = 0L
    private val account get() = (application as HongguoWatchApp).container.redfruitAccount
    private val online get() = NovelShelf(this, account.readerOwner())
    private lateinit var binding: ActivityBookshelfBinding
    private lateinit var rowSwipe: SwipeRevealTouchListener
    private val adapter = ShelfAdapter()
    private var transfer: WatchPanel? = null
    private var work: Job? = null
    private var syncing: Job? = null
    private var verifying: Job? = null
    private var editMode = false
    private var recent = false
    private var allRows = emptyList<ShelfBook>()
    private var shownOwner = ""
    private var shelfReady = false
    private var historyReady = false
    private var shelfSearchOpen = false
    private var shelfSearchQuery = ""
    private var shelfSort = ShelfSort.RECENT
    private val selectedKeys = linkedSetOf<String>()

    private enum class ShelfSort { RECENT, TITLE, CACHED }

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
        WatchUi.fitBookToolbar(binding.shelfTitle, binding.toolbarClock, binding.storeButton, binding.addButton)
        applyShelfChrome()
        if (WatchUi.useRoundLayout(this)) binding.intro.useWatchScroll(binding.root, cards = true)
        binding.shelfList.layoutManager = watchListLayout(binding.root)
        binding.shelfList.enableRectangularMotion()
        binding.shelfList.itemAnimator = null
        binding.shelfList.adapter = adapter
        rowSwipe = SwipeRevealTouchListener(binding.shelfList)
        binding.shelfList.addOnItemTouchListener(rowSwipe)

        binding.backButton.setOnClickListener { onBackPressedDispatcher.onBackPressed() }
        binding.cloudStatus.setOnClickListener { selectSection(false) }
        binding.recentTab.setOnClickListener { selectSection(true) }
        binding.shelfSearchButton.setOnClickListener { openShelfSearch() }
        binding.shelfSearchClose.setOnClickListener { closeShelfSearch() }
        binding.shelfSortButton.setOnClickListener { cycleShelfSort() }
        binding.shelfSortButton.text = shelfSortLabel()
        binding.shelfSearchInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                hideShelfKeyboard()
                true
            } else {
                false
            }
        }
        binding.shelfSearchInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                val next = s?.toString().orEmpty().trim()
                if (next == shelfSearchQuery) return
                shelfSearchQuery = next
                if (shelfSearchOpen) showItems(allRows, preserveScroll = false)
            }
        })
        binding.manageButton.setOnClickListener { enterEditMode() }
        binding.shelfReadingStats.setOnClickListener { showReadingStats() }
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
                novelCache.changes.collect { change ->
                    if (change != null && shownOwner == account.readerOwner()) updateCacheCount(change)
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

    private fun updateReadingStatsDisplay() {
        val snapshot = readingStats.snapshot()
        readingStatsTotal = snapshot.totalSeconds
        if (snapshot.totalSeconds <= 0L) {
            binding.shelfReadingStats.isVisible = false
            return
        }
        binding.shelfReadingStats.text = getString(
            R.string.reader_stats_summary,
            durationLabel(snapshot.todaySeconds),
            snapshot.streakDays,
        )
        binding.shelfReadingStats.isVisible = !shelfSearchOpen && !editMode
    }

    private fun durationLabel(seconds: Long): String {
        val value = seconds.coerceAtLeast(0L)
        return when {
            value < 60L -> getString(R.string.reader_duration_under_minute)
            value < 3_600L -> getString(R.string.reader_duration_minutes, (value / 60L).toInt())
            else -> getString(
                R.string.reader_duration_hours_minutes,
                (value / 3_600L).toInt(),
                ((value % 3_600L) / 60L).toInt(),
            )
        }
    }

    private fun showReadingStats() {
        val snapshot = readingStats.snapshot()
        WatchPanel(this, getString(R.string.reader_stats_title)).apply {
            message(getString(R.string.reader_stats_today, durationLabel(snapshot.todaySeconds)))
            message(getString(R.string.reader_stats_week, durationLabel(snapshot.weekSeconds)))
            message(getString(R.string.reader_stats_total, durationLabel(snapshot.totalSeconds)))
            message(getString(R.string.reader_stats_streak, snapshot.streakDays))
            message(getString(R.string.reader_stats_note), 10f)
            if (snapshot.totalSeconds > 0L) {
                option(getString(R.string.reader_stats_clear)) {
                    readingStats.clear()
                    updateReadingStatsDisplay()
                    updateSubBarVisibility()
                    Toast.makeText(this@BookshelfActivity, R.string.reader_stats_cleared, Toast.LENGTH_SHORT).show()
                }
            }
            show()
        }
    }

    override fun onResume() {
        super.onResume()
        updateReadingStatsDisplay()
        if (work?.isActive != true) refresh()
    }

    override fun onStop() {
        syncing?.cancel()
        verifying?.cancel()
        transfer?.dismiss()
        transfer = null
        super.onStop()
    }

    private fun busy(text: String) {
        syncing?.cancel()
        verifying?.cancel()
        rowSwipe.closeOpenRow(animate = false)
        binding.shelfSubBar.isVisible = false
        binding.shelfSearchRow.isVisible = false
        binding.shelfSearchButton.isVisible = false
        binding.shelfReadingStats.isVisible = false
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
        val record: NovelHistory? = null,
        val localRecent: Boolean = false,
        val removable: Boolean = true,
        val cachedChapters: Int = 0,
    ) {
        val selectable get() = removable || cloud || record != null

        val displayTitle: String
            get() = local?.title ?: remote?.book?.title ?: record?.book?.title ?: ""

        val displayAuthor: String
            get() = local?.author ?: remote?.book?.author ?: record?.book?.author ?: ""

        fun matches(query: String): Boolean =
            displayTitle.contains(query, ignoreCase = true) ||
                displayAuthor.contains(query, ignoreCase = true)
    }

    private fun selectSection(toRecent: Boolean) {
        if (editMode || work?.isActive == true) return
        rowSwipe.closeOpenRow(animate = false)
        if (recent == toRecent) {
            if (syncing?.isActive != true) refresh()
            return
        }
        recent = toRecent
        showItems(allRows)
    }

    /** A completed chapter never invalidates the account's cloud shelf or reading history. */
    private fun updateCacheCount(change: NovelOfflineCache.Change) {
        val id = change.bookId
        if (id == null) {
            if (allRows.any { it.cachedChapters > 0 }) {
                showItems(allRows.map { it.copy(cachedChapters = 0) }, preserveScroll = true)
            }
            return
        }
        val i = allRows.indexOfFirst { it.remote?.book?.id == id }
        if (i < 0) return
        val old = allRows[i]
        if (change.count == old.cachedChapters) return
        val updated = old.copy(cachedChapters = change.count)
        allRows = allRows.toMutableList().apply { this[i] = updated }
        val visible = adapter.rows.indexOfFirst { it.key == old.key }
        if (visible == -1 || old.cachedChapters == 0 || change.count == 0) {
            // Crossing zero can change membership of the offline filter.
            if (old.cachedChapters == 0 || change.count == 0) showItems(allRows, preserveScroll = true)
        } else {
            adapter.rows = adapter.rows.toMutableList().apply { this[visible] = updated }
            adapter.notifyItemChanged(visible, "cache-count")
        }
    }

    internal fun refresh() {
        syncing?.cancel()
        verifying?.cancel()
        rowSwipe.closeOpenRow(animate = false)
        work = lifecycleScope.launch {
            account.awaitRestored()
            val owner = account.readerOwner()
            if (shownOwner != owner) {
                recent = false
                selectedKeys.clear()
                editMode = false
            }
            shownOwner = owner
            shelfReady = false
            historyReady = false
            val personal = online
            val items = withContext(Dispatchers.IO) {
                (books.list().map { ShelfBook("local:" + it.id, prefs.lastRead(it.id), local = it, removable = true) } +
                    personal.list().map {
                        ShelfBook(
                            key = "net:" + it.book.id,
                            updated = it.updated,
                            remote = it,
                            localRecent = personal.inRecent(it),
                            removable = true,
                            cachedChapters = novelCache.indexedCount(it.book.id),
                        )
                    })
                    .sortedWith(compareByDescending<ShelfBook> { it.remote?.pinned == true }.thenByDescending { it.updated })
            }
            if (account.readerOwner() != owner) return@launch
            binding.cloudStatus.isVisible = owner != "guest"
            binding.recentTab.isVisible = owner != "guest"
            showItems(items)
            updateSubBarVisibility()
            if (owner != "guest") syncCloud(owner, items)
            verifyCacheCounts(items, owner)
        }
    }

    // Verification must not keep the shelf busy and disable the tabs or editing actions.
    private fun verifyCacheCounts(rows: List<ShelfBook>, owner: String) {
        verifying?.cancel()
        verifying = lifecycleScope.launch {
            for (row in rows) {
                val id = row.remote?.book?.id ?: continue
                if (row.cachedChapters == 0) continue
                val verified = novelCache.knownCount(id) ?: withContext(Dispatchers.IO) { novelCache.cachedCount(id) }
                if (shownOwner != owner || owner != account.readerOwner()) return@launch
                val latest = novelCache.knownCount(id) ?: verified
                if (latest != row.cachedChapters) updateCacheCount(NovelOfflineCache.Change(id, latest))
            }
        }
    }

    private fun showItems(rows: List<ShelfBook>, preserveScroll: Boolean = false) {
        allRows = rows
        val signedIn = shownOwner != "guest"
        val base = when {
            !signedIn -> rows
            recent -> rows.filter { it.record != null || it.localRecent }
                .sortedByDescending { maxOf(it.record?.readMs ?: 0, if (it.localRecent) it.updated else 0) }
            else -> rows.filter { it.local != null || it.cloud || it.remote?.pinned == true ||
                it.cachedChapters > 0 || !shelfReady && it.removable }
        }
        val filtered = if (shelfSearchQuery.isBlank()) base else base.filter { it.matches(shelfSearchQuery) }
        val items = when (shelfSort) {
            ShelfSort.TITLE -> filtered.sortedBy { it.displayTitle.lowercase() }
            ShelfSort.CACHED -> filtered.filter { it.cachedChapters > 0 }
            ShelfSort.RECENT -> filtered
        }
        if (signedIn) {
            fun style(tab: android.widget.TextView, active: Boolean, label: String, ready: Boolean) {
                tab.text = label + if (ready) "" else if (syncing?.isActive == true) "…" else " ↻"
                tab.setBackgroundResource(if (active) R.drawable.bg_watch_primary else R.drawable.bg_watch_quiet)
                tab.setTextColor(androidx.core.content.ContextCompat.getColor(this, R.color.text_primary))
            }
            style(binding.cloudStatus, !recent, "书架", shelfReady)
            style(binding.recentTab, recent, "最近", historyReady)
            binding.cloudStatus.contentDescription = "书架，点按刷新"
            binding.recentTab.contentDescription = "最近阅读，点按刷新"
        }
        val anchor = if (preserveScroll) {
            (binding.shelfList.layoutManager as? androidx.recyclerview.widget.LinearLayoutManager)
                ?.findFirstVisibleItemPosition() ?: 0
        } else 0
        binding.shelfStatus.isVisible = false
        binding.addButton.isEnabled = true
        val filtering = shelfSearchQuery.isNotBlank() || shelfSort == ShelfSort.CACHED
        binding.intro.isVisible = items.isEmpty() && !recent && !filtering
        if (items.isEmpty() && (recent || filtering)) {
            binding.shelfStatus.isVisible = true
            binding.shelfStatus.text = when {
                shelfSearchQuery.isNotBlank() -> getString(R.string.shelf_search_empty)
                shelfSort == ShelfSort.CACHED -> getString(R.string.shelf_cached_empty)
                historyReady -> "暂无阅读历史"
                else -> "正在读取最近阅读…"
            }
        }
        binding.shelfList.isVisible = items.isNotEmpty()
        adapter.rows = items
        val validRemovable = items.filter { it.selectable }.mapTo(HashSet()) { it.key }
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
        val hasRemovable = adapter.rows.any { it.selectable }
        val showCloud = binding.cloudStatus.isVisible && !editMode
        val showManage = hasRemovable && !editMode && binding.shelfList.isVisible
        val showSearch = !editMode && !shelfSearchOpen && binding.shelfList.isVisible && allRows.isNotEmpty()
        binding.shelfSearchButton.isVisible = showSearch
        binding.manageButton.isVisible = showManage
        binding.manageButton.updateLayoutParams<ViewGroup.MarginLayoutParams> {
            marginStart = if (showCloud || showSearch) WatchUi.dp(this@BookshelfActivity, 6f) else 0
        }
        binding.shelfSearchRow.isVisible = !editMode && shelfSearchOpen
        binding.shelfReadingStats.isVisible = readingStatsTotal > 0L && !editMode && !shelfSearchOpen
        binding.shelfSubBar.isVisible = !editMode && !shelfSearchOpen && (showCloud || showManage || showSearch)
    }

    private fun openShelfSearch() {
        if (editMode || !binding.shelfList.isVisible) return
        shelfSearchOpen = true
        shelfSearchQuery = ""
        shelfSort = ShelfSort.RECENT
        binding.shelfSortButton.text = shelfSortLabel()
        binding.shelfSearchInput.setText("")
        updateSubBarVisibility()
        binding.shelfSearchInput.requestFocus()
        binding.shelfSearchInput.post {
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            imm.showSoftInput(binding.shelfSearchInput, InputMethodManager.SHOW_IMPLICIT)
        }
    }

    private fun closeShelfSearch() {
        if (!shelfSearchOpen) return
        shelfSearchOpen = false
        shelfSearchQuery = ""
        shelfSort = ShelfSort.RECENT
        binding.shelfSearchInput.setText("")
        hideShelfKeyboard()
        showItems(allRows, preserveScroll = false)
    }

    private fun cycleShelfSort() {
        shelfSort = when (shelfSort) {
            ShelfSort.RECENT -> ShelfSort.TITLE
            ShelfSort.TITLE -> ShelfSort.CACHED
            ShelfSort.CACHED -> ShelfSort.RECENT
        }
        binding.shelfSortButton.text = shelfSortLabel()
        showItems(allRows, preserveScroll = false)
    }

    private fun shelfSortLabel(): String = getString(
        R.string.shelf_sort_format,
        when (shelfSort) {
            ShelfSort.RECENT -> getString(R.string.shelf_sort_recent)
            ShelfSort.TITLE -> getString(R.string.shelf_sort_title)
            ShelfSort.CACHED -> getString(R.string.shelf_sort_cached)
        },
    )

    private fun hideShelfKeyboard() {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        imm.hideSoftInputFromWindow(binding.shelfSearchInput.windowToken, 0)
        binding.shelfSearchInput.clearFocus()
    }

    private fun enterEditMode(preselectKey: String? = null) {
        if (shelfSearchOpen) closeShelfSearch()
        val removable = adapter.rows.filter { it.selectable }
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
            val removableKeys = adapter.rows.filter { it.selectable }.map { it.key }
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
        val removableKeys = adapter.rows.filter { it.selectable }.map { it.key }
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
        if (!entry.selectable) {
            Toast.makeText(this, R.string.reader_cloud_only_hint, Toast.LENGTH_SHORT).show()
            return
        }
        if (!selectedKeys.remove(entry.key)) {
            selectedKeys += entry.key
        }
        updateEditChrome()
        adapter.notifyDataSetChanged()
    }

    private enum class Removal { SHELF, HISTORY, ALL }

    // Recent can include online novels with only a local reading position.
    private fun hasRecentRecord(item: ShelfBook) = item.record != null ||
        (recent && historyReady && item.localRecent && item.remote != null)

    private fun WatchPanel.removalOptions(items: List<ShelfBook>) {
        val local = items.filter { it.removable }
        val shelf = items.filter { it.cloud }
        val history = items.filter(::hasRecentRecord)
        val onlineBooks = items.filter { it.remote != null && (it.cloud || it.record != null) }
        fun label(name: String, size: Int) = if (items.size == 1) name else "$name · $size 本"
        if (local.isNotEmpty()) option(label("清除本机记录", local.size)) {
            if (local.size == 1 && !editMode) confirmRemoveSingle(local.single()) else confirmLocalRemoval(local)
        }
        if (shelf.isNotEmpty()) option(label("移出云书架", shelf.size)) {
            confirmCloudRemoval(shelf, Removal.SHELF)
        }
        if (history.isNotEmpty()) option(label("删除阅读历史", history.size)) {
            confirmCloudRemoval(history, Removal.HISTORY)
        }
        if (onlineBooks.isNotEmpty() && shelfReady && historyReady) {
            option(label("全部移除", onlineBooks.size)) { confirmCloudRemoval(onlineBooks, Removal.ALL) }
        }
    }

    private fun confirmCloudRemoval(targets: List<ShelfBook>, mode: Removal) {
        val owner = shownOwner
        val title = when (mode) {
            Removal.SHELF -> R.string.novel_remove_shelf
            Removal.HISTORY -> R.string.novel_remove_history
            Removal.ALL -> R.string.novel_remove_all
        }
        val names = targets.take(3).joinToString("、") { "《${it.remote!!.book.title}》" } +
            if (targets.size > 3) "等 ${targets.size} 本" else ""
        val scope = when (mode) {
            Removal.SHELF -> "从红果云书架移出，手机也会同步。保留最近阅读、本机置顶和离线缓存。"
            Removal.HISTORY -> {
                val cloudCount = targets.count { it.record != null }
                val action = if (cloudCount == 0) "仅从本机最近阅读隐藏。" else
                    "删除 $cloudCount 本红果阅读历史，并从本机最近阅读隐藏所选书籍。"
                action + "保留书架、续读位置、书签及缓存。"
            }
            Removal.ALL -> "移出红果云书架并删除阅读历史，清除这些小说的本机记录、书签和离线缓存。不会删除导入文件。"
        }
        val action = when (mode) {
            Removal.SHELF -> R.string.novel_remove_short
            Removal.HISTORY -> R.string.novel_delete_short
            Removal.ALL -> R.string.novel_next
        }
        confirmWatchAction(title, names + "\n" + scope, action) {
            if (mode == Removal.ALL) {
                confirmWatchAction(R.string.novel_remove_confirm, "将处理 ${targets.size} 本在线小说。本机数据清理后不可恢复。", title) {
                    removeCloud(owner, targets, mode)
                }
            } else removeCloud(owner, targets, mode)
        }
    }

    private fun removeCloud(owner: String, targets: List<ShelfBook>, mode: Removal) {
        if (work?.isActive == true || owner == "guest" || owner != account.readerOwner()) return
        val records = targets.mapNotNull { it.record }.associateBy { it.book.id }
        val shelf = targets.filter { it.cloud }.mapTo(hashSetOf()) { it.remote!!.book.id }
        val personal = online
        exitEditMode(notify = false)
        busy("正在核对 ${targets.size} 本书…")
        work = lifecycleScope.launch {
            var done = 0
            var historyConfirmed = 0
            var shelfConfirmed = 0
            var cleaningLocal = false
            var hint = "云端尚未确认，请稍后刷新"
            fun explain(issue: RemovalIssue) {
                hint = when (issue) {
                    RemovalIssue.CHANGED -> "阅读进度已变化，请重新核对"
                    RemovalIssue.MISSING -> if (mode == Removal.SHELF && targets.size == 1)
                        "云书架中已无此书" else "云端未找到所选记录，请核对列表"
                    RemovalIssue.REJECTED -> "云端未接受移除请求"
                    RemovalIssue.UNCONFIRMED -> "云端结果待确认，请稍后刷新"
                }
            }
            PlayerDiagLog.i("NovelShelf remove=$mode selected=${targets.size} shelf=${shelf.size} history=${records.size}")
            try {
                val historyDone = if (mode == Removal.SHELF) emptySet() else
                    account.removeNovelRecords(owner, NovelRecordKind.HISTORY, records.keys, records, ::explain)
                historyConfirmed = historyDone.size
                if (mode == Removal.ALL && account.readerOwner() == owner) {
                    // Do not resurrect a confirmed history deletion if shelf verification fails later.
                    targets.mapNotNull { it.remote?.book }.filter { it.id in historyDone }.forEach(personal::hideRecent)
                }
                val shelfTargets = if (mode == Removal.ALL) shelf.filterTo(hashSetOf()) {
                    it !in records || it in historyDone
                } else shelf
                val shelfDone = if (mode == Removal.HISTORY) emptySet() else
                    account.removeNovelRecords(owner, NovelRecordKind.SHELF, shelfTargets, emptyMap(), ::explain)
                shelfConfirmed = shelfDone.size
                PlayerDiagLog.i("NovelShelf confirmed=$mode shelf=${shelfDone.size} history=${historyDone.size}")
                for (target in targets) {
                    if (account.readerOwner() != owner) break
                    val book = target.remote!!.book
                    if (mode != Removal.SHELF && book.id in records && book.id !in historyDone) continue
                    if (mode != Removal.HISTORY && book.id in shelf && book.id !in shelfDone) continue
                    if (mode == Removal.HISTORY) personal.hideRecent(book)
                    if (mode == Removal.ALL) {
                        cleaningLocal = true
                        withContext(Dispatchers.IO) {
                            (application as HongguoWatchApp).container.bookDownloads.removeBook(book.id, false, owner)
                            novelCache.removeBook(book.id)
                            personal.remove(book)
                        }
                        cleaningLocal = false
                    }
                    done++
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                // No automatic replay: a previous batch may already be committed.
                val issue = SyncIssue.classify(error)
                hint = when {
                    issue.reconnectable -> "连接中断，请稍后刷新核对"
                    issue == SyncIssue.SESSION -> "登录状态已失效，请重新登录"
                    issue == SyncIssue.RATE_LIMIT -> "请求过于频繁，请稍后刷新"
                    else -> "未能核对移除结果，请稍后刷新"
                }
                PlayerDiagLog.w("NovelShelf remove=$mode result=$issue done=$done")
            } finally {
                if (isActive) {
                    val result = when {
                        done == targets.size -> when (mode) {
                            Removal.SHELF -> "已从云书架移出 $done 本"
                            Removal.HISTORY -> if (records.isEmpty()) "已从最近阅读隐藏 $done 本" else "已移除 $done 本阅读历史"
                            Removal.ALL -> "已全部移除 $done 本"
                        }
                        mode == Removal.ALL && targets.size > 1 ->
                            "已移出书架 $shelfConfirmed 本，删除历史 $historyConfirmed 本，本机清理 $done 本"
                        cleaningLocal -> "云端已处理，本机清理未完成"
                        historyConfirmed > 0 && mode == Removal.ALL -> "已删除阅读历史，书架移出待核对"
                        targets.size == 1 -> hint
                        else -> "完成 $done/${targets.size} 本，$hint"
                    }
                    Toast.makeText(this@BookshelfActivity, result, Toast.LENGTH_LONG).show()
                    refresh()
                }
            }
        }
    }

    private fun confirmBatchDelete() {
        val targets = adapter.rows.filter { it.selectable && it.key in selectedKeys }
        if (targets.none { it.cloud || hasRecentRecord(it) }) return confirmLocalRemoval(targets)
        WatchPanel(this, "已选 ${targets.size} 本").apply {
            removalOptions(targets)
            show()
        }
    }

    private fun confirmLocalRemoval(targets: List<ShelfBook>) {
        if (targets.isEmpty()) return
        val owner = shownOwner
        confirmWatchAction(
            R.string.reader_remove,
            getString(R.string.reader_batch_delete_confirm, targets.size),
            R.string.reader_remove,
        ) {
            if (owner != account.readerOwner()) return@confirmWatchAction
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
                            (application as HongguoWatchApp).container.bookDownloads.removeBook(item.remote.book.id, false, owner)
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
            val owner = shownOwner
            confirmWatchAction(
                R.string.reader_remove,
                "将清除《" + remote.book.title + "》的本机进度、书签及离线缓存，红果云端记录会保留。",
                R.string.reader_remove,
            ) {
                if (owner != account.readerOwner()) return@confirmWatchAction
                val targetShelf = online
                lifecycleScope.launch {
                    withContext(Dispatchers.IO) {
                        targetShelf.remove(remote.book)
                        (application as HongguoWatchApp).container.bookDownloads.removeBook(remote.book.id, false, owner)
                        novelCache.removeBook(remote.book.id)
                    }
                    refresh()
                }
            }
        }
    }

    private fun syncCloud(owner: String, items: List<ShelfBook>) {
        binding.cloudStatus.text = "书架…"
        binding.recentTab.text = "最近…"
        syncing = lifecycleScope.launch {
            val history = async { optionalCloud("progress") { account.readingProgress() } }
            val shelf = async { optionalCloud("shelf") { account.readingShelf() } }
            val recentBooks = async { optionalCloud("history") { account.novelHistory(owner) } }
            val titles = shelf.await()
            val historyRows = recentBooks.await()
            // No cloud row can use progress metadata when both lists are empty.
            val cursors = if (titles.isNullOrEmpty() && historyRows.isNullOrEmpty()) {
                history.cancel()
                emptyList()
            } else history.await().orEmpty()
            if (owner != shownOwner || owner != account.readerOwner()) return@launch
            shelfReady = titles != null
            historyReady = historyRows != null
            val shelfIds = titles.orEmpty().mapTo(hashSetOf()) { it.id }
            val records = historyRows.orEmpty().associateBy { it.book.id }
            val newest = cursors.associateBy { it.book.id }
            val combined = items.mapNotNull { it.remote?.let { r -> r.book.id to it } }.toMap().toMutableMap()
            val personal = online
            val accountBooks = (titles.orEmpty() + historyRows.orEmpty().map { it.book }).distinctBy { it.id }
            val cached = withContext(Dispatchers.IO) {
                accountBooks.associate { book ->
                    ensureActive()
                    book.id to (combined[book.id]?.cachedChapters ?: novelCache.indexedCount(book.id))
                }
            }
            for (book in accountBooks) {
                val local = combined[book.id]?.remote
                val cursor = newest[book.id]
                val hasLocalRecord = local != null
                val cachedCount = novelCache.knownCount(book.id) ?: cached.getValue(book.id)
                val meta = local?.book ?: cursor?.book?.takeUnless { it.title == "在线小说" } ?: book
                val artwork = book.cover.ifBlank { records[book.id]?.book?.cover.orEmpty() }
                    .ifBlank { cursor?.book?.cover.orEmpty() }.ifBlank { meta.cover }
                val merged = if (meta.cover == artwork) meta else meta.copy(cover = artwork)
                val r = if (local != null && local.updated >= (cursor?.timestamp ?: 0L)) local.copy(book = merged)
                else NovelShelf.Entry(
                    merged,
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
                    cloud = book.id in shelfIds,
                    record = records[book.id],
                    localRecent = local?.let(personal::inRecent) == true,
                    removable = hasLocalRecord || cachedCount > 0,
                    cachedChapters = cachedCount,
                )
            }
            if (owner != account.readerOwner()) return@launch
            val sorted = (items.filter { it.local != null } + combined.values.map { row ->
                val count = row.remote?.book?.id?.let(novelCache::knownCount) ?: row.cachedChapters
                if (count == row.cachedChapters) row else row.copy(cachedChapters = count)
            })
                .sortedWith(compareByDescending<ShelfBook> { it.remote?.pinned == true }.thenByDescending { it.updated })
            showItems(sorted, preserveScroll = true)
            verifyCacheCounts(sorted, owner)
            if (!shelfReady) binding.cloudStatus.text = "书架 ↻"
            if (!historyReady) {
                binding.recentTab.text = "最近 ↻"
                if (recent && adapter.rows.isEmpty()) binding.shelfStatus.text = "阅读历史未加载，点「最近」重试"
            }
            updateSubBarVisibility()
        }
    }

    private suspend fun <T> optionalCloud(part: String, load: suspend () -> List<T>): List<T>? {
        val start = android.os.SystemClock.elapsedRealtime()
        return try {
            val rows = withTimeoutOrNull(12_000L) { load() }
            val result = if (rows == null) "timeout" else "ok"
            PlayerDiagLog.i("NovelShelf read=$part result=$result count=${rows?.size ?: 0} ms=${android.os.SystemClock.elapsedRealtime() - start}")
            rows
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Exception) {
            PlayerDiagLog.w("NovelShelf read=$part result=${SyncIssue.classify(error)}")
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
            if (adapter.rows.count { it.selectable } > 1) {
                option(getText(R.string.reader_manage)) { enterEditMode(preselectKey = entry.key) }
            }
            show()
        }
    }

    private class Row(val views: ItemShelfBookBinding) : RecyclerView.ViewHolder(views.root) {
        var coverJob: Job? = null
        var coverBook: Novel? = null
        var offline = false

        init {
            views.shelfCover.apply {
                background = GradientDrawable().apply {
                    cornerRadius = WatchUi.dp(context, 4f).toFloat()
                    setColor(0xff17171c.toInt())
                }
                clipToOutline = true
            }
        }

        fun resetCover() {
            coverJob?.cancel()
            coverJob = null
            coverBook = null
            views.shelfCover.isVisible = false
            views.shelfCover.setImageDrawable(null)
        }
    }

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
            option(novelCacheLabel(remote.book.id, entry.cachedChapters)) {
                showNovelOfflineCachePanel(
                    novel = remote.book,
                    startChapterId = remote.chapterId.takeIf { it.isNotBlank() },
                    countHint = entry.cachedChapters,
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
            removalOptions(listOf(entry))
            if (adapter.rows.count { it.selectable } > 1) {
                option(getText(R.string.reader_manage)) { enterEditMode(preselectKey = entry.key) }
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

        override fun onViewRecycled(holder: Row) {
            holder.resetCover()
            super.onViewRecycled(holder)
        }

        private fun canBackfill(owner: String): Boolean {
            val cm = getSystemService(ConnectivityManager::class.java) ?: return false
            return owner == account.readerOwner() && currentNetwork(cm, wifiOnly = true) == DownloadNetwork.READY
        }

        private suspend fun onlineCover(book: Novel, owner: String): Bitmap? {
            if (book.cover.isNotBlank()) return applicationContext.novelCoverBitmap(book.cover)
            if (!canBackfill(owner)) return null
            val repo = (application as HongguoWatchApp).container.repository
            val resolved = withTimeoutOrNull(ContentFetch.PAGE_MS) { repo.novelDirectory(book).book }
                ?.takeIf { it.id == book.id && canBackfill(owner) } ?: return null
            val image = applicationContext.novelCoverBitmap(resolved.cover) ?: return null
            withContext(Dispatchers.Main.immediate) {
                if (owner == account.readerOwner()) online.rememberCover(resolved)
            }
            return image
        }

        private fun bindCover(holder: Row, book: Novel, offline: Boolean) {
            // A count update for every downloaded chapter must not restart the same image request.
            if (holder.coverBook?.id == book.id && holder.coverBook?.cover == book.cover &&
                holder.offline == offline && (holder.coverJob?.isActive == true || holder.views.shelfCover.isVisible)) return
            holder.resetCover()
            holder.coverBook = book
            holder.offline = offline
            val owner = shownOwner
            holder.coverJob = lifecycleScope.launch {
                val bitmap = try {
                    withContext(Dispatchers.IO) {
                        if (!offline) return@withContext onlineCover(book, owner)
                        val data = novelCache.ensureCover(book, backfill = true) { canBackfill(owner) }
                            ?: return@withContext null
                        BitmapFactory.decodeByteArray(data, 0, data.size)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    null // Keep the text badge when a poster is unavailable.
                }
                if (owner != shownOwner || owner != account.readerOwner() || bitmap == null) return@launch
                holder.views.shelfCover.setImageBitmap(bitmap)
                holder.views.shelfCover.isVisible = true
            }
        }

        override fun onBindViewHolder(holder: Row, position: Int) = with(holder.views) {
            val entry = rows[position]
            val selected = editMode && entry.key in selectedKeys
            selectionCheck.isVisible = editMode && entry.selectable
            selectionCheck.isSelected = selected
            selectionCheck.setImageResource(if (selected) R.drawable.ic_check_white else 0)
            actions.isVisible = !editMode
            rowContent.alpha = if (editMode && !entry.selectable) 0.45f else 1f
            root.bindSwipeAction(
                label = R.string.reader_remove,
                onDelete = if (!editMode && entry.selectable) ({
                    if (entry.cloud || hasRecentRecord(entry)) {
                        WatchPanel(this@BookshelfActivity, entry.remote?.book?.title.orEmpty()).apply {
                            removalOptions(listOf(entry))
                            show()
                        }
                    } else confirmRemoveSingle(entry)
                }) else null,
                pillText = R.string.library_delete,
                itemKey = entry.key,
            )

            entry.remote?.let { item ->
                title.text = item.book.title
                val hasOffline = entry.cachedChapters > 0
                bindCover(holder, item.book, hasOffline)
                format.text = when {
                    item.pinned -> "置顶"
                    hasOffline -> "离线"
                    entry.cloud -> "云端"
                    entry.record != null -> "最近"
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
                val baseSummary = item.chapterName.ifBlank {
                    when {
                        entry.record != null -> "最近阅读"
                        hasOffline -> "尚未阅读"
                        else -> "在线阅读 · 尚未阅读"
                    }
                }
                summary.text = buildString {
                    if (item.pinned) append("置顶 · ")
                    if (hasOffline) append("已存${entry.cachedChapters}章　")
                    append(baseSummary)
                }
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
                    if (!editMode && entry.selectable) {
                        enterEditMode(preselectKey = entry.key)
                    } else {
                        options(entry, item)
                    }
                    true
                }
                return@with
            }

            val book = requireNotNull(entry.local)
            holder.resetCover()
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
