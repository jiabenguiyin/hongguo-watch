package com.hongguo.watch.audio

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import com.hongguo.watch.BuildConfig
import com.hongguo.watch.data.ContentRepository
import com.hongguo.watch.data.SharedHttpClients
import com.hongguo.watch.data.audio.AudiobookCacheManager
import com.hongguo.watch.data.audio.AudiobookHistoryEntry
import com.hongguo.watch.data.audio.AudiobookHistoryStore
import com.hongguo.watch.data.model.Audiobook
import com.hongguo.watch.data.model.AudiobookChapter
import com.hongguo.watch.data.model.AudiobookStream
import com.hongguo.watch.data.model.AudiobookTone
import com.hongguo.watch.player.PlayerDiagLog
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
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import java.io.IOException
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
    val waitingForFocus: Boolean = false,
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
    val playbackRequested: Boolean get() = isPlaying || isLoading || waitingForFocus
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
    private var preparationLock: PowerManager.WakeLock? = null
    private var offlineOnly = false
    private var loadGeneration = 0
    private var lastHistorySavedAtMs = 0L

    private val _state = MutableStateFlow(AudiobookPlaybackState())
    val state: StateFlow<AudiobookPlaybackState> = _state.asStateFlow()

    private val playerListener = object : Player.Listener {
        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            if (!playWhenReady) trace("pause reason=$reason")
        }

        // READY 与 isPlaying 分开发布会短暂产生「已暂停」，导致熄屏换章时退出前台。
        // 在同一批事件完成后一次读取实际状态，旧章节清理产生的 IDLE 不参与新章节决策。
        override fun onEvents(player: Player, events: Player.Events) {
            if (player !== this@AudiobookPlaybackController.player || player.mediaItemCount == 0 ||
                player.playerError != null || !events.containsAny(
                    Player.EVENT_PLAYBACK_STATE_CHANGED, Player.EVENT_PLAY_WHEN_READY_CHANGED,
                    Player.EVENT_PLAYBACK_SUPPRESSION_REASON_CHANGED, Player.EVENT_IS_PLAYING_CHANGED,
                )
            ) return
            val before = _state.value
            if (!before.hasActiveSession || player.playbackState == Player.STATE_IDLE) return
            if (player.playbackState == Player.STATE_ENDED) {
                if (before.playbackRequested && player.playWhenReady) handleChapterCompleted()
                return
            }
            val next = before.withPlayerState(
                player.playbackState, player.playWhenReady, player.playbackSuppressionReason,
            ).copy(
                positionMs = player.currentPosition.coerceAtLeast(0L),
                durationMs = player.duration.takeIf { it > 0 && it != C.TIME_UNSET } ?: before.durationMs,
                errorMessage = "",
            )
            _state.value = next
            releasePreparationLock()
            if (next.isPlaying) refreshTicker() else {
                stopTicker()
                if (before.isPlaying) persistProgressNow()
            }
            if (!next.playbackRequested) cancelSleepTimer()
            else if (sleepTimerJob?.isActive != true) scheduleSleepTimerIfNeeded()
            if (next.playbackRequested && !before.playbackRequested) ensurePlaybackService()
            trace("state=${player.playbackState} requested=${player.playWhenReady} suppression=${player.playbackSuppressionReason}")
        }

        override fun onPlayerError(error: PlaybackException) {
            stopTicker()
            cancelSleepTimer()
            releasePreparationLock()
            persistProgressNow()
            updateState {
                copy(
                    isPlaying = false,
                    isLoading = false,
                    waitingForFocus = false,
                    positionMs = player?.currentPosition?.coerceAtLeast(0L) ?: positionMs,
                    errorMessage = error.localizedMessage?.takeIf { it.isNotBlank() } ?: "音频解码或网络异常",
                )
            }
            trace("error code=${error.errorCode} type=${error.cause?.javaClass?.simpleName}")
        }
    }

    fun playBook(
        book: Audiobook,
        chapters: List<AudiobookChapter>,
        startIndex: Int,
        tones: List<AudiobookTone>,
        toneId: Long,
        startPositionMs: Long = 0L,
        savedHistory: AudiobookHistoryEntry? = null,
        cacheOnly: Boolean = false,
    ) {
        if (chapters.isEmpty()) return
        val safeIndex = startIndex.coerceIn(0, chapters.lastIndex)
        persistProgressNow()
        offlineOnly = cacheOnly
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
        if (current.isLoading) {
            pause()
            return
        }
        val p = player
        if (p == null || current.errorMessage.isNotBlank()) {
            loadAndPlayChapter(
                index = current.currentIndex,
                seekMs = current.positionMs,
                toneId = current.currentToneId,
            )
            return
        }
        if (p.playWhenReady) {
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
        if (progressUiObservers == 1) {
            if (s.isPlaying) refreshTicker(restart = true)
            // 系统回收了通知服务时，仅为仍有播放意图的会话补建。亮屏本身不触发播放。
            if (s.playbackRequested) ensurePlaybackService()
        }
    }

    fun unregisterProgressUiObserver() {
        progressUiObservers = (progressUiObservers - 1).coerceAtLeast(0)
        if (progressUiObservers == 0 && _state.value.isPlaying) {
            refreshTicker(restart = true)
        }
    }

    fun play() {
        val state = _state.value
        if (!state.hasActiveSession || state.playbackRequested) return
        val p = player
        if (p == null || p.mediaItemCount == 0 || state.errorMessage.isNotBlank()) {
            loadAndPlayChapter(state.currentIndex, state.positionMs, state.currentToneId)
            return
        }
        if (p.playbackState == Player.STATE_ENDED) p.seekTo(0L)
        p.playbackParameters = PlaybackParameters(_state.value.speed)
        p.play()
    }

    fun pause() {
        if (_state.value.isLoading && (player?.mediaItemCount ?: 0) == 0) {
            loadGeneration++
            loadJob?.cancel()
        }
        stopTicker()
        cancelSleepTimer()
        player?.pause()
        updateState { copy(isPlaying = false, isLoading = false, waitingForFocus = false) }
        persistProgressNow()
        releasePreparationLock()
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

    /** 听书书签跳转：直接进入指定章节的毫秒位置。 */
    fun playChapterFrom(index: Int, positionMs: Long) {
        val s = _state.value
        if (index !in s.chapters.indices) return
        persistProgressNow()
        loadAndPlayChapter(
            index = index,
            seekMs = positionMs.coerceAtLeast(0L),
            toneId = s.currentToneId,
        )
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
        loadAndPlayChapter(index = s.currentIndex, seekMs = resumePos, toneId = toneId)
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
        releasePreparationLock()
        offlineOnly = false
        _state.value = AudiobookPlaybackState()
        AudiobookPlaybackService.stop(appContext)
    }

    private fun handleChapterCompleted() {
        val s = _state.value
        if (s.sleepMode != AudiobookSleepMode.END_OF_CHAPTER && s.currentIndex + 1 < s.chapters.size) {
            // 不在两章之间发送“已暂停”，否则 Android 12+ 可能禁止从后台再次升为前台服务。
            loadAndPlayChapter(index = s.currentIndex + 1, seekMs = 0L, toneId = s.currentToneId)
        } else {
            stopTicker()
            cancelSleepTimer()
            updateState {
                copy(
                    isPlaying = false, isLoading = false, waitingForFocus = false,
                    sleepMode = AudiobookSleepMode.OFF, sleepDeadlineMs = 0L,
                    positionMs = player?.currentPosition?.coerceAtLeast(0L) ?: positionMs,
                )
            }
            player?.pause()
            persistProgressNow()
            releasePreparationLock()
            trace("end chapterTimer=${s.sleepMode == AudiobookSleepMode.END_OF_CHAPTER}")
        }
    }

    private fun loadAndPlayChapter(
        index: Int,
        seekMs: Long,
        toneId: Long,
    ) {
        val s = _state.value
        val book = s.book ?: return
        val chapter = s.chapters.getOrNull(index) ?: return
        val token = ++loadGeneration
        loadJob?.cancel()
        acquirePreparationLock()
        stopTicker()
        closeRemote()
        // Do not let the previous chapter's final listener callbacks update the new book.
        player?.let { p ->
            p.removeListener(playerListener)
            p.pause()
            p.stop()
            p.clearMediaItems()
            p.addListener(playerListener)
        }
        updateState {
            copy(
                currentIndex = index,
                currentToneId = toneId,
                isLoading = true,
                isPlaying = false,
                waitingForFocus = false,
                fromCache = false,
                positionMs = seekMs.coerceAtLeast(0L),
                durationMs = 0L,
                errorMessage = "",
            )
        }
        scheduleSleepTimerIfNeeded()
        if (token != loadGeneration) return
        ensurePlaybackService()

        loadJob = scope.launch {
            try {
                val cachedFile = withContext(Dispatchers.IO) { cacheManager.findCachedFile(book.id, chapter.id, toneId) }
                if (token != loadGeneration) return@launch

                if (cachedFile != null) {
                    val source = ProgressiveMediaSource.Factory(DefaultDataSource.Factory(appContext))
                        .createMediaSource(MediaItem.fromUri(Uri.fromFile(cachedFile)))
                    updateState { copy(fromCache = true) }
                    playSource(source, seekMs)
                    return@launch
                }

                if (offlineOnly) error("本章没有当前音色的缓存，请切换音色")
                openOnlineChapter(book.id, chapter.id, toneId, seekMs, token)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (token != loadGeneration) return@launch
                releasePreparationLock()
                cancelSleepTimer()
                updateState {
                    copy(
                        isLoading = false,
                        isPlaying = false,
                        waitingForFocus = false,
                        errorMessage = e.message.orEmpty().ifBlank { "本章加载失败，请重试" },
                    )
                }
                trace("loadError type=${e.javaClass.simpleName}")
            }
        }
    }

    /** 换章时还没有 MediaSource，短暂断网由同一个可取消的加载任务处理。 */
    private suspend fun openOnlineChapter(
        bookId: String, chapterId: String, toneId: Long, seekMs: Long, token: Int,
    ) {
        val started = SystemClock.elapsedRealtime()
        var resolved: AudiobookStream? = null
        var failures = 0
        while (token == loadGeneration) {
            try {
                val stream = resolved ?: repository.audiobookStream(bookId, chapterId, toneId).also { resolved = it }
                if (token != loadGeneration) return
                val remote = try {
                    prepareRemote(stream, stream.url)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (stream.backupUrl.isBlank() || token != loadGeneration) throw e
                    prepareRemote(stream, stream.backupUrl)
                }
                if (token != loadGeneration) {
                    remote.close()
                    return
                }
                attachRemoteToExo(remote, seekMs, stream.durationSec, stream.toneId)
                return
            } catch (e: IOException) {
                if (token != loadGeneration) return
                val wait = AudiobookLoadErrorPolicy.openingDelayMs(
                    e, ++failures, SystemClock.elapsedRealtime() - started,
                ) ?: throw e
                trace("openRetry attempt=$failures waitMs=$wait")
                delay(wait)
            }
        }
    }

    private suspend fun prepareRemote(stream: AudiobookStream, url: String): RemoteVideo {
        val remote = RemoteVideo(httpClient, StreamInfo(
            url = url, key = stream.decryptionKey, quality = "${stream.quality}k",
        ))
        try {
            return remote.prepareForPlayback()
        } catch (e: Exception) {
            remote.close()
            throw e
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
        val source = ProgressiveMediaSource.Factory { VideoDataSource(remote) }
            .setLoadErrorHandlingPolicy(AudiobookLoadErrorPolicy())
            // 低码率有声书若按默认的 1 MiB 才复查，单次可能多取一分多钟。
            .setContinueLoadingCheckIntervalBytes(256 * 1024)
            .createMediaSource(MediaItem.fromUri(Uri.parse(remote.info.url)))
        val hintedDurationMs = (durationSec * 1000.0).toLong().coerceAtLeast(0L)
        updateState {
            copy(
                currentToneId = resolvedToneId,
                durationMs = hintedDurationMs.takeIf { it > 0L } ?: durationMs,
                fromCache = false,
            )
        }
        playSource(source, seekMs)
    }

    private fun playSource(source: MediaSource, seekMs: Long) {
        val exo = ensurePlayer()
        // Android 14 起高性能 Wi-Fi 锁只在亮屏前台生效。离线播放始终只需 CPU。
        val wifi = !_state.value.fromCache && Build.VERSION.SDK_INT < 34 && wifiActive()
        exo.setWakeMode(if (wifi) C.WAKE_MODE_NETWORK else C.WAKE_MODE_LOCAL)
        exo.setMediaSource(source, seekMs.coerceAtLeast(0L))
        exo.playbackParameters = PlaybackParameters(_state.value.speed)
        exo.playWhenReady = true
        exo.prepare()
        persistProgressNow()
    }

    private fun ensurePlayer(): ExoPlayer {
        player?.let { return it }
        val attrs = androidx.media3.common.AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_SPEECH)
            .build()
        return ExoPlayer.Builder(appContext)
            // 只多缓冲当前章。限制内存目标，保留 Media3 原有起播和二次缓冲门槛。
            .setLoadControl(
                DefaultLoadControl.Builder()
                    .setBufferDurationsMs(
                        60_000, 120_000,
                        DefaultLoadControl.DEFAULT_BUFFER_FOR_PLAYBACK_MS,
                        DefaultLoadControl.DEFAULT_BUFFER_FOR_PLAYBACK_AFTER_REBUFFER_MS,
                    )
                    .setTargetBufferBytes(2 * 1024 * 1024)
                    .build(),
            )
            // Media3 owns focus and transient interruption suppression together with playWhenReady.
            .setAudioAttributes(attrs, true)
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
        if (!s.playbackRequested) return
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
        val active = player?.takeIf { it.mediaItemCount > 0 } ?: return
        val pos = active.currentPosition.coerceAtLeast(0L)
        val dur = active.duration.takeIf { it > 0 && it != C.TIME_UNSET } ?: s.durationMs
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
        val write = historyStore.stage(entry)
        scope.launch(Dispatchers.IO) { write() }
    }

    private fun ensurePlaybackService() {
        if (_state.value.playbackRequested) {
            AudiobookPlaybackService.ensureForeground(appContext)
        }
    }

    private fun wifiActive(): Boolean = runCatching {
        val cm = appContext.getSystemService(ConnectivityManager::class.java)
        cm?.getNetworkCapabilities(cm.activeNetwork)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
    }.getOrDefault(false)

    private fun trace(event: String) {
        val buffer = (player?.totalBufferedDuration ?: 0L).coerceAtLeast(0L) / 1000
        PlayerDiagLog.i("Audiobook $event local=${_state.value.fromCache} bufferSec=$buffer " +
            "screen=${powerManager.isInteractive} idle=${powerManager.isDeviceIdleMode}")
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

    /** 查缓存、取流到 Media3 接管之间的短锁，不整晚占用 CPU。 */
    private fun acquirePreparationLock() {
        runCatching {
            val lock = preparationLock ?: powerManager.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK, "${BuildConfig.APPLICATION_ID}:audiobook-prepare",
            ).also {
                it.setReferenceCounted(false)
                preparationLock = it
            }
            lock.acquire(90_000L)
        }.onFailure { PlayerDiagLog.w("Audiobook prepareLock failed=${it.javaClass.simpleName}") }
    }

    private fun releasePreparationLock() {
        val lock = preparationLock ?: return
        runCatching { if (lock.isHeld) lock.release() }
        preparationLock = null
    }

    // Focus is handled by the ExoPlayer instance and released with it.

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
