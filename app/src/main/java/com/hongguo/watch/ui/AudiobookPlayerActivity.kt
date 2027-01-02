package com.hongguo.watch.ui

import android.Manifest
import android.content.pm.PackageManager
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.widget.SeekBar
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import androidx.core.view.updateLayoutParams
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.hongguo.watch.HongguoWatchApp
import com.hongguo.watch.R
import com.hongguo.watch.audio.AudiobookPlaybackController
import com.hongguo.watch.audio.AudiobookPlaybackState
import com.hongguo.watch.audio.AudiobookSleepMode
import com.hongguo.watch.data.audio.AudiobookBookmark
import com.hongguo.watch.data.audio.AudiobookBookmarkStore
import com.hongguo.watch.databinding.ActivityAudiobookPlayerBinding
import kotlinx.coroutines.launch
import java.util.Locale

/**
 * 手表专属有声书播放器：支持息屏后台连播、±15s 跳转、倍速、定时关闭、实时切音色与章节跳转。
 * 按返回键保持后台播放，长按播放键或通知栏「停止」可彻底结束播放服务。
 */
class AudiobookPlayerActivity : WatchDisplayActivity() {
    private lateinit var binding: ActivityAudiobookPlayerBinding
    private lateinit var toolbarClock: WatchToolbarClock

    private val container get() = (application as HongguoWatchApp).container
    private val controller get() = container.audiobookPlayer
    private val bookmarkStore by lazy { AudiobookBookmarkStore(applicationContext) }

    private var userScrubbing = false
    private var lastCoverUrl = ""
    private var lastPlayIconRes = -1

    private val requestPostNotifications = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted && controller.state.value.hasActiveSession) {
            com.hongguo.watch.audio.AudiobookPlaybackService.startOrUpdate(this)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityAudiobookPlayerBinding.inflate(layoutInflater)
        setContentView(binding.root)
        if (WatchUi.isCompactWatch(this)) WatchUi.applyImmersive(this)
        toolbarClock = WatchToolbarClock(this, binding.toolbarClock)
        WatchUi.applySafePadding(
            binding.audioPlayerRoot,
            topChrome = binding.audioPlayerToolbar,
            bottomChrome = binding.audioPlayerBottomTools,
        )
        if (WatchUi.useCompactRoundLayout(this)) {
            val coverSize = WatchUi.dp(this, 36f)
            binding.playerCover.updateLayoutParams {
                width = coverSize
                height = coverSize
            }
        }

        volumeControlStream = AudioManager.STREAM_MUSIC
        binding.volumeButton.setOnClickListener { showAudiobookVolume() }
        binding.backButton.setOnClickListener { finish() }
        binding.playPauseButton.setOnClickListener { controller.togglePlayPause() }
        binding.playPauseButton.setOnLongClickListener {
            controller.stopAndClear()
            finish()
            true
        }
        binding.prevChapterButton.setOnClickListener {
            if (!controller.previousChapter()) {
                Toast.makeText(this, "已是第一章", Toast.LENGTH_SHORT).show()
            }
        }
        binding.nextChapterButton.setOnClickListener {
            if (!controller.nextChapter()) {
                Toast.makeText(this, "已是最后一章", Toast.LENGTH_SHORT).show()
            }
        }
        binding.rewind15Button.setOnClickListener { controller.seekBy(-15_000L) }
        binding.forward15Button.setOnClickListener { controller.seekBy(15_000L) }
        binding.speedButton.setOnClickListener { openSpeedPanel() }
        binding.sleepButton.setOnClickListener { openSleepPanel() }
        binding.chaptersButton.setOnClickListener { openChaptersPanel() }
        binding.toneSwitchButton.setOnClickListener { openTonePanel() }
        binding.bookmarkButton.setOnClickListener { openBookmarksPanel() }
        maybeRequestAudioNotificationPermission()

        binding.playerSeekBar.setOnSeekBarChangeListener(
            object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (!fromUser) return
                    val dur = controller.state.value.durationMs
                    if (dur > 0L) {
                        binding.playerPositionText.text = formatTime(dur * progress / 1000L)
                    }
                }

                override fun onStartTrackingTouch(seekBar: SeekBar?) {
                    userScrubbing = true
                }

                override fun onStopTrackingTouch(seekBar: SeekBar?) {
                    userScrubbing = false
                    val dur = controller.state.value.durationMs
                    val p = seekBar?.progress ?: 0
                    if (dur > 0L) {
                        controller.seekTo(dur * p / 1000L)
                    }
                }
            },
        )

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                controller.state.collect { state ->
                    renderState(state)
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        controller.registerProgressUiObserver()
    }

    override fun onResume() {
        super.onResume()
        toolbarClock.refresh()
    }

    override fun onStop() {
        controller.unregisterProgressUiObserver()
        super.onStop()
    }

    private fun renderState(state: AudiobookPlaybackState) {
        val book = state.book
        val chapter = state.currentChapter
        if (book == null || chapter == null) {
            binding.playerChapterTitle.setText(R.string.audiobook_player_title)
            binding.playerBookSubtitle.text = ""
            return
        }
        binding.playerHeaderTitle.text = book.title
        if (book.cover != lastCoverUrl) {
            lastCoverUrl = book.cover
            binding.playerCover.loadCoverFast(book.cover, width = 140, height = 140, radiusDp = 8f)
        }
        binding.playerChapterTitle.text = chapter.title
        val sourceTag = if (state.fromCache) {
            getString(R.string.audiobook_source_cache) + " · " + state.currentToneLabel
        } else {
            state.currentToneLabel
        }
        binding.playerBookSubtitle.text = "${chapter.index}/${state.chapters.size} · $sourceTag"

        if (state.errorMessage.isNotBlank()) {
            binding.playerStatusText.isVisible = true
            binding.playerStatusText.text = state.errorMessage
        } else {
            binding.playerStatusText.isVisible = false
        }

        binding.playLoadingSpinner.isVisible = state.isLoading
        val playIconRes = when {
            state.isLoading -> 0
            state.playbackRequested -> R.drawable.ic_pause
            else -> R.drawable.ic_play
        }
        if (playIconRes != lastPlayIconRes) {
            lastPlayIconRes = playIconRes
            binding.playPauseButton.setImageResource(playIconRes)
        }
        binding.playPauseButton.contentDescription = getString(
            if (state.playbackRequested) R.string.audiobook_action_pause else R.string.audiobook_action_play,
        )

        binding.prevChapterButton.alpha = if (state.currentIndex > 0) 1f else 0.4f
        binding.nextChapterButton.alpha = if (state.currentIndex + 1 < state.chapters.size) 1f else 0.4f

        val dur = state.durationMs.coerceAtLeast(0L)
        val pos = state.positionMs.coerceIn(0L, if (dur > 0L) dur else Long.MAX_VALUE)
        if (!userScrubbing) {
            binding.playerPositionText.text = formatTime(pos)
            binding.playerSeekBar.progress = if (dur > 0L) ((pos * 1000L) / dur).toInt().coerceIn(0, 1000) else 0
        }
        binding.playerDurationText.text = formatTime(dur)

        binding.speedButton.text = formatSpeed(state.speed)
        binding.sleepButton.text = when (state.sleepMode) {
            AudiobookSleepMode.OFF -> getString(R.string.audiobook_sleep_button)
            AudiobookSleepMode.END_OF_CHAPTER -> getString(R.string.audiobook_sleep_chip_chapter)
            else -> {
                val remainMin = ((state.sleepDeadlineMs - System.currentTimeMillis()).coerceAtLeast(60_000L) / 60_000L).toInt()
                getString(R.string.audiobook_sleep_chip_min, remainMin.coerceAtLeast(1))
            }
        }
    }

    private fun openSpeedPanel() {
        val current = controller.state.value.speed
        val options = AudiobookPlaybackController.SPEED_OPTIONS
        val labels = options.map { formatSpeed(it) }
        val checked = options.indexOfFirst { kotlin.math.abs(it - current) < 0.05f }.coerceAtLeast(0)
        WatchPanel(this, getText(R.string.audiobook_speed_panel_title)).apply {
            choices(labels, checked = checked, allowPairs = true) { idx ->
                options.getOrNull(idx)?.let { controller.setSpeed(it) }
            }
            show()
        }
    }

    private fun openSleepPanel() {
        val modes = listOf(
            AudiobookSleepMode.OFF to getText(R.string.audiobook_sleep_off),
            AudiobookSleepMode.END_OF_CHAPTER to getText(R.string.audiobook_sleep_chapter),
            AudiobookSleepMode.MIN_15 to getText(R.string.audiobook_sleep_15),
            AudiobookSleepMode.MIN_30 to getText(R.string.audiobook_sleep_30),
            AudiobookSleepMode.MIN_60 to getText(R.string.audiobook_sleep_60),
        )
        val checked = modes.indexOfFirst { it.first == controller.state.value.sleepMode }.coerceAtLeast(0)
        WatchPanel(this, getText(R.string.audiobook_sleep_panel_title)).apply {
            choices(modes.map { it.second }, checked = checked, allowPairs = false) { idx ->
                modes.getOrNull(idx)?.first?.let { controller.setSleepMode(it) }
            }
            show()
        }
    }

    private fun openChaptersPanel() {
        val state = controller.state.value
        if (state.chapters.isEmpty()) return
        chapterDirectory(state.chapters.size, state.currentIndex,
            label = { state.chapters[it].let { c ->
                if (c.title.trimStart().startsWith("第")) c.title else "${c.index}. ${c.title}"
            } },
        ) { index ->
            val current = controller.state.value
            if (current.book?.id == state.book?.id) {
                val id = state.chapters[index].id
                current.chapters.indexOfFirst { it.id == id }.takeIf { it >= 0 }?.let(controller::playChapterAt)
            }
        }
    }

    private fun openTonePanel() {
        val state = controller.state.value
        val tones = state.tones
        if (tones.isEmpty()) {
            Toast.makeText(this, R.string.audiobook_tone_empty, Toast.LENGTH_SHORT).show()
            return
        }
        val labels = tones.map { t ->
            if (t.description.isNotBlank()) "${t.title} · ${t.description}" else t.title
        }
        val checked = tones.indexOfFirst { it.toneId == state.currentToneId }.coerceAtLeast(0)
        WatchPanel(this, getText(R.string.audiobook_tone_panel_title)).apply {
            choices(labels, checked = checked, allowPairs = false) { idx ->
                tones.getOrNull(idx)?.let { controller.setTone(it.toneId) }
            }
            show()
        }
    }

    private fun openBookmarksPanel() {
        val state = controller.state.value
        val book = state.book
        if (book == null) {
            Toast.makeText(this, R.string.audiobook_bookmark_unavailable, Toast.LENGTH_SHORT).show()
            return
        }
        val marks = bookmarkStore.forBook(book.id)
        WatchPanel(this, getString(R.string.audiobook_bookmark_title)).apply {
            option(getString(R.string.audiobook_bookmark_add)) { addBookmark() }
            if (marks.isEmpty()) {
                message(getString(R.string.audiobook_bookmark_empty), 11f)
            } else {
                message(getString(R.string.audiobook_bookmark_hint), 10.5f)
                marks.forEach { mark ->
                    option(bookmarkLabel(mark)) { jumpToBookmark(mark) }
                }
                option(getString(R.string.audiobook_bookmark_clear)) {
                    confirmClearBookmarks(book.id, marks.size)
                }
            }
            show()
        }
    }

    private fun addBookmark() {
        val state = controller.state.value
        val book = state.book
        val chapter = state.currentChapter
        if (book == null || chapter == null) {
            Toast.makeText(this, R.string.audiobook_bookmark_unavailable, Toast.LENGTH_SHORT).show()
            return
        }
        val position = state.positionMs.coerceAtLeast(0L)
        bookmarkStore.add(
            AudiobookBookmark(
                bookId = book.id,
                chapterId = chapter.id,
                chapterIndex = state.currentIndex.coerceAtLeast(0),
                chapterTitle = chapter.title,
                positionMs = position,
                createdAtMs = System.currentTimeMillis(),
            ),
        )
        Toast.makeText(
            this,
            getString(R.string.audiobook_bookmark_added, formatTime(position)),
            Toast.LENGTH_SHORT,
        ).show()
    }

    private fun jumpToBookmark(mark: AudiobookBookmark) {
        val state = controller.state.value
        if (state.book?.id != mark.bookId) {
            Toast.makeText(this, R.string.audiobook_bookmark_unavailable, Toast.LENGTH_SHORT).show()
            return
        }
        val index = state.chapters.indexOfFirst { it.id == mark.chapterId }
            .takeIf { it >= 0 }
            ?: mark.chapterIndex
        if (index !in state.chapters.indices) {
            Toast.makeText(this, R.string.audiobook_bookmark_unavailable, Toast.LENGTH_SHORT).show()
            return
        }
        controller.playChapterFrom(index, mark.positionMs)
    }

    private fun confirmClearBookmarks(bookId: String, count: Int) {
        WatchPanel(this, getString(R.string.audiobook_bookmark_title)).apply {
            message(getString(R.string.audiobook_bookmark_clear_message, count), 11f)
            confirm(getString(R.string.audiobook_bookmark_clear)) {
                bookmarkStore.clearBook(bookId)
                Toast.makeText(
                    this@AudiobookPlayerActivity,
                    R.string.audiobook_bookmark_cleared,
                    Toast.LENGTH_SHORT,
                ).show()
            }
            show()
        }
    }

    private fun bookmarkLabel(mark: AudiobookBookmark): String {
        val raw = mark.chapterTitle.trim().ifBlank { "第 ${mark.chapterIndex + 1} 章" }
        val title = if (raw.length > 14) raw.take(14) + "…" else raw
        return "$title · ${formatTime(mark.positionMs)}"
    }

    private fun formatSpeed(speed: Float): String =
        if (speed == speed.toInt().toFloat()) "${speed.toInt()}.0x" else "${speed}x"

    private fun maybeRequestAudioNotificationPermission() {
        if (promptedMediaNotificationPermission) return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) {
            return
        }
        promptedMediaNotificationPermission = true
        requestPostNotifications.launch(Manifest.permission.POST_NOTIFICATIONS)
    }

    private fun formatTime(ms: Long): String {
        val totalSec = (ms / 1000L).coerceAtLeast(0L)
        val m = totalSec / 60L
        val s = totalSec % 60L
        return String.format(Locale.US, "%02d:%02d", m, s)
    }

    companion object {
        private var promptedMediaNotificationPermission = false
    }
}
