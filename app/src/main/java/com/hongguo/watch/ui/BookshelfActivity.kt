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
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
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
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.async
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.withContext

class BookshelfActivity : WatchDisplayActivity() {
    private val books get() = (application as HongguoWatchApp).container.books
    private val prefs by lazy { ReadingPrefs(this) }
    private val account get() = (application as HongguoWatchApp).container.redfruitAccount
    private val online get() = NovelShelf(this, account.readerOwner())
    private lateinit var binding: ActivityBookshelfBinding
    private val adapter = ShelfAdapter()
    private var transfer: WatchPanel? = null
    private var work: Job? = null
    private var syncing: Job? = null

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
        WatchUi.applySafePadding(binding.root, topChrome = binding.shelfBar,
            scrollBodies = listOf(binding.shelfList, binding.intro))
        binding.shelfList.layoutManager = watchListLayout(binding.root)
        binding.shelfList.enableRectangularMotion()
        binding.shelfList.itemAnimator = null
        binding.shelfList.adapter = adapter
        binding.backButton.setOnClickListener { finish() }
        binding.cloudStatus.setOnClickListener { if (syncing?.isActive != true) refresh() }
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
        binding.cloudStatus.isVisible = false
        binding.addButton.isEnabled = false
        binding.shelfList.isVisible = false
        binding.intro.isVisible = false
        binding.shelfStatus.isVisible = true
        binding.shelfStatus.text = text
    }

    private data class ShelfBook(
        val updated: Long,
        val local: ShelfSummary? = null,
        val remote: NovelShelf.Entry? = null,
        val cloud: Boolean = false,
    )

    internal fun refresh() {
        syncing?.cancel()
        work = lifecycleScope.launch {
            account.awaitRestored()
            val owner = account.readerOwner()
            val personal = online
            val items = withContext(Dispatchers.IO) {
                (books.list().map { ShelfBook(prefs.lastRead(it.id), local = it) } +
                    personal.list().map { ShelfBook(it.updated, remote = it) })
                    .sortedWith(compareByDescending<ShelfBook> { it.remote?.pinned == true }.thenByDescending { it.updated })
            }
            if (account.readerOwner() != owner) return@launch
            showItems(items)
            binding.cloudStatus.isVisible = owner != "guest"
            if (owner != "guest") syncCloud(owner, items)
        }
    }

    private fun showItems(items: List<ShelfBook>) {
        binding.shelfStatus.isVisible = false
        binding.addButton.isEnabled = true
        binding.intro.isVisible = items.isEmpty()
        binding.shelfList.isVisible = items.isNotEmpty()
        adapter.rows = items
        adapter.notifyDataSetChanged()
        binding.shelfList.scrollToPosition(0)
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
            for (book in (titles.orEmpty() + cursors.orEmpty().map { it.book }).distinctBy { it.id }) {
                val local = combined[book.id]?.remote
                val cursor = newest[book.id]
                val r = if (local != null && local.updated >= (cursor?.timestamp ?: 0L)) local
                    else NovelShelf.Entry(local?.book ?: cursor?.book ?: book, cursor?.itemId.orEmpty(),
                        cursor?.chapterTitle.orEmpty(), 0, cursor?.timestamp ?: 0, local?.pinned == true)
                combined[book.id] = ShelfBook(r.updated, remote = r, cloud = true)
            }
            val sorted = (items.filter { it.local != null } + combined.values)
                .sortedWith(compareByDescending<ShelfBook> { it.remote?.pinned == true }.thenByDescending { it.updated })
            val anchor = (binding.shelfList.layoutManager as? androidx.recyclerview.widget.LinearLayoutManager)
                ?.findFirstVisibleItemPosition() ?: 0
            showItems(sorted)
            if (anchor > 0) binding.shelfList.scrollToPosition(anchor)
            binding.cloudStatus.text = when {
                cursors == null && titles == null -> "红果书架未加载 · 点此重试"
                cursors == null -> "云书架 ${titles?.size} 本 · 进度重试"
                titles == null -> "进度 ${cursors.size} 本 · 书架重试"
                else -> "云书架 ${titles.size} 本 · 进度 ${cursors.size} 本"
            }
        }
    }

    private suspend fun <T> optionalCloud(load: suspend () -> T): T? {
        return try {
            withTimeoutOrNull(12_000L) { load() }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) { null }
    }

    private fun options(book: ShelfSummary) {
        WatchPanel(this, book.title).apply {
            message(listOf(book.author, book.format, "共 " + book.count + " 节")
                .filter(String::isNotBlank).joinToString(" · "))
            option("继续阅读", true) { open(book.id) }
            option(getText(R.string.reader_remove)) {
                confirmWatchAction(R.string.reader_remove,
                    "将移除《" + book.title + "》的本机副本、书签和进度。原文件会保留。", R.string.reader_remove) {
                    busy("正在移除…")
                    work = lifecycleScope.launch {
                        val done = withContext(Dispatchers.IO) { books.remove(book.id) }
                        if (done) prefs.clear(book.id)
                        else Toast.makeText(this@BookshelfActivity, "未能移除，请重试", Toast.LENGTH_SHORT).show()
                        refresh()
                    }
                }
            }
            show()
        }
    }

    private class Row(val views: ItemShelfBookBinding) : RecyclerView.ViewHolder(views.root)

    private fun options(entry: NovelShelf.Entry, cloud: Boolean) {
        WatchPanel(this, entry.book.title).apply {
            option("详情和目录") { showNovel(entry.book) }
            option(if (entry.pinned) "取消置顶" else "置顶书籍") {
                val local = online.entry(entry.book)
                online.save(local.copy(pinned = !entry.pinned, updated = local.updated.takeIf { it > 0L }
                    ?: System.currentTimeMillis()))
                refresh()
            }
            if (!cloud || online.entry(entry.book).updated != 0L) option("清除本机记录") {
                confirmWatchAction(R.string.reader_remove, "只清除此书的本机进度和书签，红果云端记录会保留。", R.string.reader_remove) {
                    online.remove(entry.book)
                    refresh()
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
            entry.remote?.let { item ->
                title.text = item.book.title
                format.text = if (item.pinned) "置顶" else if (entry.cloud) "云端" else "在线"
                format.background = GradientDrawable().apply {
                    cornerRadius = WatchUi.dp(root.context, 4f).toFloat()
                    setColor(if (item.pinned) 0xff9a3952.toInt() else 0xff316569.toInt())
                }
                summary.text = item.chapterName.ifBlank { "在线阅读 · 尚未阅读" }
                progress.isVisible = false
                actions.setOnClickListener { options(item, entry.cloud) }
                root.setOnClickListener { openNovel(item.book) }
                root.setOnLongClickListener { options(item, entry.cloud); true }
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
            actions.setOnClickListener { options(book) }
            root.setOnClickListener { open(book.id) }
            root.setOnLongClickListener { options(book); true }
        }
    }
}
