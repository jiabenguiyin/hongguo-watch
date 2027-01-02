package com.hongguo.watch.audio

import android.app.Notification
import android.content.res.Configuration
import android.graphics.Color
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.drawable.Icon
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Build
import android.os.IBinder
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.core.graphics.drawable.toBitmap
import coil.imageLoader
import coil.request.ImageRequest
import coil.request.SuccessResult
import com.hongguo.watch.HongguoWatchApp
import com.hongguo.watch.R
import com.hongguo.watch.data.CoverUrls
import com.hongguo.watch.player.PlayerDiagLog
import com.hongguo.watch.ui.AudiobookPlayerActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 听书前台媒体服务：保持息屏后台连播，接入系统 MediaSession（耳机线控 / 锁屏控制 / Wear OS 媒体控制），
 * 通知栏完整按音乐播放器样式呈现（封面大图背景 + 章节/书名/音色 + 实时可拖拽进度条 + 上一章/播放暂停/下一章/关闭）。
 */
class AudiobookPlaybackService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var mediaSession: MediaSession? = null
    private var observeJob: Job? = null
    private var coverJob: Job? = null
    private var loadedCoverUrl = ""
    private var loadedCoverBitmap: Bitmap? = null

    private val controller: AudiobookPlaybackController
        get() = (application as HongguoWatchApp).container.audiobookPlayer

    override fun onCreate() {
        super.onCreate()
        if (Build.VERSION.SDK_INT >= 26) {
            getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    getString(R.string.audiobook_notification_channel),
                    NotificationManager.IMPORTANCE_LOW,
                ).apply {
                    setSound(null, null)
                    enableVibration(false)
                    setShowBadge(false)
                    lockscreenVisibility = Notification.VISIBILITY_PUBLIC
                },
            )
        }
        setupMediaSession()
        observeState()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_TOGGLE -> controller.togglePlayPause()
            ACTION_NEXT -> controller.nextChapter()
            ACTION_PREV -> controller.previousChapter()
            ACTION_REWIND -> controller.seekBy(-15_000L)
            ACTION_FORWARD -> controller.seekBy(15_000L)
            ACTION_STOP -> {
                controller.stopAndClear()
                getSystemService(NotificationManager::class.java).cancel(NOTIFICATION_ID)
                stopSelf()
                return START_NOT_STICKY
            }
        }
        val state = controller.state.value
        if (!state.hasActiveSession) {
            getSystemService(NotificationManager::class.java).cancel(NOTIFICATION_ID)
            stopSelf(startId)
            return START_NOT_STICKY
        }
        ensureCoverLoaded(state.book?.cover.orEmpty())
        publishNotification(state, fromStartCommand = true)
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        if (controller.state.value.playbackRequested) {
            PlayerDiagLog.w("Audiobook service destroyed while active")
        }
        foregroundStarted = false
        observeJob?.cancel()
        coverJob?.cancel()
        scope.cancel()
        mediaSession?.isActive = false
        mediaSession?.release()
        mediaSession = null
        loadedCoverBitmap = null
        getSystemService(NotificationManager::class.java).cancel(NOTIFICATION_ID)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun setupMediaSession() {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, AudiobookPlayerActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val ctrl = controller
        mediaSession = MediaSession(this, "HongguoAudiobook").apply {
            setSessionActivity(openIntent)
            setCallback(
                object : MediaSession.Callback() {
                    override fun onPlay() = ctrl.play()
                    override fun onPause() = ctrl.pause()
                    override fun onSkipToNext() {
                        ctrl.nextChapter()
                    }
                    override fun onSkipToPrevious() {
                        ctrl.previousChapter()
                    }
                    override fun onSeekTo(pos: Long) = ctrl.seekTo(pos)
                    override fun onRewind() = ctrl.seekBy(-15_000L)
                    override fun onFastForward() = ctrl.seekBy(15_000L)
                    override fun onStop() = ctrl.stopAndClear()
                },
            )
            isActive = true
        }
    }

    private fun observeState() {
        observeJob?.cancel()
        observeJob = scope.launch {
            controller.state
                .map { s ->
                    NotificationSignature(
                        bookTitle = s.book?.title.orEmpty(),
                        bookCover = s.book?.cover.orEmpty(),
                        chapterTitle = s.currentChapter?.title.orEmpty(),
                        chapterIndex = s.currentChapter?.index ?: 0,
                        totalChapters = s.chapters.size,
                        toneLabel = s.currentToneLabel,
                        isPlaying = s.isPlaying,
                        isLoading = s.isLoading,
                        waitingForFocus = s.waitingForFocus,
                        durationMs = s.durationMs,
                        speed = s.speed,
                        mediaSyncRevision = s.mediaSyncRevision,
                        hasSession = s.hasActiveSession,
                    )
                }
                .distinctUntilChanged()
                .collect { sig ->
                    if (!sig.hasSession) {
                        stopSelf()
                    } else {
                        ensureCoverLoaded(sig.bookCover)
                        publishNotification(controller.state.value, fromStartCommand = false)
                    }
                }
        }
    }

    private fun ensureCoverLoaded(rawUrl: String) {
        val normalized = CoverUrls.normalize(rawUrl)
        if (normalized.isBlank() || normalized == loadedCoverUrl) return
        loadedCoverUrl = normalized
        coverJob?.cancel()
        coverJob = scope.launch(Dispatchers.IO) {
            val bitmap = runCatching {
                val request = ImageRequest.Builder(this@AudiobookPlaybackService)
                    .data(normalized)
                    .size(256, 256)
                    .allowHardware(false)
                    .build()
                val result = imageLoader.execute(request)
                (result as? SuccessResult)?.drawable?.toBitmap()
            }.getOrNull() ?: return@launch
            withContext(Dispatchers.Main.immediate) {
                if (loadedCoverUrl != normalized) return@withContext
                loadedCoverBitmap = bitmap
                val state = controller.state.value
                if (state.hasActiveSession) {
                    publishNotification(state, fromStartCommand = false)
                }
            }
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        val state = controller.state.value
        if (state.hasActiveSession) publishNotification(state, fromStartCommand = false)
    }

    private fun publishNotification(state: AudiobookPlaybackState, fromStartCommand: Boolean) {
        val book = state.book ?: return
        val chapter = state.currentChapter ?: return
        val cover = loadedCoverBitmap
        val artistLine = if (state.currentToneLabel.isNotBlank()) {
            "${book.title} · ${state.currentToneLabel}"
        } else {
            book.title
        }
        val session = mediaSession
        if (session != null) {
            val meta = MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, chapter.title)
                .putString(MediaMetadata.METADATA_KEY_ARTIST, artistLine)
                .putString(MediaMetadata.METADATA_KEY_ALBUM, book.title)
                .putLong(MediaMetadata.METADATA_KEY_DURATION, state.durationMs.coerceAtLeast(0L))
                .putLong(MediaMetadata.METADATA_KEY_TRACK_NUMBER, chapter.index.toLong())
                .putLong(MediaMetadata.METADATA_KEY_NUM_TRACKS, state.chapters.size.toLong())
            if (cover != null) {
                meta.putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, cover)
                meta.putBitmap(MediaMetadata.METADATA_KEY_ART, cover)
                meta.putBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON, cover)
            }
            session.setMetadata(meta.build())

            val pbState = when {
                state.isLoading -> PlaybackState.STATE_BUFFERING
                state.isPlaying -> PlaybackState.STATE_PLAYING
                else -> PlaybackState.STATE_PAUSED
            }
            val actions = PlaybackState.ACTION_PLAY or
                PlaybackState.ACTION_PAUSE or
                PlaybackState.ACTION_PLAY_PAUSE or
                PlaybackState.ACTION_SKIP_TO_PREVIOUS or
                PlaybackState.ACTION_SKIP_TO_NEXT or
                PlaybackState.ACTION_SEEK_TO or
                PlaybackState.ACTION_REWIND or
                PlaybackState.ACTION_FAST_FORWARD or
                PlaybackState.ACTION_STOP
            session.setPlaybackState(
                PlaybackState.Builder()
                    .setActions(actions)
                    .setState(
                        pbState,
                        state.positionMs.coerceAtLeast(0L),
                        if (state.isPlaying) state.speed else 0f,
                    )
                    .build(),
            )
            session.isActive = true
        }

        val openPending = PendingIntent.getActivity(
            this,
            1,
            Intent(this, AudiobookPlayerActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        fun serviceAction(action: String, reqCode: Int): PendingIntent = PendingIntent.getService(
            this,
            reqCode,
            Intent(this, AudiobookPlaybackService::class.java).setAction(action),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        val builder = if (Build.VERSION.SDK_INT >= 26) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        // 保留原生 MediaStyle 的前景/背景搭配，避免厂商深色面板沿用浅色封面的深色按钮。
        val dark = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
        fun actionIcon(id: Int) = Icon.createWithResource(this, id).setTint(if (dark) Color.WHITE else Color.BLACK)
        val activePlayback = state.playbackRequested
        builder.setSmallIcon(R.drawable.ic_watch_play)
            .setContentTitle(chapter.title)
            .setContentText(book.title)
            .setSubText("${chapter.index}/${state.chapters.size} · ${state.currentToneLabel}")
            .setContentIntent(openPending)
            .setDeleteIntent(serviceAction(ACTION_STOP, 14))
            .setCategory(Notification.CATEGORY_TRANSPORT)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setShowWhen(false)
            .setOngoing(activePlayback)
            .setOnlyAlertOnce(true)
            .addAction(
                Notification.Action.Builder(
                    actionIcon(R.drawable.ic_prev),
                    getString(R.string.audiobook_action_prev),
                    serviceAction(ACTION_PREV, 9),
                ).build(),
            )
            .addAction(
                Notification.Action.Builder(
                    actionIcon(if (activePlayback) R.drawable.ic_pause else R.drawable.ic_play),
                    getString(if (activePlayback) R.string.audiobook_action_pause else R.string.audiobook_action_play),
                    serviceAction(ACTION_TOGGLE, 10),
                ).build(),
            )
            .addAction(
                Notification.Action.Builder(
                    actionIcon(R.drawable.ic_next),
                    getString(R.string.audiobook_action_next),
                    serviceAction(ACTION_NEXT, 11),
                ).build(),
            )
            .addAction(
                Notification.Action.Builder(
                    actionIcon(R.drawable.ic_close),
                    getString(R.string.audiobook_action_stop),
                    serviceAction(ACTION_STOP, 12),
                ).build(),
            )
        if (cover != null) {
            builder.setLargeIcon(cover)
        }
        if (Build.VERSION.SDK_INT >= 26) {
            builder.setColorized(false)
        }
        session?.let {
            builder.setStyle(
                Notification.MediaStyle()
                    .setMediaSession(it.sessionToken)
                    .setShowActionsInCompactView(0, 1, 2),
            )
        }
        val notification = builder.build()
        val fgsType = if (Build.VERSION.SDK_INT >= 29) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
        } else {
            0
        }
        val nm = getSystemService(NotificationManager::class.java)
        // 即使启动命令到达前已暂停，也先满足前台服务的启动契约。
        if (!foregroundStarted && (activePlayback || fromStartCommand)) {
            runCatching {
                ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, fgsType)
                foregroundStarted = true
            }.onFailure { PlayerDiagLog.w("Audiobook foreground failed=${it.javaClass.simpleName}") }
            if (activePlayback && foregroundStarted) return
        }
        if (!activePlayback) {
            if (foregroundStarted) {
                runCatching {
                    ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_DETACH)
                }
                foregroundStarted = false
            }
        }
        nm.notify(NOTIFICATION_ID, notification)
    }

    private data class NotificationSignature(
        val bookTitle: String,
        val bookCover: String,
        val chapterTitle: String,
        val chapterIndex: Int,
        val totalChapters: Int,
        val toneLabel: String,
        val isPlaying: Boolean,
        val isLoading: Boolean,
        val waitingForFocus: Boolean,
        val durationMs: Long,
        val speed: Float,
        val mediaSyncRevision: Long,
        val hasSession: Boolean,
    )

    companion object {
        // 生命周期和播放控制都在主线程。状态由收集器更新，换章或恢复缓冲无需再启动服务。
        private var foregroundStarted = false
        private const val CHANNEL_ID = "audiobook_playback"
        private const val NOTIFICATION_ID = 4208
        private const val ACTION_TOGGLE = "com.hongguo.watch.audio.TOGGLE"
        private const val ACTION_NEXT = "com.hongguo.watch.audio.NEXT"
        private const val ACTION_PREV = "com.hongguo.watch.audio.PREV"
        private const val ACTION_REWIND = "com.hongguo.watch.audio.REWIND"
        private const val ACTION_FORWARD = "com.hongguo.watch.audio.FORWARD"
        private const val ACTION_STOP = "com.hongguo.watch.audio.STOP"

        internal fun ensureForeground(context: Context) {
            if (!foregroundStarted) startOrUpdate(context)
        }

        fun startOrUpdate(context: Context) {
            val intent = Intent(context, AudiobookPlaybackService::class.java)
            runCatching {
                ContextCompat.startForegroundService(context, intent)
            }.onFailure { PlayerDiagLog.w("Audiobook start failed=${it.javaClass.simpleName}") }
        }

        fun stop(context: Context) {
            runCatching {
                context.stopService(Intent(context, AudiobookPlaybackService::class.java))
            }
        }
    }
}
