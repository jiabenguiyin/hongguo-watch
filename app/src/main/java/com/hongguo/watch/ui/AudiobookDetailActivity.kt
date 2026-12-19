package com.hongguo.watch.ui

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.util.TypedValue
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.hongguo.watch.HongguoWatchApp
import com.hongguo.watch.R
import com.hongguo.watch.data.audio.AudiobookHistoryEntry
import com.hongguo.watch.data.model.Audiobook
import com.hongguo.watch.data.model.AudiobookChapter
import com.hongguo.watch.data.model.AudiobookDetail
import com.hongguo.watch.data.model.AudiobookTone
import com.hongguo.watch.databinding.ActivityAudiobookDetailBinding
import com.hongguo.watch.databinding.ItemAudiobookChapterBinding
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 有声书详情页：支持真人主播 / AI 多音色切换、章节分段选章、断点续听与离线缓存（自动走本机或外置 TF 卡）。
 */
class AudiobookDetailActivity : WatchDisplayActivity() {
    private lateinit var binding: ActivityAudiobookDetailBinding
    private lateinit var toolbarClock: WatchToolbarClock

    private val container get() = (application as HongguoWatchApp).container
    private val repo get() = container.repository

    private var bookId: String = ""
    private var initialBook: Audiobook? = null
    private var detail: AudiobookDetail? = null
    private var selectedToneId: Long = 0L
    private var descending: Boolean = false
    private var currentSegment: Int = 0
    private var cachedChapterIds: Set<String> = emptySet()
    private var historyEntry: AudiobookHistoryEntry? = null
    private var abstractExpanded: Boolean = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityAudiobookDetailBinding.inflate(layoutInflater)
        setContentView(binding.root)
        if (WatchUi.isCompactWatch(this)) WatchUi.applyImmersive(this)
        toolbarClock = WatchToolbarClock(this, binding.toolbarClock)
        WatchUi.applySafePadding(
            binding.audioDetailRoot,
            topChrome = binding.audioDetailToolbar,
            scrollBodies = listOf(binding.audioDetailScroll),
        )
        binding.audioDetailScroll.useWatchScroll(binding.audioDetailRoot)
        binding.audioDetailScroll.useRectangularScroll()

        bookId = intent.getStringExtra(EXTRA_BOOK_ID).orEmpty().trim()
        if (bookId.isEmpty()) {
            finish()
            return
        }
        initialBook = Audiobook(
            id = bookId,
            title = intent.getStringExtra(EXTRA_TITLE).orEmpty(),
            cover = intent.getStringExtra(EXTRA_COVER).orEmpty(),
            author = intent.getStringExtra(EXTRA_AUTHOR).orEmpty(),
            abstractText = intent.getStringExtra(EXTRA_ABSTRACT).orEmpty(),
            chapterCount = intent.getIntExtra(EXTRA_CHAPTER_COUNT, 0),
            score = intent.getStringExtra(EXTRA_SCORE).orEmpty(),
            listenCountText = intent.getStringExtra(EXTRA_LISTEN_COUNT).orEmpty(),
            isHumanNarrated = intent.getBooleanExtra(EXTRA_IS_HUMAN, false),
        )

        binding.backButton.setOnClickListener { finish() }
        binding.listenNowButton.setOnClickListener { startPrimaryListen() }
        binding.toneButton.setOnClickListener { openTonePicker() }
        binding.downloadButton.setOnClickListener { openDownloadPanel() }
        binding.downloadProgressBanner.setOnClickListener {
            container.audiobookCache.cancelDownload()
            Toast.makeText(this, R.string.download_cancel, Toast.LENGTH_SHORT).show()
        }
        binding.chapterOrderToggle.setOnClickListener {
            descending = !descending
            currentSegment = 0
            binding.chapterOrderToggle.setText(
                if (descending) R.string.episode_order_desc else R.string.episode_order_asc,
            )
            renderChapters()
        }
        binding.bookAbstract.setOnClickListener {
            abstractExpanded = !abstractExpanded
            binding.bookAbstract.maxLines = if (abstractExpanded) 18 else 3
        }
        binding.detailError.setOnClickListener { loadDetail() }

        initialBook?.let { bindHeader(it) }
        observeLiveState()
        loadDetail()
    }

    override fun onResume() {
        super.onResume()
        toolbarClock.refresh()
        refreshLocalMeta()
    }

    private fun observeLiveState() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    container.audiobookCache.progress.collect { progress ->
                        val mine = progress.active && progress.bookId == bookId
                        binding.downloadProgressBanner.isVisible = mine
                        if (mine) {
                            binding.downloadProgressBanner.text = getString(
                                R.string.audiobook_cache_progress,
                                progress.doneCount,
                                progress.totalCount,
                            )
                        }
                    }
                }
                launch {
                    container.audiobookCache.revision.collect {
                        refreshLocalMeta()
                    }
                }
                launch {
                    container.audiobookPlayer.state.collect { st ->
                        if (st.book?.id == bookId) {
                            if (st.currentToneId != selectedToneId && detail != null) {
                                selectedToneId = st.currentToneId
                                updateToneButtonLabel()
                            }
                            renderChapters()
                        }
                    }
                }
            }
        }
    }

    private fun refreshLocalMeta() {
        lifecycleScope.launch {
            val (hist, cached) = withContext(Dispatchers.IO) {
                container.audiobookHistory.get(bookId) to container.audiobookCache.cachedChapterIds(bookId)
            }
            historyEntry = hist
            cachedChapterIds = cached
            if (hist != null && detail == null) {
                selectedToneId = hist.toneId
            }
            updateActionLabels()
            if (detail != null) renderChapters()
        }
    }

    private fun loadDetail() {
        binding.detailLoading.isVisible = true
        binding.detailError.isVisible = false
        lifecycleScope.launch {
            try {
                val (hist, cached) = withContext(Dispatchers.IO) {
                    container.audiobookHistory.get(bookId) to container.audiobookCache.cachedChapterIds(bookId)
                }
                historyEntry = hist
                cachedChapterIds = cached

                val loaded = try {
                    repo.audiobookDetail(bookId, knownBook = initialBook)
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    // 断网离线兜底：若本地有缓存章节，直接用离线章节列表打开！
                    val offlineGroup = withContext(Dispatchers.IO) {
                        container.audiobookCache.listGroups().firstOrNull { it.book.id == bookId }
                    }
                    if (offlineGroup != null && offlineGroup.chapters.isNotEmpty()) {
                        AudiobookDetail(
                            book = initialBook?.copy(chapterCount = offlineGroup.chapters.size) ?: offlineGroup.book,
                            tones = emptyList(),
                            defaultToneId = offlineGroup.chapters.first().toneId,
                            chapters = offlineGroup.chapters.map { c ->
                                AudiobookChapter(
                                    id = c.chapterId,
                                    index = c.chapterIndex,
                                    title = c.chapterTitle,
                                    bookId = c.bookId,
                                )
                            },
                        )
                    } else {
                        throw e
                    }
                }
                if (isFinishing || isDestroyed) return@launch
                detail = loaded
                selectedToneId = when {
                    container.audiobookPlayer.state.value.book?.id == bookId ->
                        container.audiobookPlayer.state.value.currentToneId
                    hist != null && (loaded.tones.isEmpty() || loaded.tones.any { it.toneId == hist.toneId }) ->
                        hist.toneId
                    else -> loaded.defaultToneId
                }
                bindHeader(loaded.book)
                updateActionLabels()
                // 若有续听记录，自动切到该章所在分段
                val resumeIdx = hist?.let { h ->
                    loaded.chapters.indexOfFirst { it.id == h.chapterId }
                }?.takeIf { it >= 0 } ?: 0
                currentSegment = resumeIdx / SEGMENT_SIZE
                renderChapters()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (isFinishing || isDestroyed) return@launch
                binding.detailError.isVisible = true
                binding.detailError.text = e.message.orEmpty().ifBlank { getString(R.string.watch_unavailable) }
            } finally {
                binding.detailLoading.isVisible = false
            }
        }
    }

    private fun bindHeader(book: Audiobook) {
        binding.bookCover.loadCoverFast(book.cover, width = 160, height = 160, radiusDp = 10f)
        binding.bookTitle.text = book.title.ifBlank { getString(R.string.audiobook_detail_title) }
        val authorText = book.author.trim()
        binding.bookAuthor.isVisible = authorText.isNotBlank()
        binding.bookAuthor.text = authorText
        val metaParts = buildList {
            if (book.score.isNotBlank()) add("${book.score}分")
            if (book.chapterCount > 0) add("共${book.chapterCount}章")
            if (book.listenCountText.isNotBlank()) add(book.listenCountText)
        }
        binding.bookMeta.text = metaParts.joinToString(" · ")
        binding.bookMeta.isVisible = metaParts.isNotEmpty()
        if (book.abstractText.isNotBlank()) {
            binding.bookAbstract.isVisible = true
            binding.bookAbstract.text = getString(R.string.synopsis_label, book.abstractText)
        } else {
            binding.bookAbstract.isVisible = false
        }
        binding.chapterSectionTitle.text = if (book.chapterCount > 0) {
            getString(R.string.audiobook_chapters_count, book.chapterCount)
        } else {
            getString(R.string.audiobook_chapters_header)
        }
    }

    private fun updateActionLabels() {
        val hist = historyEntry
        binding.listenNowButton.text = if (hist != null && hist.chapterIndex > 0) {
            getString(R.string.audiobook_resume_chapter, hist.chapterIndex)
        } else {
            getString(R.string.audiobook_listen_now)
        }
        updateToneButtonLabel()
        binding.downloadButton.text = if (cachedChapterIds.isNotEmpty()) {
            getString(R.string.audiobook_cache_count, cachedChapterIds.size)
        } else {
            getString(R.string.audiobook_cache_button)
        }
    }

    private fun updateToneButtonLabel() {
        val tones = detail?.tones.orEmpty()
        val chosen = tones.firstOrNull { it.toneId == selectedToneId }
        binding.toneButton.text = if (chosen != null) {
            getString(R.string.audiobook_tone_named, chosen.title)
        } else {
            getString(R.string.audiobook_tone_button)
        }
    }

    private fun renderChapters() {
        val d = detail ?: return
        val ordered = if (descending) d.chapters.reversed() else d.chapters
        val segCount = ((ordered.size + SEGMENT_SIZE - 1) / SEGMENT_SIZE).coerceAtLeast(1)
        currentSegment = currentSegment.coerceIn(0, segCount - 1)

        // 分段芯片（超过 50 章显示）
        binding.chapterRangeRow.removeAllViews()
        binding.chapterRangeScroll.isVisible = segCount > 1
        if (segCount > 1) {
            val padH = WatchUi.dp(this, 8f)
            val gap = WatchUi.dp(this, 5f)
            val selectedColor = ContextCompat.getColor(this, R.color.accent)
            val idleColor = ContextCompat.getColor(this, R.color.text_secondary)
            for (seg in 0 until segCount) {
                val startIdx = seg * SEGMENT_SIZE
                val endIdx = minOf(ordered.size, startIdx + SEGMENT_SIZE) - 1
                val firstNum = ordered[startIdx].index
                val lastNum = ordered[endIdx].index
                val selected = seg == currentSegment
                val chip = TextView(this).apply {
                    text = "$firstNum–$lastNum"
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
                    setPadding(padH, WatchUi.dp(this@AudiobookDetailActivity, 4f), padH, WatchUi.dp(this@AudiobookDetailActivity, 4f))
                    setTextColor(if (selected) selectedColor else idleColor)
                    paint.isFakeBoldText = selected
                    background = ContextCompat.getDrawable(this@AudiobookDetailActivity, R.drawable.bg_home_sub_chip)
                    isSelected = selected
                    minHeight = WatchUi.dp(this@AudiobookDetailActivity, 26f)
                    gravity = Gravity.CENTER
                    includeFontPadding = false
                    setOnClickListener {
                        if (currentSegment != seg) {
                            currentSegment = seg
                            renderChapters()
                        }
                    }
                }
                binding.chapterRangeRow.addView(
                    chip,
                    LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply { marginEnd = gap },
                )
            }
        }

        val start = currentSegment * SEGMENT_SIZE
        val slice = ordered.subList(start, minOf(ordered.size, start + SEGMENT_SIZE))
        val activeChapterId = container.audiobookPlayer.state.value
            .takeIf { it.book?.id == bookId }
            ?.currentChapter?.id
            ?: historyEntry?.chapterId
        val accent = ContextCompat.getColor(this, R.color.accent)
        val primary = ContextCompat.getColor(this, R.color.text_primary)
        val teal = ContextCompat.getColor(this, R.color.watch_teal)

        val listRoot = binding.chapterListContainer
        listRoot.removeAllViews()
        val inflater = LayoutInflater.from(this)
        for (chapter in slice) {
            val rowBinding = ItemAudiobookChapterBinding.inflate(inflater, listRoot, false)
            val isActive = chapter.id == activeChapterId
            val isCached = chapter.id in cachedChapterIds
            rowBinding.chapterIndex.text = chapter.index.toString()
            rowBinding.chapterIndex.setTextColor(if (isActive) accent else ContextCompat.getColor(this, R.color.text_secondary))
            rowBinding.chapterTitle.text = chapter.title
            rowBinding.chapterTitle.setTextColor(if (isActive) accent else primary)
            rowBinding.chapterTitle.paint.isFakeBoldText = isActive
            when {
                isActive -> {
                    rowBinding.chapterTag.isVisible = true
                    rowBinding.chapterTag.setText(R.string.audiobook_chapter_playing)
                    rowBinding.chapterTag.setTextColor(accent)
                }
                isCached -> {
                    rowBinding.chapterTag.isVisible = true
                    rowBinding.chapterTag.setText(R.string.audiobook_chapter_cached)
                    rowBinding.chapterTag.setTextColor(teal)
                }
                else -> rowBinding.chapterTag.isVisible = false
            }
            val origIndex = d.chapters.indexOfFirst { it.id == chapter.id }.coerceAtLeast(0)
            rowBinding.root.setOnClickListener { openPlayerAt(origIndex, resumePositionMs = 0L) }
            listRoot.addView(rowBinding.root)
        }
    }

    private fun startPrimaryListen() {
        val d = detail ?: return
        val hist = historyEntry
        val idx = hist?.let { h -> d.chapters.indexOfFirst { it.id == h.chapterId } }
            ?.takeIf { it >= 0 }
            ?: 0
        val pos = if (hist != null && d.chapters.getOrNull(idx)?.id == hist.chapterId) {
            hist.positionMs
        } else {
            0L
        }
        openPlayerAt(idx, resumePositionMs = pos)
    }

    private fun openPlayerAt(chapterIndex: Int, resumePositionMs: Long) {
        val d = detail ?: return
        container.audiobookPlayer.playBook(
            book = d.book,
            chapters = d.chapters,
            startIndex = chapterIndex,
            tones = d.tones,
            toneId = selectedToneId,
            startPositionMs = resumePositionMs,
        )
        startActivity(Intent(this, AudiobookPlayerActivity::class.java))
    }

    private fun openTonePicker() {
        val tones: List<AudiobookTone> = detail?.tones.orEmpty()
        if (tones.isEmpty()) {
            Toast.makeText(this, R.string.audiobook_tone_empty, Toast.LENGTH_SHORT).show()
            return
        }
        val labels = tones.map { t ->
            if (t.description.isNotBlank()) "${t.title} · ${t.description}" else t.title
        }
        val checked = tones.indexOfFirst { it.toneId == selectedToneId }.coerceAtLeast(0)
        WatchPanel(this, getText(R.string.audiobook_tone_panel_title)).apply {
            choices(labels, checked = checked, allowPairs = false) { picked ->
                val chosen = tones.getOrNull(picked) ?: return@choices
                selectedToneId = chosen.toneId
                updateToneButtonLabel()
                if (container.audiobookPlayer.state.value.book?.id == bookId) {
                    container.audiobookPlayer.setTone(chosen.toneId)
                }
            }
            show()
        }
    }

    private fun openDownloadPanel() {
        val d = detail ?: return
        val startIdx = historyEntry?.let { h ->
            d.chapters.indexOfFirst { it.id == h.chapterId }
        }?.takeIf { it >= 0 } ?: 0

        WatchPanel(this, getText(R.string.audiobook_cache_panel_title)).apply {
            option(getText(R.string.audiobook_cache_current)) {
                queueBatch(d, d.chapters.subList(startIdx, minOf(d.chapters.size, startIdx + 1)))
            }
            option(getText(R.string.audiobook_cache_next_10)) {
                queueBatch(d, d.chapters.subList(startIdx, minOf(d.chapters.size, startIdx + 10)))
            }
            option(getText(R.string.audiobook_cache_next_30)) {
                queueBatch(d, d.chapters.subList(startIdx, minOf(d.chapters.size, startIdx + 30)))
            }
            if (cachedChapterIds.isNotEmpty()) {
                option(getText(R.string.audiobook_cache_clear_book)) {
                    lifecycleScope.launch(Dispatchers.IO) {
                        container.audiobookCache.removeBook(bookId)
                    }
                    Toast.makeText(this@AudiobookDetailActivity, R.string.audiobook_cache_cleared, Toast.LENGTH_SHORT).show()
                }
            }
            show()
        }
    }

    private fun queueBatch(d: AudiobookDetail, chapters: List<AudiobookChapter>) {
        val queued = container.audiobookCache.enqueueDownload(
            book = d.book,
            chapters = chapters,
            toneId = selectedToneId,
        )
        if (queued == 0) {
            Toast.makeText(this, R.string.audiobook_cache_already_done, Toast.LENGTH_SHORT).show()
        } else {
            Toast.makeText(this, getString(R.string.audiobook_cache_queued, queued), Toast.LENGTH_SHORT).show()
        }
    }

    companion object {
        private const val EXTRA_BOOK_ID = "book_id"
        private const val EXTRA_TITLE = "title"
        private const val EXTRA_COVER = "cover"
        private const val EXTRA_AUTHOR = "author"
        private const val EXTRA_ABSTRACT = "abstract"
        private const val EXTRA_CHAPTER_COUNT = "chapter_count"
        private const val EXTRA_SCORE = "score"
        private const val EXTRA_LISTEN_COUNT = "listen_count"
        private const val EXTRA_IS_HUMAN = "is_human"
        private const val SEGMENT_SIZE = 50

        fun open(context: Context, book: Audiobook) {
            context.startActivity(
                Intent(context, AudiobookDetailActivity::class.java).apply {
                    putExtra(EXTRA_BOOK_ID, book.id)
                    putExtra(EXTRA_TITLE, book.title)
                    putExtra(EXTRA_COVER, book.cover)
                    putExtra(EXTRA_AUTHOR, book.author)
                    putExtra(EXTRA_ABSTRACT, book.abstractText)
                    putExtra(EXTRA_CHAPTER_COUNT, book.chapterCount)
                    putExtra(EXTRA_SCORE, book.score)
                    putExtra(EXTRA_LISTEN_COUNT, book.listenCountText)
                    putExtra(EXTRA_IS_HUMAN, book.isHumanNarrated)
                },
            )
        }
    }
}
