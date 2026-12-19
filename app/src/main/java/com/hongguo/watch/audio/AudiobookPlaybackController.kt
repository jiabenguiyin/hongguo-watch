package com.hongguo.watch.audio

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import com.hongguo.watch.BuildConfig
import com.hongguo.watch.data.ContentRepository
import com.hongguo.watch.data.SharedHttpClients
import com.hongguo.watch.data.audio.AudiobookCacheManager
import com.hongguo.watch.data.audio.AudiobookHistoryEntry
import com.hongguo.watch.data.audio.AudiobookHistoryStore
import com.hongguo.watch.data.model.Audiobook
import com.hongguo.watch.data.model.AudiobookChapter
import com.hongguo.watch.data.model.AudiobookTone
import com.hongguo.watch.player.VideoDataSource
import com.hongguo.watch.upstream.RemoteVideo
import com.hongguo.watch.upstream.StreamInfo
import com.hongguo.watch.upstream.prepareForPlayback
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import java.io.File
import java.util.concurrent.TimeUnit

enum class AudiobookSleepMode(val minutes: Int) {
    OFF(0),
    END_OF_CHAPTER(-1),
    MIN_15(15),
    MIN_30(30),
    MIN_60(60),
}

data class AudiobookPlaybackState(
    val book: Audiobook? = null,
    val chapters: List<AudiobookChapter> = emptyList(),
    val currentIndex: Int = -1,
    val tones: List<AudiobookTone> = emptyList(),
    val currentToneId: Long = 0L,
    val isPlaying: Boolean = false,
    val isLoading: Boolean = false,
    val fromCache: Boolean = false,
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val speed: Float = 1.0f,
    val sleepMode: AudiobookSleepMode = AudiobookSleepMode.OFF,
    val sleepDeadlineMs: Long = 0L,
    val errorMessage: String = "",
    val mediaSyncRevision: Long = 0L,
) {
    val currentChapter: AudiobookChapter? get() = chapters.getOrNull(currentIndex)
    val hasActiveSession: Boolean get() = book != null && currentChapter != null
    val currentToneLabel: String
        get() = tones.firstOrNull { it.toneId == currentToneId }?.title
            ?: if (book?.isHumanNarrated == true || currentToneId == 0L) "真人主播" else "AI 朗读"
}

/**
 * 全局听书播放控制器：单实例 ExoPlayer + 实时 `RemoteVideo` 解密 + 离线 `.m4a` 秒播 + 息屏唤醒锁 + 定时关闭。
 */
@OptIn(UnstableApi::class)
class AudiobookPlaybackController(
    context: Context,
    private val repository: ContentRepository,
    private val historyStore: AudiobookHistoryStore,
    private val cacheManager: AudiobookCacheManager,
) {
    private val appContext = context.applicationContext
    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val powerManager = appContext.getSystemService(Context.POWER_SERVICE) as PowerManager
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val httpClient = SharedHttpClients.newBuilder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    private var player: ExoPlayer? = null
    private var activeRemote: RemoteVideo? = null
    private var loadJob: Job? = null
    private var tickerJob: Job? = null
    private var sleepTimerJob: Job? = null
    private var progressUiObservers = 0
    private var wakeLock: PowerManager.WakeLock? = null
    private var audioFocusRequest: AudioFocusRequest? = null
    private var hasAudioFocus = false
    private var loadGeneration = 0
    private var lastHistorySavedAtMs = 0L

    private val _state = MutableStateFlow(AudiobookPlaybackState())
    val state: StateFlow<AudiobookPlaybackState> = _state.asStateFlow()

    private val focusListener = AudioManager.OnAudioFocusChangeListener { change ->
        when (change) {
            AudioManager.AUDIOFOCUS_LOSS,
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT,
            -> pause()
            else -> Unit
        }
    }

    private val playerListener = object : Player.Listener {
        override fun onIsPlayingChanged(isPlaying: Boolean) {
            updateState { copy(isPlaying = isPlaying) }
            if (isPlaying) {
                refreshTicker()
                scheduleSleepTimerIfNeeded()
            } else {
                stopTicker()
                cancelSleepTimer()
                persistProgressNow()
            }
            syncPowerAndService()
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            val p = player ?: return
            when (playbackState) {
                Player.STATE_BUFFERING -> {
                    updateState { copy(isLoading = true) }
                }
                Player.STATE_READY -> {
                    val dur = p.duration.takeIf { it > 0 && it != C.TIME_UNSET } ?: _state.value.durationMs
                    updateState {
                        copy(
                            isLoading = false,
                            durationMs = dur,
                            positionMs = p.currentPosition.coerceAtLeast(0L),
                            errorMessage = "",
                        )
                    }
                    syncPowerAndService()
                }
                Player.STATE_ENDED -> {
                    handleChapterCompleted()
                }
                Player.STATE_IDLE -> Unit
            }
        }

        override fun onPlayerError(error: PlaybackException) {
            stopTicker()
            cancelSleepTimer()
            updateState {
                copy(
                    isPlaying = false,
                    isLoading = false,
                    errorMessage = error.localizedMessage?.takeIf { it.isNotBlank() } ?: "音频解码或网络异常",
                )
            }
            syncPowerAndService()
        }
    }

    fun playBook(
        book: Audiobook,
        chapters: List<AudiobookChapter>,
        startIndex: Int,
        tones: List<AudiobookTone>,
        toneId: Long,
        startPositionMs: Long = 0L,
    ) {
        if (chapters.isEmpty()) return
        val safeIndex = startIndex.coerceIn(0, chapters.lastIndex)
        val savedHistory = historyStore.get(book.id)
        val initialSpeed = savedHistory?.speed?.coerceIn(0.75f, 2.0f) ?: _state.value.speed
        val effectivePos = if (startPositionMs > 0L) {
            startPositionMs
        } else if (savedHistory != null && savedHistory.chapterId == chapters[safeIndex].id) {
            savedHistory.positionMs
        } else {
            0L
        }
        updateState {
            copy(
                book = book,
                chapters = chapters,
                currentIndex = safeIndex,
                tones = tones,
                currentToneId = toneId,
                speed = initialSpeed,
                errorMessage = "",
            )
        }
        loadAndPlayChapter(index = safeIndex, seekMs = effectivePos, toneId = toneId)
    }

    fun togglePlayPause() {
        val current = _state.value
        if (!current.hasActiveSession) return
        if (current.isLoading) return
        val p = player
        if (p == null || current.errorMessage.isNotBlank()) {
            loadAndPlayChapter(
                index = current.currentIndex,
                seekMs = current.positionMs,
                toneId = current.currentToneId,
            )
            return
        }
        if (p.isPlaying) {
            pause()
        } else {
            play()
        }
    }

    /** 仅当听书播放页可见时开启 500ms 进度刷新；离开播放页或息屏时自动降为 30s 省电落盘。 */
    fun registerProgressUiObserver() {
        progressUiObservers++
        val p = player
        val s = _state.value
        if (p != null && s.hasActiveSession) {
            val pos = p.currentPosition.coerceAtLeast(0L)
            val dur = p.duration.takeIf { it > 0 && it != C.TIME_UNSET } ?: s.durationMs
            if (pos != s.positionMs || dur != s.durationMs) {
                updateState { copy(positionMs = pos, durationMs = dur) }
            }
        }
        if (progressUiObservers == 1 && _state.value.isPlaying) {
            refreshTicker(restart = true)
        }
    }

    fun unregisterProgressUiObserver() {
        progressUiObservers = (progressUiObservers - 1).coerceAtLeast(0)
        if (progressUiObservers == 0 && _state.value.isPlaying) {
            refreshTicker(restart = true)
        }
    }

    fun play() {
        val p = player ?: return
        if (!_state.value.hasActiveSession) return
        requestAudioFocus()
        p.playbackParameters = PlaybackParameters(_state.value.speed)
        p.playWhenReady = true
        p.play()
        refreshTicker()
        scheduleSleepTimerIfNeeded()
        syncPowerAndService()
    }

    fun pause() {
        stopTicker()
        cancelSleepTimer()
        player?.pause()
        updateState { copy(isPlaying = false) }
        persistProgressNow()
        syncPowerAndService()
    }

    fun nextChapter(): Boolean {
        val s = _state.value
        if (!s.hasActiveSession || s.currentIndex + 1 >= s.chapters.size) return false
        persistProgressNow()
        loadAndPlayChapter(index = s.currentIndex + 1, seekMs = 0L, toneId = s.currentToneId)
        return true
    }

    fun previousChapter(): Boolean {
        val s = _state.value
        if (!s.hasActiveSession || s.currentIndex - 1 < 0) return false
        persistProgressNow()
        loadAndPlayChapter(index = s.currentIndex - 1, seekMs = 0L, toneId = s.currentToneId)
        return true
    }

    fun playChapterAt(index: Int) {
        val s = _state.value
        if (index !in s.chapters.indices) return
        persistProgressNow()
        loadAndPlayChapter(index = index, seekMs = 0L, toneId = s.currentToneId)
    }

    fun seekTo(positionMs: Long) {
        val p = player ?: return
        val dur = _state.value.durationMs.coerceAtLeast(0L)
        val clamped = if (dur > 0L) positionMs.coerceIn(0L, dur) else positionMs.coerceAtLeast(0L)
        p.seekTo(clamped)
        updateState { copy(positionMs = clamped, mediaSyncRevision = mediaSyncRevision + 1L) }
    }

    fun seekBy(deltaMs: Long) {
        val current = player?.currentPosition ?: _state.value.positionMs
        seekTo(current + deltaMs)
    }

    fun setSpeed(speed: Float) {
        val clamped = speed.coerceIn(0.75f, 2.0f)
        player?.playbackParameters = PlaybackParameters(clamped)
        updateState { copy(speed = clamped) }
        persistProgressNow()
    }

    fun setTone(toneId: Long) {
        val s = _state.value
        if (!s.hasActiveSession || s.currentToneId == toneId) return
        val resumePos = player?.currentPosition?.coerceAtLeast(0L) ?: s.positionMs
        updateState { copy(currentToneId = toneId) }
        loadAndPlayChapter(index = s.currentIndex, seekMs = resumePos, toneId = toneId, bypassCache = true)
    }

    fun setSleepMode(mode: AudiobookSleepMode) {
        val deadline = if (mode.minutes > 0) {
            System.currentTimeMillis() + mode.minutes * 60_000L
        } else {
            0L
        }
        updateState { copy(sleepMode = mode, sleepDeadlineMs = deadline) }
        scheduleSleepTimerIfNeeded()
    }

    fun stopAndClear() {
        persistProgressNow()
        loadGeneration++
        loadJob?.cancel()
        loadJob = null
        stopTicker()
        cancelSleepTimer()
        releasePlayerAndRemote()
        releaseWakeLock()
        abandonAudioFocus()
        _state.value = AudiobookPlaybackState()
        AudiobookPlaybackService.stop(appContext)
    }

    private fun handleChapterCompleted() {
        val s = _state.value
        if (s.sleepMode == AudiobookSleepMode.END_OF_CHAPTER) {
            stopTicker()
            cancelSleepTimer()
            updateState {
                copy(
                    isPlaying = false,
                    sleepMode = AudiobookSleepMode.OFF,
                    sleepDeadlineMs = 0L,
                )
            }
            persistProgressNow()
            syncPowerAndService()
            return
        }
        if (s.currentIndex + 1 < s.chapters.size) {
            loadAndPlayChapter(index = s.currentIndex + 1, seekMs = 0L, toneId = s.currentToneId)
        } else {
            stopTicker()
            cancelSleepTimer()
            updateState { copy(isPlaying = false) }
            persistProgressNow()
            syncPowerAndService()
        }
    }

    private fun loadAndPlayChapter(
        index: Int,
        seekMs: Long,
        toneId: Long,
        bypassCache: Boolean = false,
    ) {
        val s = _state.value
        val book = s.book ?: return
        val chapter = s.chapters.getOrNull(index) ?: return
        val token = ++loadGeneration
        loadJob?.cancel()
        stopTicker()
        closeRemote()
        player?.stop()
        updateState {
            copy(
                currentIndex = index,
                currentToneId = toneId,
                isLoading = true,
                isPlaying = false,
                fromCache = false,
                positionMs = seekMs.coerceAtLeast(0L),
                durationMs = 0L,
                errorMessage = "",
            )
        }
        syncPowerAndService()

        loadJob = scope.launch {
            try {
                val cachedFile: File? = if (!bypassCache) {
                    cacheManager.findCachedFile(book.id, chapter.id)
                } else {
                    null
                }
                if (token != loadGeneration) return@launch

                if (cachedFile != null) {
                    val exo = ensurePlayer()
                    requestAudioFocus()
                    val source = ProgressiveMediaSource.Factory(DefaultDataSource.Factory(appContext))
                        .createMediaSource(MediaItem.fromUri(Uri.fromFile(cachedFile)))
                    exo.setMediaSource(source)
                    exo.playbackParameters = PlaybackParameters(_state.value.speed)
                    exo.prepare()
                    if (seekMs > 0L) exo.seekTo(seekMs)
                    exo.playWhenReady = true
                    updateState { copy(fromCache = true) }
                    refreshTicker()
                    scheduleSleepTimerIfNeeded()
                    persistProgressNow()
                    syncPowerAndService()
                    return@launch
                }

                val stream = repository.audiobookStream(book.id, chapter.id, toneId)
                if (token != loadGeneration) return@launch

                val remote = RemoteVideo(
                    httpClient,
                    StreamInfo(
                        url = stream.url,
                        key = stream.decryptionKey,
                        quality = "${stream.quality}k",
                    ),
                )
                try {
                    remote.prepareForPlayback()
                } catch (e: Exception) {
                    remote.close()
                    if (stream.backupUrl.isNotBlank()) {
                        val backup = RemoteVideo(
                            httpClient,
                            StreamInfo(
                                url = stream.backupUrl,
                                key = stream.decryptionKey,
                                quality = "${stream.quality}k",
                            ),
                        )
                        backup.prepareForPlayback()
                        if (token != loadGeneration) {
                            backup.close()
                            return@launch
                        }
                        attachRemoteToExo(backup, seekMs, stream.durationSec, stream.toneId)
                    } else {
                        throw e
                    }
                    return@launch
                }
                if (token != loadGeneration) {
                    remote.close()
                    return@launch
                }
                attachRemoteToExo(remote, seekMs, stream.durationSec, stream.toneId)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (token != loadGeneration) return@launch
                updateState {
                    copy(
                        isLoading = false,
                        isPlaying = false,
                        errorMessage = e.message.orEmpty().ifBlank { "本章加载失败，请重试" },
                    )
                }
                syncPowerAndService()
            }
        }
    }

    private fun attachRemoteToExo(
        remote: RemoteVideo,
        seekMs: Long,
        durationSec: Double,
        resolvedToneId: Long,
    ) {
        closeRemote()
        activeRemote = remote
        val exo = ensurePlayer()
        requestAudioFocus()
        val source = ProgressiveMediaSource.Factory { VideoDataSource(remote) }
            .createMediaSource(MediaItem.fromUri(Uri.parse(remote.info.url)))
        exo.setMediaSource(source)
        exo.playbackParameters = PlaybackParameters(_state.value.speed)
        exo.prepare()
        if (seekMs > 0L) exo.seekTo(seekMs)
        exo.playWhenReady = true
        val hintedDurationMs = (durationSec * 1000.0).toLong().coerceAtLeast(0L)
        updateState {
            copy(
                currentToneId = resolvedToneId,
                durationMs = hintedDurationMs.takeIf { it > 0L } ?: durationMs,
                fromCache = false,
            )
        }
        refreshTicker()
        scheduleSleepTimerIfNeeded()
        persistProgressNow()
        syncPowerAndService()
    }

    private fun ensurePlayer(): ExoPlayer {
        player?.let { return it }
        val attrs = androidx.media3.common.AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_SPEECH)
            .build()
        return ExoPlayer.Builder(appContext)
            .setAudioAttributes(attrs, false)
            .setHandleAudioBecomingNoisy(true)
            .build()
            .also {
                it.addListener(playerListener)
                player = it
            }
    }

    private fun stopTicker() {
        tickerJob?.cancel()
        tickerJob = null
    }

    private fun cancelSleepTimer() {
        sleepTimerJob?.cancel()
        sleepTimerJob = null
    }

    /** 睡眠定时用单次精确挂起替代 500ms 轮询，息屏零空转。 */
    private fun scheduleSleepTimerIfNeeded() {
        cancelSleepTimer()
        val s = _state.value
        val deadline = s.sleepDeadlineMs
        if (!s.hasActiveSession || s.sleepMode.minutes <= 0 || deadline <= 0L) return
        if (!s.isPlaying && player?.playWhenReady != true) return
        val remainingMs = deadline - System.currentTimeMillis()
        if (remainingMs <= 0L) {
            updateState { copy(sleepMode = AudiobookSleepMode.OFF, sleepDeadlineMs = 0L) }
            pause()
            return
        }
        sleepTimerJob = scope.launch {
            delay(remainingMs)
            val latest = _state.value
            if (latest.sleepDeadlineMs == deadline && latest.sleepMode.minutes > 0) {
                updateState { copy(sleepMode = AudiobookSleepMode.OFF, sleepDeadlineMs = 0L) }
                pause()
            }
        }
    }

    private fun refreshTicker(restart: Boolean = false) {
        val playing = _state.value.isPlaying || player?.playWhenReady == true
        val intervalMs = tickerIntervalMs(
            isPlaying = playing,
            hasVisibleUiObserver = progressUiObservers > 0,
        )
        if (intervalMs == null) {
            stopTicker()
            return
        }
        if (!restart && tickerJob?.isActive == true) return
        stopTicker()
        tickerJob = scope.launch {
            while (isActive) {
                val p = player
                val s = _state.value
                val activePlay = s.isPlaying || p?.playWhenReady == true
                if (p == null || !s.hasActiveSession || !activePlay) {
                    break
                }
                val hasUi = progressUiObservers > 0
                if (hasUi) {
                    val pos = p.currentPosition.coerceAtLeast(0L)
                    val dur = p.duration.takeIf { it > 0 && it != C.TIME_UNSET } ?: s.durationMs
                    if (pos != s.positionMs || dur != s.durationMs) {
                        updateState { copy(positionMs = pos, durationMs = dur) }
                    }
                }
                val now = System.currentTimeMillis()
                if (s.isPlaying && now - lastHistorySavedAtMs >= HISTORY_SAVE_INTERVAL_MS) {
                    persistProgressNow()
                }
                val sleepMs = tickerIntervalMs(isPlaying = true, hasVisibleUiObserver = hasUi) ?: break
                delay(sleepMs)
            }
        }
    }

    private fun persistProgressNow() {
        val s = _state.value
        val book = s.book ?: return
        val chapter = s.currentChapter ?: return
        val pos = player?.currentPosition?.coerceAtLeast(0L) ?: s.positionMs
        val dur = player?.duration?.takeIf { it > 0 && it != C.TIME_UNSET } ?: s.durationMs
        lastHistorySavedAtMs = System.currentTimeMillis()
        val entry = AudiobookHistoryEntry(
            book = book,
            chapterId = chapter.id,
            chapterIndex = chapter.index,
            chapterTitle = chapter.title,
            positionMs = pos,
            durationMs = dur,
            toneId = s.currentToneId,
            toneLabel = s.currentToneLabel,
            speed = s.speed,
            updatedAtMs = lastHistorySavedAtMs,
        )
        scope.launch(Dispatchers.IO) {
            historyStore.save(entry)
        }
    }

    private fun syncPowerAndService() {
        val s = _state.value
        val active = s.isPlaying || s.isLoading
        if (active) {
            acquireWakeLock()
            AudiobookPlaybackService.startOrUpdate(appContext)
        } else {
            releaseWakeLock()
            if (s.hasActiveSession) {
                AudiobookPlaybackService.startOrUpdate(appContext)
            } else {
                AudiobookPlaybackService.stop(appContext)
            }
        }
    }

    private fun closeRemote() {
        val r = activeRemote
        activeRemote = null
        if (r != null) {
            scope.launch(Dispatchers.IO) { runCatching { r.close() } }
        }
    }

    private fun releasePlayerAndRemote() {
        player?.removeListener(playerListener)
        runCatching { player?.release() }
        player = null
        closeRemote()
    }

    @Suppress("DEPRECATION")
    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val lock = wakeLock ?: powerManager.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "${BuildConfig.APPLICATION_ID}:audiobook",
        ).also {
            it.setReferenceCounted(false)
            wakeLock = it
        }
        runCatching { lock.acquire(4 * 60 * 60 * 1000L) }
    }

    private fun releaseWakeLock() {
        val lock = wakeLock ?: return
        runCatching { if (lock.isHeld) lock.release() }
        wakeLock = null
    }

    private fun requestAudioFocus() {
        if (hasAudioFocus) return
        val granted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val req = audioFocusRequest ?: AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build(),
                )
                .setOnAudioFocusChangeListener(focusListener)
                .build()
                .also { audioFocusRequest = it }
            audioManager.requestAudioFocus(req) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        } else {
            @Suppress("DEPRECATION")
            audioManager.requestAudioFocus(
                focusListener,
                AudioManager.STREAM_MUSIC,
                AudioManager.AUDIOFOCUS_GAIN,
            ) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        }
        hasAudioFocus = granted
    }

    private fun abandonAudioFocus() {
        if (!hasAudioFocus) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            audioFocusRequest?.let { audioManager.abandonAudioFocusRequest(it) }
        } else {
            @Suppress("DEPRECATION")
            audioManager.abandonAudioFocus(focusListener)
        }
        hasAudioFocus = false
    }

    private inline fun updateState(transform: AudiobookPlaybackState.() -> AudiobookPlaybackState) {
        _state.value = _state.value.transform()
    }

    companion object {
        val SPEED_OPTIONS = listOf(0.75f, 1.0f, 1.25f, 1.5f, 1.75f, 2.0f)
        const val UI_TICK_INTERVAL_MS = 500L
        const val HISTORY_SAVE_INTERVAL_MS = 30_000L

        /**
         * 听书轮询节拍策略：
         * - 暂停/未播 → `null`（彻底停转，零唤醒）；
         * - 播放页在前台可见 → `500ms`（进度条顺滑更新）；
         * - 息屏/后台播放 → `30s`（仅周期落盘续听进度，系统 MediaSession 自行推算锁屏进度）。
         */
        internal fun tickerIntervalMs(
            isPlaying: Boolean,
            hasVisibleUiObserver: Boolean,
        ): Long? = when {
            !isPlaying -> null
            hasVisibleUiObserver -> UI_TICK_INTERVAL_MS
            else -> HISTORY_SAVE_INTERVAL_MS
        }
    }
}
