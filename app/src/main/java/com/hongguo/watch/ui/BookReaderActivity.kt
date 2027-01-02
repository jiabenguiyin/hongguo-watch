// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.ui

import android.annotation.SuppressLint
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.util.TypedValue
import android.view.Choreographer
import android.view.WindowManager
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.RoundedCorner
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.isVisible
import androidx.core.view.updateLayoutParams
import androidx.core.widget.ImageViewCompat
import androidx.lifecycle.lifecycleScope
import com.hongguo.watch.HongguoWatchApp
import com.hongguo.watch.R
import com.hongguo.watch.data.ReadingStatsStore
import com.hongguo.watch.data.reader.LocalBook
import com.hongguo.watch.data.reader.InvalidBook
import com.hongguo.watch.data.reader.Novel
import com.hongguo.watch.data.reader.NovelDirectory
import com.hongguo.watch.data.reader.NovelReadPlan
import com.hongguo.watch.data.reader.ReadingCursor
import com.hongguo.watch.data.reader.ReadingSync
import com.hongguo.watch.data.reader.TextChapter
import com.hongguo.watch.databinding.ActivityBookReaderBinding
import com.hongguo.watch.upstream.UpstreamRoutes
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.async
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.roundToInt

class BookReaderActivity : WatchDisplayActivity() {
    private lateinit var binding: ActivityBookReaderBinding
    private val shelf get() = (application as HongguoWatchApp).container.books
    private val novelCache get() = (application as HongguoWatchApp).container.novelCache
    private val prefs by lazy { ReadingPrefs(this) }
    private val readingStats by lazy { ReadingStatsStore(applicationContext) }
    private var readingSessionStartedAt = 0L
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
    private val readerFonts by lazy {
        ReaderFonts(this, prefs, ::hint) {
            if (webTypeface != null) hint("本章需使用原文字体，所选字体将用于其他章节")
            reflow()
        }
    }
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
    private var scrollActive = false
    private var lastScrollSave = 0L
    private var lastCrownMove = 0L
    private var pendingPageLongPress: Runnable? = null
    private val autoScroll = ReaderAutoScroll()
    private val autoFrame = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            val now = SystemClock.uptimeMillis()
            val canScroll = scrollActive && hasWindowFocus() && !isFinishing && !isDestroyed &&
                chapterLoad?.isActive != true
            val speedPx = AUTO_SPEEDS_DP[prefs.autoSpeed] * resources.displayMetrics.density
            val result = autoScroll.step(now, frameTimeNanos, canScroll, speedPx) { px ->
                binding.scrollPage.scrollByPx(px)
            }
            if (result == ReaderAutoScroll.Step.STOPPED) return
            if (result == ReaderAutoScroll.Step.NEXT_CHAPTER) scrollEdge(1)
            if (autoScroll.active) Choreographer.getInstance().postFrameCallback(this)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityBookReaderBinding.inflate(layoutInflater)
        setContentView(binding.root)
        applyReadingBrightness(prefs.brightness)
        if (WatchUi.isCompactWatch(this)) WatchUi.applyImmersive(this)
        WatchToolbarClock(this, binding.toolbarClock)
        applyTheme(ReaderThemes.of(prefs.theme))
        binding.readerHeader.setOnClickListener { exitReader() }
        binding.readerFoot.setOnClickListener { turn(0) }
        binding.readerExitButton.setOnClickListener { exitReader() }
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() = exitReader()
        })
        configureTouches()
        configureScrollPage()
        lifecycleScope.launch {
            readerFonts.restore()
            reflow()
        }
        // Child text and drawable updates can request another layout at exactly the same size.
        binding.root.addOnLayoutChangeListener { _, l, t, r, b, oldL, oldT, oldR, oldB ->
            if (r - l != oldR - oldL || b - t != oldB - oldT) reflow()
        }
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { _, insets ->
            if (insets != latestInsets) {
                latestInsets = insets
                reflow()
            }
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

    override fun onResume() {
        super.onResume()
        if (readingSessionStartedAt == 0L) readingSessionStartedAt = SystemClock.elapsedRealtime()
    }

    override fun onPause() {
        cancelPageLongPress()
        stopAuto()
        flushReadingSession()
        super.onPause()
    }

    private fun flushReadingSession() {
        val started = readingSessionStartedAt
        readingSessionStartedAt = 0L
        if (started <= 0L) return
        val elapsed = (SystemClock.elapsedRealtime() - started) / 1000L
        if (elapsed > 0L) readingStats.addSeconds(elapsed.coerceAtMost(MAX_READING_SESSION_SECONDS))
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
        binding.readerStatusBox.isVisible = true
        chapterLoad = lifecycleScope.launch {
            var targetId = id
            try {
                val local = online.entry(selected)
                val offline = isNetworkOffline()
                val saved = async {
                    if (offline || id.isNotEmpty() || owner == "guest") return@async null
                    try {
                        withTimeoutOrNull(3500L) { account.readingProgress().firstOrNull { it.book.id == selected.id } }
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (_: Exception) { null }
                }
                val previous = directory
                val dir = NovelReadPlan.reusable(previous, id, !offline) ?: withContext(Dispatchers.IO) {
                    val cached = novelCache.readDirectory(selected.id)
                    val ready = id.isNotBlank() && cached != null && novelCache.hasChapterFile(selected.id, id)
                    val resolved = NovelReadPlan.directory(!offline, cached, id, ready) {
                        repo.novelDirectory(selected, refresh = previous != null)
                    }
                    if (resolved !== cached && resolved != cached && novelCache.cachedCount(selected.id) > 0) {
                        runCatching { novelCache.saveDirectory(resolved) }
                    }
                    resolved
                }.also { directory = it }
                val remote = saved.await()
                if (id.isBlank()) {
                    targetId = ReadingSync.restore(dir, null, local.chapterId, local.updated, remote)
                }
                val index = dir.chapters.indexOfFirst { it.id == targetId }
                if (index == -1) throw InvalidBook("目录已更新，请重新选择章节")
                val target = dir.chapters[index]
                targetId = target.id
                val cachedChapter = withContext(Dispatchers.IO) {
                    novelCache.readChapter(dir.book.id, targetId)
                }
                if (cachedChapter == null && offline) throw InvalidBook("当前离线，第 ${index + 1} 章尚未缓存")
                val result = cachedChapter ?: repo.novelChapter(dir.book.id, targetId)
                val font = withContext(Dispatchers.IO) {
                    result.typeface?.let(Typeface::createFromFile)
                }
                if (owner != account.readerOwner()) {
                    finish()
                    return@launch
                }
                if (cachedChapter == null) {
                    (application as HongguoWatchApp).fillNovelDownload(owner, dir.book.id, targetId, index + 1, result)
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
                stopAuto()
                binding.readerStatusBox.isVisible = false
                if (isFinishing || isDestroyed) return@launch
                val reason = when (e) {
                    is InvalidBook -> e.message
                    is com.hongguo.watch.data.redfruit.RedfruitCloudException -> e.message
                    else -> null
                }
                val offline = isNetworkOffline()
                val canBrowse = directory != null
                WatchPanel(this@BookReaderActivity, "未能打开本章").apply {
                    message(reason ?: "网络或红果章节接口暂不可用，请稍后重试。")
                    fun savedChapters() {
                        option("查看已缓存章节", selected = offline) {
                            directoryPanel(finishOnCancel = current == null, savedOnly = true)
                        }
                    }
                    if (offline && canBrowse) savedChapters()
                    option(if (offline) "联网后重试" else "重新加载", selected = !offline || !canBrowse) {
                        chapter(id, offset, lastPage)
                    }
                    if (!offline && canBrowse) savedChapters()
                    if (canBrowse && !offline) option("选择其他章节") {
                        directoryPanel(finishOnCancel = current == null)
                    }
                    option(if (current == null) getString(R.string.reader_exit) else "回到上一页") {
                        if (current == null) exitReader()
                    }
                    setOnCancelListener { if (current == null) exitReader() }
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

    /** 复用标题的一行空间，避开正文和表盘底部的时间。翻页后不覆盖新章节。 */
    private fun showFirstReadingTip() {
        if (prefs.simple) return
        val title = binding.chapterTitle
        val original = title.text
        val tip = if (prefs.fullScreenTap) "点任意处翻页 · 长按菜单" else "点中间开菜单"
        title.text = tip
        lifecycleScope.launch {
            kotlinx.coroutines.delay(2100)
            if (title.text.toString() == tip) title.text = original
        }
    }

    private fun rectangularCorners(edge: Int): ReaderCorners {
        if (Build.VERSION.SDK_INT >= 31) {
            val window = latestInsets?.toWindowInsets()
            fun radius(position: Int) = (window?.getRoundedCorner(position)?.radius ?: 0).coerceIn(0, edge / 2)
            val reported = ReaderCorners(
                radius(RoundedCorner.POSITION_TOP_LEFT), radius(RoundedCorner.POSITION_TOP_RIGHT),
                radius(RoundedCorner.POSITION_BOTTOM_LEFT), radius(RoundedCorner.POSITION_BOTTOM_RIGHT),
            )
            if (reported.largest > 0) return reported
        }
        return ReaderCorners(WatchDisplayGeometry.rectangularRadius(edge, 0))
    }

    private fun reflow() {
        if (!::book.isInitialized || !readerFonts.ready || binding.root.width <= 0 || binding.root.height <= 0) return
        val w = binding.root.width
        val h = binding.root.height
        val edge = minOf(w, h)
        val round = WatchUi.useRoundLayout(this)
        val rectangularWatch = !round && WatchUi.isRectangularWatch(this)
        // 拿即将显示的视图决定边距，不能用切换前的 scrollActive 或「点击全屏翻页」。
        val simple = prefs.simple
        val mode = ReaderLayoutMode.resolve(
            round, rectangularWatch, simple, prefs.scroll,
            hasNovelChapter = novel != null && directory != null && webText != null,
        )
        val fullScroll = mode == ReaderLayoutMode.FULL_SCREEN_SCROLL
        val watchPage = mode == ReaderLayoutMode.WATCH_PAGE
        val settings = WatchDisplaySettings.load(this)
        val preferred = WatchUi.preferredInsets(this)
        val bars = latestInsets?.getInsets(WindowInsetsCompat.Type.displayCutout() or
            if (WatchUi.isCompactWatch(this)) 0 else WindowInsetsCompat.Type.systemBars())
        val corners = when {
            round -> ReaderCorners(edge / 2)
            rectangularWatch -> rectangularCorners(edge)
            else -> null
        }
        val radius = corners?.largest ?: 0
        val margin = when {
            fullScroll || (watchPage && (simple || settings.horizontalPercent < 0)) -> 0
            watchPage -> preferred.horizontal
            settings.horizontalPercent < 0 -> maxOf(dp(3), (edge * .053f).roundToInt())
            else -> maxOf(dp(3), preferred.horizontal)
        }
        val minSide = maxOf(margin, bars?.left ?: 0, bars?.right ?: 0)
        val vertical = if (settings.verticalPercent < 0) (edge * (if (round) .045f else .032f)).roundToInt()
            else preferred.vertical
        val clearance = if (round) (edge * .043f).roundToInt() else dp(3)
        val verticalPadding = if (fullScroll || (watchPage && simple)) 0 else maxOf(vertical, clearance)
        val top = maxOf(bars?.top ?: 0, verticalPadding)
        val bottom = maxOf(bars?.bottom ?: 0, verticalPadding)
        val small = minOf(dp(11), (edge * .047f).roundToInt()).coerceAtLeast(9)
        val headerHeight = if (simple) 0 else small * 2 + dp(2)
        val font = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, prefs.font.toFloat(), resources.displayMetrics)
            .coerceIn(edge * .038f, edge * .109f)
        val theme = ReaderThemes.of(prefs.theme)
        // The window theme is applied on creation and theme selection only. Reapplying it
        // during layout can invalidate the decor and keep a stationary page drawing forever.
        val spec = PageSpec(w, h, top + headerHeight, bottom + headerHeight, minSide, radius, font,
            (font * floatArrayOf(.08f, .26f, .48f)[prefs.spacing]).roundToInt(), theme.bodyText, prefs.indentCells,
            webTypeface ?: readerFonts.current.typeface, mode = mode, corners = corners)
        if (spec == typesetter?.spec) return

        binding.readerHeader.isVisible = !simple
        binding.readerFoot.isVisible = !simple
        listOf(binding.toolbarClock, binding.chapterTitle, binding.percent).forEach {
            it.setTextSize(TypedValue.COMPLEX_UNIT_PX, small.toFloat())
        }
        val iconSize = (small * 1.15f).roundToInt().coerceAtLeast(dp(11))
        binding.readerBackIcon.updateLayoutParams<ViewGroup.MarginLayoutParams> {
            width = iconSize
            height = iconSize
        }
        val headerSide = maxOf(minSide, WatchDisplayGeometry.cornerSideInset(radius, top) + dp(4))
        binding.readerHeader.setPadding(headerSide, top, headerSide, dp(4))
        binding.readerHeader.minimumHeight = top + headerHeight
        binding.readerFoot.updateLayoutParams<ViewGroup.MarginLayoutParams> { bottomMargin = bottom }
        preparing?.cancel()
        warming?.cancel()
        typesetter = BookTypesetter(shelf, book, spec, webText)
        val offset = current?.start ?: if (novel == null) prefs.position(book) else webStart
        val sameScroll = scrollActive && mode.scrolling && current != null
        current = null
        previousPage = null
        nextPage = null
        pageStarts.clear()
        pageEnds.clear()
        if (mode.scrolling) {
            val toEnd = lastPageFirst || (sameScroll && binding.scrollPage.atEnd && !binding.scrollPage.atStart)
            val fraction = if (sameScroll) binding.scrollPage.firstLineFraction() else 0f
            lastPageFirst = false
            showScroll(spec, if (toEnd) book.length else offset, fraction)
            return
        }
        leaveScroll()
        if (lastPageFirst) {
            lastPageFirst = false
            requestPage(book.length, before = true)
        } else requestPage(offset)
    }

    private fun requestPage(offset: Int, before: Boolean = false) {
        if (scrollActive) {
            binding.scrollPage.scrollToOffset(if (before) book.length else offset)
            return
        }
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
        binding.readerStatusBox.isVisible = false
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
            showFirstReadingTip()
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
        if (scrollActive) {
            if (direction == 0) menu()
            else if (!binding.scrollPage.smoothPage(direction)) scrollEdge(direction)
            return
        }
        val onlineChapters = directory?.chapters
        when {
            direction == 0 -> menu()
            direction < 0 && page.start == 0 && chapterIndex > 0 ->
                chapter(requireNotNull(onlineChapters)[chapterIndex - 1].id, lastPage = true)
            direction < 0 && page.start == 0 -> hint("已到第一页 · 点顶部或左边缘右滑可退出")
            direction < 0 -> requestPage(page.start, before = true)
            page.end == book.length && preview -> previewEnd()
            page.end == book.length && onlineChapters != null && chapterIndex < onlineChapters.lastIndex ->
                chapter(onlineChapters[chapterIndex + 1].id)
            page.end == book.length -> hint("已读完本书")
            else -> requestPage(page.end)
        }
    }

    private fun cancelPageLongPress() {
        pendingPageLongPress?.let { binding.page.removeCallbacks(it) }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun configureTouches() {
        var downX = 0f
        var downY = 0f
        var single = false
        var longPressed = false
        val slop = ViewConfiguration.get(this).scaledTouchSlop
        val longPressTimeout = ViewConfiguration.getLongPressTimeout().toLong()
        val longPressTask = Runnable {
            if (single && current != null && hasWindowFocus() && !isFinishing && !isDestroyed) {
                longPressed = true
                single = false
                binding.page.parent?.requestDisallowInterceptTouchEvent(false)
                binding.page.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                turn(0)
            }
        }
        pendingPageLongPress = longPressTask
        // Wear OS 和全面屏方表的左边缘返回区放宽到 22dp，戴壳也不卡手；正文区保留给左右翻页。
        val isWatch = WatchUi.isCompactWatch(this) || WatchUi.useRoundLayout(this)
        val edge = if (isWatch) dp(22) else 0
        if (isWatch && Build.VERSION.SDK_INT >= 29) {
            listOf<android.view.View>(binding.page, binding.scrollPage).forEach { target -> target.addOnLayoutChangeListener { page, _, _, _, _, _, _, _, _ ->
                if (page.width > edge && page.height > 0) {
                    // Android 10+ 单边手势排除区限高 200dp，居中覆盖主翻页带避免顶部被系统截断。
                    val bandHeight = minOf(page.height, dp(196))
                    val bandTop = (page.height - bandHeight) / 2
                    page.systemGestureExclusionRects = listOf(
                        Rect(edge, bandTop, page.width, bandTop + bandHeight),
                    )
                } else {
                    page.systemGestureExclusionRects = emptyList()
                }
            } }
        }
        binding.page.setOnClickListener { turn(0) }
        binding.page.setOnTouchListener { view, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    view.removeCallbacks(longPressTask)
                    if (isWatch && current != null && event.x >= edge) {
                        view.parent?.requestDisallowInterceptTouchEvent(true)
                    }
                    single = true
                    longPressed = false
                    downX = event.x
                    downY = event.y
                    if (current != null) view.postDelayed(longPressTask, longPressTimeout)
                }
                MotionEvent.ACTION_MOVE -> {
                    if (abs(event.x - downX) > slop || abs(event.y - downY) > slop) {
                        view.removeCallbacks(longPressTask)
                    }
                }
                MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_CANCEL -> {
                    view.removeCallbacks(longPressTask)
                    single = false
                    longPressed = false
                    view.parent?.requestDisallowInterceptTouchEvent(false)
                }
                MotionEvent.ACTION_UP -> {
                    view.removeCallbacks(longPressTask)
                    if (single && !longPressed) {
                        single = false
                        view.parent?.requestDisallowInterceptTouchEvent(false)
                        val action = WatchPageInput.action(
                            view.width, view.height, downX,
                            event.x - downX, event.y - downY, slop,
                            fullScreenTap = prefs.fullScreenTap,
                        )
                        if (action == 0) view.performClick() else if (action != null) turn(action)
                    } else {
                        single = false
                        longPressed = false
                        view.parent?.requestDisallowInterceptTouchEvent(false)
                    }
                }
            }
            true
        }
    }

    override fun dispatchGenericMotionEvent(ev: MotionEvent): Boolean {
        val step = WatchPageInput.rotation(ev)
        if (step != null && hasWindowFocus() && scrollActive && current != null) {
            val sv = binding.scrollPage
            val now = SystemClock.uptimeMillis()
            autoScroll.onCrown(now)
            if ((step > 0 && sv.atEnd) || (step < 0 && sv.atStart)) {
                if (now - lastCrownMove > 350L && chapterLoad?.isActive != true) scrollEdge(step)
            } else {
                sv.scrollByPx(step * sv.viewport * .2f)
                lastCrownMove = now
            }
            return true
        }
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
        stopAuto()
        val addBookmark = page.start !in prefs.marks(book)
        val onlineBook = novel
        val canSync = onlineBook != null && owner != "guest" && !beyondPreview
        val sixthLabel = if (onlineBook != null) {
            getString(R.string.reader_listen_chapter)
        } else if (prefs.simple) {
            "显示顶栏"
        } else {
            "极简模式"
        }
        val fromStore = intent.getBooleanExtra(FROM_STORE, false)
        val fromDrama = intent.getBooleanExtra(FROM_DRAMA, false)
        WatchPanel(this, "阅读菜单").apply {
            optionsGrid(listOf("目录", "进度", "阅读设置", "书签列表", if (addBookmark) "加书签" else "删书签", sixthLabel)) {
                when (it) {
                    0 -> directoryPanel()
                    1 -> progressPanel()
                    2 -> appearance()
                    3 -> bookmarks()
                    4 -> hint(if (prefs.toggleMark(book, page.start)) "已添加书签" else "已移除书签")
                    5 -> if (onlineBook != null) {
                        flushProgressOnExit()
                        val targetChapterId = directory?.chapters?.getOrNull(chapterIndex)?.id
                        AudiobookDetailActivity.openFromNovel(
                            this@BookReaderActivity,
                            directory?.book ?: onlineBook,
                            startChapterId = targetChapterId,
                            autoPlay = true,
                        )
                    } else {
                        prefs.simple = !prefs.simple
                        reflow()
                    }
                }
            }
            option(
                getString(R.string.reader_full_screen_tap) + " · " + if (prefs.fullScreenTap) "已开" else "已关",
                selected = prefs.fullScreenTap,
            ) { toggleFullScreenTap() }
            if (onlineBook != null && directory != null) {
                option(if (prefs.scroll) "切换为翻页阅读" else "切换为上下滚动阅读") {
                    prefs.scroll = !prefs.scroll
                    typesetter = null
                    reflow()
                }
                option("自动阅读 · " + AUTO_LABELS[prefs.autoSpeed]) { startAuto() }
            }
            if (onlineBook != null) {
                val targetBook = directory?.book ?: onlineBook
                val targetChapterId = directory?.chapters?.getOrNull(chapterIndex)?.id
                novelCacheOption(this@BookReaderActivity, targetBook.id) {
                    showNovelOfflineCachePanel(targetBook, startChapterId = targetChapterId)
                }
                if (UpstreamRoutes.isEnabled("novel.related")) {
                    option(getString(R.string.novel_related_title)) { showRelatedBooks(targetBook) }
                }
                if (UpstreamRoutes.isEnabled("novel.comments")) {
                    option(getString(R.string.novel_comments_entry)) {
                        val chapter = directory?.chapters?.getOrNull(chapterIndex)
                        showNovelComments(targetBook, chapter?.id, chapter?.title)
                    }
                }
            }
            if (canSync) {
                option(getText(R.string.reader_sync)) { confirmSync() }
            }
            message(
                when {
                    prefs.fullScreenTap && scrollActive -> "点任意处下翻 · 上下滑动 · 长按或点底部开菜单"
                    prefs.fullScreenTap -> "点任意处下翻 · 右滑上翻 · 长按或点底部开菜单"
                    scrollActive -> "上下滑动阅读 · 顶部或左边缘右滑可退出"
                    else -> "左右翻页 · 顶部或左边缘右滑可退出"
                },
                11f,
            )
            if (fromStore) {
                actions(
                    accept = getText(R.string.reader_exit_store),
                    decline = getText(R.string.reader_go_shelf),
                    onDecline = {
                        dismiss()
                        exitReader(goShelf = true)
                    },
                ) {
                    dismiss()
                    exitReader()
                }
            } else {
                val exitLabel = if (fromDrama) getText(R.string.reader_exit_detail) else getText(R.string.reader_exit)
                confirm(exitLabel) { exitReader() }
            }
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
                    "这次只读取到部分内容，未保存为离线章节。你可以稍后重试或查看其他章节，云端进度会保留。"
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

    private fun directoryPanel(finishOnCancel: Boolean = false, savedOnly: Boolean = false) {
        val dir = directory
        val chapters = dir?.chapters
        if (chapters != null) {
            val onlyLocal = savedOnly || isNetworkOffline()
            val wait = WatchPanel(this, "章节目录").apply { message("正在核对缓存…"); show() }
            val job = lifecycleScope.launch {
                val cachedIds = withContext(Dispatchers.IO) { novelCache.chapterIdsForDisplay(dir.book.id) }
                if (!wait.isShowing || isDestroyed || isFinishing) return@launch
                wait.dismiss()
                val indexes = if (onlyLocal) NovelReadPlan.savedIndexes(dir, cachedIds) else null
                if (indexes?.isEmpty() == true) {
                    hint("本机尚未缓存这本书")
                    if (finishOnCancel) finish()
                    return@launch
                }
                chapterDirectory(indexes?.size ?: chapters.size,
                    indexes?.indexOf(chapterIndex)?.coerceAtLeast(0) ?: chapterIndex,
                    title = if (onlyLocal) "已缓存 · ${indexes?.size} 章" else getString(R.string.reader_chapters),
                    ordinal = { index -> (indexes?.get(index) ?: index) + 1 },
                    label = { index ->
                        val ch = chapters[indexes?.get(index) ?: index]
                        if (!onlyLocal && ch.id in cachedIds) "${ch.title} · 离线" else ch.title
                    },
                    onCancelled = { if (finishOnCancel) finish() },
                ) { index -> chapter(chapters[indexes?.get(index) ?: index].id) }
            }
            wait.setOnCancelListener { job.cancel(); if (finishOnCancel) finish() }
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
            val prefix = "web." + online.scope + "." + dir.book.id + "."
            val all = prefs.novelMarks(prefix, dir.chapters).toMutableList()
            if (all.isEmpty()) {
                hint("在阅读菜单点“加书签”即可收藏这一页")
                return
            }
            swipeableListPanel(
                title = getString(R.string.reader_bookmarks),
                items = all,
                activeIndex = all.indexOf(chapterIndex to (current?.start ?: -1)),
                label = { (which, start) -> dir.chapters[which].title + " · 第 " + (start + 1) + " 字" },
                keyOf = { (which, start) -> "$which:$start" },
                deleteLabel = R.string.reader_bookmark_delete,
                onDelete = { (which, start) ->
                    prefs.removeMark(prefix + dir.chapters[which].id, start)
                    hint(getString(R.string.reader_bookmark_deleted))
                },
            ) { (which, at) ->
                if (which == chapterIndex) requestPage(at) else chapter(dir.chapters[which].id, at)
            }
            return
        }
        val marks = prefs.marks(book).toMutableList()
        if (marks.isEmpty()) {
            hint("在阅读菜单点“加书签”即可收藏这一页")
            return
        }
        swipeableListPanel(
            title = getString(R.string.reader_bookmarks),
            items = marks,
            activeIndex = marks.indexOf(current?.start),
            label = { start -> (start * 100L / book.length).toString() + "% · " + book.chapters[book.chapterAt(start)].name },
            keyOf = { it },
            deleteLabel = R.string.reader_bookmark_delete,
            onDelete = { start ->
                prefs.removeMark(book.id, start)
                hint(getString(R.string.reader_bookmark_deleted))
            },
        ) { requestPage(it) }
    }

    private fun appearance() {
        val fonts = listOf(11, 13, 15, 17, 19, 21, 24)
        val spacing = listOf("紧凑", "标准", "宽松")
        val indents = listOf("不缩进", "一格", "两格")
        val activeTheme = ReaderThemes.of(prefs.theme)
        WatchPanel(this, getText(R.string.reader_appearance)).apply {
            option("字体  " + readerFonts.shortName) { readerFonts.show() }
            option("字号  " + prefs.font) {
                showWatchChoice(R.string.reader_font, fonts.map(Int::toString), fonts.indexOf(prefs.font), true) {
                    prefs.font = fonts[it]
                    reflow()
                }
            }
            option("阅读亮度  " + ReaderBrightness.label(prefs.brightness)) { brightnessPanel() }
            option("行距  " + spacing[prefs.spacing]) {
                showWatchChoice(R.string.reader_line, spacing, prefs.spacing) { prefs.spacing = it; reflow() }
            }
            option("首行缩进  " + indents[prefs.indentCells]) {
                showWatchChoice(R.string.reader_indent, indents, prefs.indentCells) { prefs.indentCells = it; reflow() }
            }
            option("配色  " + activeTheme.name) { themePicker() }
            if (novel != null) {
                option("自动阅读速度  " + AUTO_LABELS[prefs.autoSpeed]) {
                    showWatchChoice(R.string.reader_auto_speed, AUTO_LABELS, prefs.autoSpeed, true) { prefs.autoSpeed = it }
                }
            }
            option(getString(R.string.reader_full_screen_tap) + "  " + if (prefs.fullScreenTap) "开" else "关") {
                toggleFullScreenTap()
            }
            option(if (prefs.simple) "显示标题和时间" else "隐藏标题和时间") {
                prefs.simple = !prefs.simple
                reflow()
            }
            show()
        }
    }

    private fun applyReadingBrightness(value: Int) {
        window.attributes = window.attributes.apply { screenBrightness = ReaderBrightness.windowValue(value) }
    }

    private fun brightnessPanel() {
        val panel = WatchPanel(this, "阅读亮度")
        var selected = prefs.brightness
        val systemLevel = runCatching {
            android.provider.Settings.System.getInt(contentResolver, android.provider.Settings.System.SCREEN_BRIGHTNESS)
        }.getOrDefault(-1)
        val label = TextView(this).apply {
            text = ReaderBrightness.label(selected)
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            textSize = 15f
        }
        val slider = SeekBar(this).apply {
            max = 100 - ReaderBrightness.MIN
            progress = ReaderBrightness.sliderValue(selected, systemLevel) - ReaderBrightness.MIN
            contentDescription = "阅读亮度"
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (!fromUser) return
                    selected = progress + ReaderBrightness.MIN
                    label.text = ReaderBrightness.label(selected)
                    // Preview on the dialog only. Pressing Back leaves the reader unchanged.
                    panel.window?.let { dialog ->
                        dialog.attributes = dialog.attributes.apply {
                            screenBrightness = ReaderBrightness.windowValue(selected)
                        }
                    }
                }
                override fun onStartTrackingTouch(bar: SeekBar?) = Unit
                override fun onStopTrackingTouch(bar: SeekBar?) = Unit
            })
        }
        fun save(value: Int) {
            prefs.brightness = value
            applyReadingBrightness(value)
            panel.dismiss()
        }
        panel.body(label)
        // Android 11 的 SeekBar 会忽略 minimumHeight，必须给轨道分配真实触摸高度。
        panel.body(LinearLayout(this).apply { addView(slider, -1, dp(42)) })
        panel.message("仅在阅读时生效", 11f)
        panel.actions("保存", "跟随系统", onDecline = { save(ReaderBrightness.SYSTEM) }) { save(selected) }
        panel.show()
    }

    private fun themePicker() {
        val selectedIndex = ReaderThemes.of(prefs.theme).index
        WatchPanel(this, getText(R.string.reader_tint)).apply {
            ReaderThemes.ALL.forEach { theme ->
                val checked = theme.index == selectedIndex
                val row = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    isFocusable = true
                    isClickable = true
                    isSelected = checked
                    setBackgroundResource(R.drawable.bg_menu_option)
                    setPadding(dp(8), dp(7), dp(9), dp(7))
                    minimumHeight = dp(44)
                }
                val swatch = TextView(context).apply {
                    text = "文"
                    gravity = Gravity.CENTER
                    textSize = 13f
                    typeface = Typeface.DEFAULT_BOLD
                    includeFontPadding = false
                    setTextColor(theme.bodyText)
                    background = GradientDrawable().apply {
                        cornerRadius = dp(7).toFloat()
                        setColor(theme.background)
                        setStroke(dp(1), theme.swatchStroke)
                    }
                }
                row.addView(swatch, LinearLayout.LayoutParams(dp(28), dp(28)))

                val labels = LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                }
                labels.addView(TextView(context).apply {
                    text = theme.name
                    textSize = 13f
                    typeface = if (checked) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                    includeFontPadding = false
                    setTextColor(ContextCompat.getColor(context, R.color.text_primary))
                })
                labels.addView(TextView(context).apply {
                    text = theme.summary
                    textSize = 10.5f
                    includeFontPadding = false
                    setTextColor(ContextCompat.getColor(context, R.color.watch_label))
                }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(2) })
                row.addView(labels, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(8) })

                if (checked) {
                    row.addView(ImageView(context).apply {
                        setImageResource(R.drawable.ic_menu_checked)
                        importantForAccessibility = android.view.View.IMPORTANT_FOR_ACCESSIBILITY_NO
                    }, LinearLayout.LayoutParams(dp(16), dp(16)).apply { marginStart = dp(4) })
                }
                row.setOnClickListener {
                    dismiss()
                    if (prefs.theme != theme.index) {
                        prefs.theme = theme.index
                        applyTheme(theme)
                        reflow()
                    }
                }
                val holder = LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    addView(row, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(4) })
                }
                body(holder)
            }
            show()
        }
    }

    private fun applyTheme(theme: ReaderTheme) {
        window.setBackgroundDrawable(ColorDrawable(theme.background))
        binding.root.setBackgroundColor(theme.background)
        binding.chapterTitle.setTextColor(theme.metaText)
        binding.toolbarClock.setTextColor(theme.metaText)
        binding.percent.setTextColor(theme.accentText)
        ImageViewCompat.setImageTintList(binding.readerBackIcon, ColorStateList.valueOf(theme.metaText))
        binding.readerHeader.background = RippleDrawable(
            ColorStateList.valueOf(ColorUtils.setAlphaComponent(theme.metaText, 52)),
            null,
            ColorDrawable(Color.WHITE),
        )
        binding.readerStatusBox.setBackgroundColor(theme.statusOverlay)
        binding.readerStatus.setTextColor(theme.statusText)
        binding.readerExitButton.setTextColor(theme.bodyText)
        binding.readerExitButton.background = RippleDrawable(
            ColorStateList.valueOf(ColorUtils.setAlphaComponent(theme.bodyText, 44)),
            GradientDrawable().apply {
                cornerRadius = dp(18).toFloat()
                setColor(theme.statusButtonBg)
                setStroke(dp(1), theme.statusButtonStroke)
            },
            null,
        )
        if (!WatchUi.isCompactWatch(this)) {
            window.statusBarColor = theme.background
            window.navigationBarColor = theme.background
        }
        WindowInsetsControllerCompat(window, window.decorView).apply {
            isAppearanceLightStatusBars = theme.lightBars
            isAppearanceLightNavigationBars = theme.lightBars
        }
    }

    private fun flushProgressOnExit() {
        toast?.cancel()
        if (scrollActive) current?.let { recordScrollProgress(it.start, true) }
        if (pendingUpload) latestCursor?.let { account.saveReadingCursor(owner, it, immediately = true) }
        pendingUpload = false
    }

    private fun exitReader(goShelf: Boolean = false) {
        if (isFinishing) return
        stopAuto()
        chapterLoad?.cancel()
        preparing?.cancel()
        warming?.cancel()
        manualSync?.cancel()
        flushProgressOnExit()
        if (goShelf) {
            startActivity(
                Intent(this, BookshelfActivity::class.java)
                    .putExtra("fromStore", intent.getBooleanExtra(FROM_STORE, false))
                    .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            )
        }
        finish()
    }

    override fun onStop() {
        readerFonts.closeTransfer()
        stopAuto()
        flushProgressOnExit()
        super.onStop()
    }

    private fun toggleFullScreenTap() {
        prefs.fullScreenTap = !prefs.fullScreenTap
        binding.scrollPage.fullScreenTap = prefs.fullScreenTap
        hint(
            getString(
                if (prefs.fullScreenTap) R.string.reader_full_screen_tap_on_hint
                else R.string.reader_full_screen_tap_off_hint,
            ),
        )
    }

    private fun configureScrollPage() {
        val sv = binding.scrollPage
        sv.fullScreenTap = prefs.fullScreenTap
        sv.onScrolled = { offset, percent -> onScrollMoved(offset, percent) }
        sv.onEdge = { scrollEdge(it) }
        sv.onMenu = { turn(0) }
        sv.onTouchDown = { autoScroll.onTouchDown() }
        sv.onTouchUp = { autoScroll.onTouchUp(SystemClock.uptimeMillis()) }
    }

    private fun leaveScroll() {
        if (!scrollActive && !binding.scrollPage.isVisible) return
        scrollActive = false
        stopAuto()
        binding.scrollPage.clear()
        binding.scrollPage.isVisible = false
        binding.page.isVisible = true
    }

    private fun showScroll(spec: PageSpec, offset: Int, lineFraction: Float) {
        val text = webText ?: return
        val dir = directory ?: return
        val theme = ReaderThemes.of(prefs.theme)
        scrollActive = true
        binding.page.page = null
        binding.page.isVisible = false
        binding.readerStatusBox.isVisible = false
        val last = chapterIndex >= dir.chapters.lastIndex
        val topHint = if (chapterIndex > 0) "下拉回到上一章" else null
        val bottomHint = when {
            preview -> "本章仅返回试读内容"
            last -> "已读完"
            else -> "继续上滑进入下一章"
        }
        val sv = binding.scrollPage
        sv.isVisible = true
        sv.setContent(text, spec, theme.metaText, topHint, bottomHint)
        autoScroll.onChapterShown(SystemClock.uptimeMillis())
        sv.scrollToOffset(offset, lineFraction)
        if (!prefs.scrollHintSeen) {
            prefs.scrollHintSeen = true
            showFirstReadingTip()
        } else if (beyondPreview) hint("云端进度在试读范围之外，已保留原进度")
    }

    private fun onScrollMoved(offset: Int, percent: Int) {
        val dir = directory ?: return
        val layout = binding.scrollPage.currentLayout ?: return
        if (chapterIndex !in dir.chapters.indices) return
        current = PrintedPage(offset, (offset + 1).coerceAtMost(book.length), layout, 0, 0)
        val title = dir.chapters[chapterIndex].title
        if (binding.chapterTitle.text.toString() != title) binding.chapterTitle.text = title
        val location = "${chapterIndex + 1}/${dir.chapters.size}"
        val progress = if (preview) "试读 · $location" else "$location · $percent%"
        if (binding.percent.text.toString() != progress) binding.percent.text = progress
        recordScrollProgress(offset, false)
    }

    private fun recordScrollProgress(offset: Int, force: Boolean) {
        val dir = directory ?: return
        if (chapterIndex !in dir.chapters.indices || isDestroyed) return
        val selected = dir.chapters[chapterIndex]
        val now = System.currentTimeMillis()
        val rate = offset.toDouble() / fullLength.coerceAtLeast(1)
        val cursor = ReadingCursor(dir.book, selected.id, selected.title, rate,
            (chapterIndex + rate) / dir.chapters.size, now)
        latestCursor = cursor
        pendingUpload = !preview && !isFinishing
        if (!force && now - lastScrollSave < 1500L) return
        lastScrollSave = now
        if (!beyondPreview) online.save(NovelShelf.Entry(dir.book, selected.id, selected.title, offset, now,
            online.entry(dir.book).pinned))
        if (pendingUpload) account.saveReadingCursor(owner, cursor, immediately = false)
    }

    private fun scrollEdge(direction: Int) {
        if (chapterLoad?.isActive == true) return
        val dir = directory ?: return
        when {
            direction < 0 && chapterIndex > 0 ->
                chapter(dir.chapters[chapterIndex - 1].id, lastPage = true)
            direction < 0 -> hint("已到第一章开头")
            preview -> {
                stopAuto()
                previewEnd()
            }
            chapterIndex < dir.chapters.lastIndex -> chapter(dir.chapters[chapterIndex + 1].id)
            else -> {
                stopAuto()
                hint("已读完本书")
            }
        }
    }

    private fun startAuto() {
        if (novel == null || directory == null) return
        if (!prefs.scroll) {
            prefs.scroll = true
            typesetter = null
            reflow()
        }
        if (!scrollActive) return
        autoScroll.start(SystemClock.uptimeMillis(), System.nanoTime())
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        Choreographer.getInstance().removeFrameCallback(autoFrame)
        Choreographer.getInstance().postFrameCallback(autoFrame)
        val pauseTip = if (prefs.fullScreenTap) "长按或点底部进度暂停并打开菜单" else "点屏幕中间暂停并打开菜单"
        hint("自动阅读 · " + AUTO_LABELS[prefs.autoSpeed] + " · " + pauseTip)
    }

    private fun stopAuto() {
        if (!autoScroll.stop()) return
        Choreographer.getInstance().removeFrameCallback(autoFrame)
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    override fun onDestroy() {
        stopAuto()
        super.onDestroy()
    }

    private fun dp(value: Int) = WatchUi.dp(this, value.toFloat())

    companion object {
        internal const val ID = "book"
        private val AUTO_SPEEDS_DP = floatArrayOf(6f, 10f, 15f, 22f, 32f)
        private val AUTO_LABELS = listOf("很慢", "慢", "中速", "快", "很快")
        internal const val ONLINE = "online"
        internal const val CHAPTER = "chapter"
        internal const val FROM_STORE = "from_store"
        internal const val FROM_DRAMA = "from_drama"
        private const val MAX_READING_SESSION_SECONDS = 6 * 60 * 60L
    }
}
