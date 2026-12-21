// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.ui

import android.annotation.SuppressLint
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.util.TypedValue
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.view.updateLayoutParams
import androidx.lifecycle.lifecycleScope
import com.hongguo.watch.HongguoWatchApp
import com.hongguo.watch.R
import com.hongguo.watch.data.reader.LocalBook
import com.hongguo.watch.data.reader.InvalidBook
import com.hongguo.watch.data.reader.Novel
import com.hongguo.watch.data.reader.NovelDirectory
import com.hongguo.watch.data.reader.ReadingCursor
import com.hongguo.watch.data.reader.ReadingSync
import com.hongguo.watch.data.reader.TextChapter
import com.hongguo.watch.databinding.ActivityBookReaderBinding
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.async
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

class BookReaderActivity : WatchDisplayActivity() {
    private lateinit var binding: ActivityBookReaderBinding
    private val shelf get() = (application as HongguoWatchApp).container.books
    private val prefs by lazy { ReadingPrefs(this) }
    private val account get() = (application as HongguoWatchApp).container.redfruitAccount
    private lateinit var online: NovelShelf
    private var owner = "guest"
    private var latestCursor: ReadingCursor? = null
    private var manualSync: Job? = null
    private val repo get() = (application as HongguoWatchApp).container.repository
    private var novel: Novel? = null
    private var directory: NovelDirectory? = null
    private var chapterIndex = -1
    private var chapterLoad: Job? = null
    private var webText: String? = null
    private var webTypeface: Typeface? = null
    private var preview = false
    private var fullLength = 0
    private var beyondPreview = false
    private var pendingUpload = false
    private var webStart = 0
    private var lastPageFirst = false
    private lateinit var book: LocalBook
    private var typesetter: BookTypesetter? = null
    private var preparing: Job? = null
    private var warming: Job? = null
    private var current: PrintedPage? = null
    private var nextPage: PrintedPage? = null
    private var previousPage: PrintedPage? = null
    private var lastCrown = -1000L
    private var toast: Toast? = null
    private var latestInsets: WindowInsetsCompat? = null
    private var pageStarts = linkedMapOf<Int, Int>()
    private var pageEnds = linkedMapOf<Int, Int>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityBookReaderBinding.inflate(layoutInflater)
        setContentView(binding.root)
        if (WatchUi.isCompactWatch(this)) WatchUi.applyImmersive(this)
        WatchToolbarClock(this, binding.toolbarClock)
        configureTouches()
        binding.root.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> reflow() }
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { _, insets ->
            latestInsets = insets
            reflow()
            insets
        }
        novel = intent.getStringExtra(ONLINE)?.let(Novel::restore)
        if (novel != null) {
            lifecycleScope.launch {
                account.awaitRestored()
                owner = account.readerOwner()
                online = NovelShelf(this@BookReaderActivity, owner)
                chapter(intent.getStringExtra(CHAPTER).orEmpty())
            }
            return
        }
        lifecycleScope.launch {
            try {
                book = withContext(Dispatchers.IO) { shelf.open(intent.getStringExtra(ID).orEmpty()) }
                reflow()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                unavailable()
            }
        }
    }

    private fun chapter(id: String, offset: Int = 0, lastPage: Boolean = false) {
        val selected = novel ?: return
        if (owner != account.readerOwner()) {
            finish()
            return
        }
        chapterLoad?.cancel()
        preparing?.cancel()
        warming?.cancel()
        binding.readerStatus.text = "正在加载章节…"
        binding.readerStatus.setBackgroundColor(0xe6000000.toInt())
        binding.readerStatus.isVisible = true
        chapterLoad = lifecycleScope.launch {
            var targetId = id
            try {
                val local = online.entry(selected)
                val saved = async {
                    if (id.isNotEmpty() || owner == "guest") return@async null
                    try {
                        withTimeoutOrNull(3500L) { account.readingProgress().firstOrNull { it.book.id == selected.id } }
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (_: Exception) { null }
                }
                val dir = directory ?: repo.novelDirectory(selected).also { directory = it }
                val remote = saved.await()
                if (id.isBlank()) {
                    targetId = ReadingSync.restore(dir, null, local.chapterId, local.updated, remote)
                }
                val index = dir.chapters.indexOfFirst { it.id == targetId }
                if (index == -1) throw InvalidBook("目录已更新，请重新选择章节")
                val target = dir.chapters[index]
                targetId = target.id
                val result = repo.novelChapter(dir.book.id, targetId)
                val font = withContext(Dispatchers.IO) {
                    result.typeface?.let(Typeface::createFromFile)
                }
                if (owner != account.readerOwner()) {
                    finish()
                    return@launch
                }
                webText = result.paragraphs
                webTypeface = font
                preview = result.preview
                fullLength = if (preview) maxOf(target.wordCount, result.paragraphs.length + 1)
                    else result.paragraphs.length
                beyondPreview = preview && id.isBlank() && remote?.itemId == target.id &&
                    remote.offset(fullLength) >= result.paragraphs.length
                webStart = when {
                    id.isNotBlank() -> offset
                    beyondPreview -> 0
                    remote != null && remote.itemId == target.id && (local.chapterId.isBlank() || remote.timestamp > local.updated) &&
                        (remote.itemRate > 0.0 || local.chapterId != target.id) ->
                        remote.offset(fullLength)
                    target.id == local.chapterId -> local.offset
                    else -> 0
                }.coerceIn(0, result.paragraphs.lastIndex)
                lastPageFirst = lastPage
                chapterIndex = index
                book = LocalBook("web." + online.scope + "." + selected.id + "." + target.id, selected.title, selected.author,
                    "在线", result.paragraphs.length, listOf(TextChapter(target.title, 0)))
                current = null
                typesetter = null
                reflow()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                binding.readerStatus.isVisible = false
                if (isFinishing || isDestroyed) return@launch
                val reason = when (e) {
                    is InvalidBook -> e.message
                    is com.hongguo.watch.data.redfruit.RedfruitCloudException -> e.message
                    else -> null
                }
                WatchPanel(this@BookReaderActivity, "未能打开本章").apply {
                    message(reason ?: "网络或红果章节接口暂不可用，请稍后重试。")
                    option("重新加载", true) { chapter(id, offset, lastPage) }
                    if (directory != null) option("选择其他章节") { directoryPanel(finishOnCancel = current == null) }
                    option(if (current == null) "返回" else "回到上一页") { if (current == null) finish() }
                    setOnCancelListener { if (current == null) finish() }
                    show()
                }
            }
        }
    }

    private fun unavailable() {
        Toast.makeText(this, "无法读取这本书，请从书架重新导入", Toast.LENGTH_LONG).show()
        finish()
    }

    private fun hint(label: String) {
        toast?.cancel()
        toast = Toast.makeText(this, label, Toast.LENGTH_SHORT).also { it.show() }
    }

    private fun reflow() {
        if (!::book.isInitialized || binding.root.width <= 0 || binding.root.height <= 0) return
        val w = binding.root.width
        val h = binding.root.height
        val edge = minOf(w, h)
        val round = WatchUi.useRoundLayout(this)
        val settings = WatchDisplaySettings.load(this)
        val preferred = WatchUi.preferredInsets(this)
        val bars = latestInsets?.getInsets(WindowInsetsCompat.Type.displayCutout() or
            if (WatchUi.isCompactWatch(this)) 0 else WindowInsetsCompat.Type.systemBars())
        val radius = when {
            round -> edge / 2
            WatchUi.isRectangularWatch(this) -> WatchDisplayGeometry.rectangularRadius(
                edge, maxOf(WatchUi.roundedCornerRadius(latestInsets, true), WatchUi.roundedCornerRadius(latestInsets, false)),
            )
            else -> 0
        }
        val margin = if (settings.horizontalPercent < 0) (edge * .053f).roundToInt() else preferred.horizontal
        val minSide = maxOf(margin, bars?.left ?: 0, bars?.right ?: 0, dp(3))
        val vertical = if (settings.verticalPercent < 0) (edge * (if (round) .045f else .032f)).roundToInt()
            else preferred.vertical
        val clearance = if (round) (edge * .043f).roundToInt() else dp(3)
        val top = maxOf(bars?.top ?: 0, vertical, clearance)
        val bottom = maxOf(bars?.bottom ?: 0, vertical, clearance)
        val small = minOf(dp(11), (edge * .047f).roundToInt()).coerceAtLeast(9)
        val headerHeight = if (prefs.simple) 0 else small * 2 + dp(2)
        val font = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, prefs.font.toFloat(), resources.displayMetrics)
            .coerceIn(edge * .038f, edge * .109f)
        val palette = PALETTES[prefs.theme]
        val spec = PageSpec(w, h, top + headerHeight, bottom + headerHeight, minSide, radius, font,
            (font * floatArrayOf(.08f, .26f, .48f)[prefs.spacing]).roundToInt(), palette[1])
        if (spec == typesetter?.spec) return

        binding.root.setBackgroundColor(palette[0])
        binding.chapterTitle.isVisible = !prefs.simple
        binding.readerFoot.isVisible = !prefs.simple
        listOf(binding.toolbarClock, binding.chapterTitle, binding.percent).forEach {
            it.setTextSize(TypedValue.COMPLEX_UNIT_PX, small.toFloat())
            it.setTextColor(palette[2])
        }
        binding.percent.setTextColor(palette[3])
        val headerSide = maxOf(minSide, WatchDisplayGeometry.cornerSideInset(radius, top) + dp(4))
        binding.chapterTitle.setPadding(headerSide, 0, headerSide, 0)
        binding.chapterTitle.updateLayoutParams<ViewGroup.MarginLayoutParams> { topMargin = top }
        binding.readerFoot.updateLayoutParams<ViewGroup.MarginLayoutParams> { bottomMargin = bottom }
        typesetter = BookTypesetter(shelf, book, spec, webText, webTypeface)
        val offset = current?.start ?: if (novel == null) prefs.position(book) else webStart
        current = null
        previousPage = null
        nextPage = null
        pageStarts.clear()
        pageEnds.clear()
        if (lastPageFirst) {
            lastPageFirst = false
            requestPage(book.length, before = true)
        } else requestPage(offset)
    }

    private fun requestPage(offset: Int, before: Boolean = false) {
        val printer = typesetter ?: return
        preparing?.cancel()
        warming?.cancel()
        val end = if (before) offset else pageEnds[offset] ?: book.length
        val at = if (before) pageStarts[offset] else offset
        val cached = when {
            before && previousPage?.end == offset -> previousPage
            !before && nextPage?.start == offset -> nextPage
            else -> null
        }
        if (cached != null) {
            display(cached)
            return
        }
        preparing = lifecycleScope.launch {
            try {
                val page = withContext(Dispatchers.Default) {
                    if (at == null) printer.before(offset) else printer.forward(at, end)
                }
                display(page)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                unavailable()
            }
        }
    }

    private fun display(page: PrintedPage) {
        val printer = typesetter ?: return
        val prev = current
        previousPage = prev?.takeIf { it.end == page.start }
        nextPage = prev?.takeIf { it.start == page.end }
        current = page
        pageStarts[page.end] = page.start
        pageEnds[page.start] = page.end
        if (pageStarts.size > 80) pageStarts.remove(pageStarts.keys.first())
        if (pageEnds.size > 80) pageEnds.remove(pageEnds.keys.first())
        binding.readerStatus.isVisible = false
        binding.page.page = page
        val chapter = book.chapters[book.chapterAt(page.start)]
        val dir = directory
        if (dir != null) {
            val selected = dir.chapters[chapterIndex]
            binding.chapterTitle.text = selected.title
            val location = "${chapterIndex + 1}/${dir.chapters.size}"
            binding.percent.text = when {
                preview -> "试读 · $location"
                page.end == book.length && chapterIndex == dir.chapters.lastIndex -> "已读完"
                else -> location
            }
            val now = System.currentTimeMillis()
            if (!beyondPreview) online.save(NovelShelf.Entry(dir.book, selected.id, selected.title, page.start, now,
                online.entry(dir.book).pinned))
            val rate = page.start.toDouble() / fullLength.coerceAtLeast(1)
            latestCursor = ReadingCursor(dir.book, selected.id, selected.title, rate,
                (chapterIndex + rate) / dir.chapters.size, now)
            // A short published preview must never overwrite later progress from the official reader.
            pendingUpload = !preview && !isFinishing
            if (pendingUpload) account.saveReadingCursor(owner, requireNotNull(latestCursor), immediately = false)
            if (beyondPreview && prev == null) hint("云端进度在试读范围之外，已保留原进度")
        } else {
            binding.chapterTitle.text = if (book.chapters.size == 1 || (page.start == chapter.start &&
                    page.layout.text.startsWith(chapter.name))) book.title else chapter.name
            val percent = if (page.end == book.length) 100 else (page.start.toLong() * 100 / book.length).toInt()
            binding.percent.text = when {
                page.end == book.length -> "已读完"
                percent == 0 && page.start > 0 -> "<1%"
                else -> "$percent%"
            }
            prefs.save(book, page.start, percent)
        }
        if (!prefs.hintsSeen) {
            prefs.hintsSeen = true
            hint("左右翻页，点中间打开菜单")
        }
        // One local page ahead. No timers or network, no book-sized layout retained.
        if (nextPage == null && page.end < book.length) {
            val limit = pageEnds[page.end] ?: book.length
            warming = lifecycleScope.launch {
                val prepared = withContext(Dispatchers.Default) {
                    runCatching { printer.forward(page.end, limit) }.getOrNull()
                }
                if (current === page) nextPage = prepared
            }
        }
    }

    private fun turn(direction: Int) {
        val page = current ?: return
        if (preparing?.isActive == true || chapterLoad?.isActive == true) return
        val onlineChapters = directory?.chapters
        when {
            direction == 0 -> menu()
            direction < 0 && page.start == 0 && chapterIndex > 0 ->
                chapter(requireNotNull(onlineChapters)[chapterIndex - 1].id, lastPage = true)
            direction < 0 && page.start == 0 -> hint("已到第一页")
            direction < 0 -> requestPage(page.start, before = true)
            page.end == book.length && preview -> previewEnd()
            page.end == book.length && onlineChapters != null && chapterIndex < onlineChapters.lastIndex ->
                chapter(onlineChapters[chapterIndex + 1].id)
            page.end == book.length -> hint("已读完本书")
            else -> requestPage(page.end)
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun configureTouches() {
        var downX = 0f
        var downY = 0f
        var single = false
        val slop = ViewConfiguration.get(this).scaledTouchSlop
        // Wear OS can claim a rightward swipe anywhere on the display. Reserve the
        // text area for the book, keeping the left bezel available for system back.
        val isWatch = WatchUi.isCompactWatch(this) || WatchUi.useRoundLayout(this)
        val edge = if (isWatch) dp(13) else 0
        if (isWatch && Build.VERSION.SDK_INT >= 29) {
            binding.page.addOnLayoutChangeListener { page, _, _, _, _, _, _, _, _ ->
                page.systemGestureExclusionRects = if (page.width > edge && page.height > 0) {
                    listOf(Rect(edge, 0, page.width, page.height))
                } else emptyList()
            }
        }
        binding.page.setOnClickListener { turn(0) }
        binding.page.setOnTouchListener { view, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    if (isWatch && event.x >= edge) view.parent?.requestDisallowInterceptTouchEvent(true)
                    single = true
                    downX = event.x
                    downY = event.y
                }
                MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_CANCEL -> {
                    single = false
                    view.parent?.requestDisallowInterceptTouchEvent(false)
                }
                MotionEvent.ACTION_UP -> if (single) {
                    single = false
                    view.parent?.requestDisallowInterceptTouchEvent(false)
                    val action = WatchPageInput.action(view.width, view.height, downX,
                        event.x - downX, event.y - downY, slop)
                    if (action == 0) view.performClick() else if (action != null) turn(action)
                }
            }
            true
        }
    }

    override fun dispatchGenericMotionEvent(ev: MotionEvent): Boolean {
        val step = WatchPageInput.rotation(ev)
        if (step != null && hasWindowFocus()) {
            val now = SystemClock.uptimeMillis()
            if (now - lastCrown >= 165) {
                turn(step)
                lastCrown = now
            }
            return true
        }
        return super.dispatchGenericMotionEvent(ev)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val direction = WatchPageInput.key(event.keyCode)
        if (direction != null && hasWindowFocus()) {
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) turn(direction)
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    private fun menu() {
        val page = current ?: return
        val addBookmark = page.start !in prefs.marks(book)
        WatchPanel(this, "阅读菜单").apply {
            val exitLabel = if (intent.getBooleanExtra(FROM_DRAMA, false)) "返回漫剧" else "回书架"
            optionsGrid(listOf("目录", "进度", "阅读设置", "书签列表", if (addBookmark) "加书签" else "删书签", exitLabel)) {
                when (it) {
                    0 -> directoryPanel()
                    1 -> progressPanel()
                    2 -> appearance()
                    3 -> bookmarks()
                    4 -> hint(if (prefs.toggleMark(book, page.start)) "已添加书签" else "已移除书签")
                    5 -> {
                        if (intent.getBooleanExtra(FROM_STORE, false)) {
                            startActivity(android.content.Intent(this@BookReaderActivity, BookshelfActivity::class.java)
                                .putExtra("fromStore", true))
                        }
                        finish()
                    }
                }
            }
            if (novel != null) {
                if (owner != "guest" && !beyondPreview) option(getText(R.string.reader_sync)) { confirmSync() }
            }
            message("左右翻页 · 点中央开菜单", 11f)
            show()
        }
    }

    private fun previewEnd() {
        val dir = directory ?: return
        WatchPanel(this, "本章仅返回试读内容").apply {
            message(
                if (owner == "guest") {
                    "当前未登录红果账号，本章仅返回了部分试读内容。登录后可按账号权限阅读完整正文，试读不会覆盖云端进度。"
                } else {
                    "红果官方接口仅返回了本章部分内容，请检查当前红果账号的阅读权限。试读不会覆盖云端进度。"
                },
            )
            option("章节目录", true) { directoryPanel() }
            if (chapterIndex + 1 < dir.chapters.size) {
                option("下一章") { chapter(dir.chapters[chapterIndex + 1].id) }
            }
            show()
        }
    }

    private fun confirmSync() {
        val snapshot = latestCursor ?: return
        if (manualSync?.isActive == true) {
            hint("正在核对红果进度")
            return
        }
        confirmWatchAction(R.string.reader_sync,
            "将《" + snapshot.book.title + "》" + snapshot.chapterTitle +
                " 的当前位置写到红果账号，会更新手机续读位置。其他书和自动同步设置不变。",
            R.string.reader_sync_send,
        ) {
            manualSync = lifecycleScope.launch {
                hint("正在核对红果进度…")
                try {
                    val confirmed = account.syncReadingNow(owner, snapshot.copy(timestamp = System.currentTimeMillis()))
                    hint(if (confirmed) "红果已返回相同阅读位置" else "红果尚未返回相同进度，本机已保存")
                    if (com.hongguo.watch.BuildConfig.DEBUG) android.util.Log.d("ReadingSync", "cursor verified=$confirmed")
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    hint("同步未确认，请检查网络与登录状态")
                }
            }
        }
    }

    private fun directoryPanel(finishOnCancel: Boolean = false) {
        val chapters = directory?.chapters
        if (chapters != null) {
            chapterDirectory(chapters.size, chapterIndex,
                label = { index -> chapters[index].title },
                onCancelled = { if (finishOnCancel) finish() },
            ) { index -> chapter(chapters[index].id) }
        } else {
            chapterDirectory(book.chapters.size, book.chapterAt(current?.start ?: 0),
                label = { index -> book.chapters[index].name },
            ) { index -> requestPage(book.chapters[index].start) }
        }
    }

    private fun progressPanel() {
        WatchPanel(this, if (novel != null) "本章进度" else getText(R.string.reader_progress)).apply {
            val label = TextView(context).apply {
                setTextColor(Color.WHITE)
                textSize = 12f
            }
            val bar = SeekBar(context).apply { max = 1000 }
            fun offset() = ((book.length - 1L) * bar.progress / bar.max).toInt()
            fun update() {
                val chapter = book.chapters[book.chapterAt(offset())]
                label.text = (bar.progress / 10).toString() + "% · " + chapter.name
            }
            bar.progress = ((current?.start ?: 0) * 1000L / book.length).toInt()
            update()
            bar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) = update()
                override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
                override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
            })
            body(label)
            body(bar)
            confirm("跳转") {
                if (bar.progress == bar.max) requestPage(book.length, before = true) else requestPage(offset())
            }
            show()
        }
    }

    private fun bookmarks() {
        val dir = directory
        if (dir != null) {
            val all = prefs.novelMarks("web." + online.scope + "." + dir.book.id + ".", dir.chapters)
            if (all.isEmpty()) {
                hint("在阅读菜单点“加书签”即可收藏这一页")
                return
            }
            chapterDirectory(all.size, all.indexOf(chapterIndex to (current?.start ?: -1)),
                getString(R.string.reader_bookmarks), label = { i ->
                    val (which, start) = all[i]
                    dir.chapters[which].title + " · 第 " + (start + 1) + " 字"
                },
            ) { index ->
                val (which, at) = all[index]
                if (which == chapterIndex) requestPage(at) else chapter(dir.chapters[which].id, at)
            }
            return
        }
        val marks = prefs.marks(book)
        if (marks.isEmpty()) {
            hint("在阅读菜单点“加书签”即可收藏这一页")
            return
        }
        chapterDirectory(marks.size, marks.indexOf(current?.start), getString(R.string.reader_bookmarks), label = { index ->
            val start = marks[index]
            (start * 100L / book.length).toString() + "% · " + book.chapters[book.chapterAt(start)].name
        }) { requestPage(marks[it]) }
    }

    private fun appearance() {
        val fonts = listOf(11, 13, 15, 17, 19, 21, 24)
        val spacing = listOf("紧凑", "标准", "宽松")
        val colors = listOf("夜黑", "暖墨", "米白")
        WatchPanel(this, getText(R.string.reader_appearance)).apply {
            option("字号  " + prefs.font) {
                showWatchChoice(R.string.reader_font, fonts.map(Int::toString), fonts.indexOf(prefs.font), true) {
                    prefs.font = fonts[it]
                    reflow()
                }
            }
            option("行距  " + spacing[prefs.spacing]) {
                showWatchChoice(R.string.reader_line, spacing, prefs.spacing) { prefs.spacing = it; reflow() }
            }
            option("配色  " + colors[prefs.theme]) {
                showWatchChoice(R.string.reader_tint, colors, prefs.theme) { prefs.theme = it; reflow() }
            }
            option(if (prefs.simple) "显示标题和时间" else "隐藏标题和时间") {
                prefs.simple = !prefs.simple
                reflow()
            }
            show()
        }
    }

    override fun onStop() {
        toast?.cancel()
        if (pendingUpload) latestCursor?.let { account.saveReadingCursor(owner, it, immediately = true) }
        pendingUpload = false
        super.onStop()
    }

    private fun dp(value: Int) = WatchUi.dp(this, value.toFloat())

    companion object {
        internal const val ID = "book"
        internal const val ONLINE = "online"
        internal const val CHAPTER = "chapter"
        internal const val FROM_STORE = "from_store"
        internal const val FROM_DRAMA = "from_drama"
        private val PALETTES = listOf(
            intArrayOf(Color.BLACK, 0xffe5e5eb.toInt(), 0xffa9a9b7.toInt(), 0xffff748a.toInt()),
            intArrayOf(0xff18140f.toInt(), 0xffe5d5bc.toInt(), 0xffb8a78e.toInt(), 0xffffba7d.toInt()),
            intArrayOf(0xffeee5d2.toInt(), 0xff34291f.toInt(), 0xff685a4e.toInt(), 0xff9b323d.toInt()),
        )
    }
}
