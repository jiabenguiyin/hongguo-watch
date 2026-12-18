// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.cast

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.MediaMetadata
import android.media.VolumeProvider
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Build
import android.os.IBinder
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.hongguo.watch.R
import com.hongguo.watch.ui.PlayerActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/** 只在用户选定接收端后运行。前台服务与系统媒体控件共享一个远端会话，不抢本机音频焦点。 */
internal class CastPlaybackService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var owner: CastPlayback? = null
    private var session: MediaSession? = null
    private var observeState: Job? = null

    override fun onCreate() {
        super.onCreate()
        if (Build.VERSION.SDK_INT >= 26) {
            getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(CHANNEL, getString(R.string.cast_title), NotificationManager.IMPORTANCE_LOW).apply {
                    setSound(null, null)
                    enableVibration(false)
                },
            )
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val cast = current
        if (cast == null) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        if (intent?.getStringExtra(EXTRA_SESSION) != cast.id) return START_NOT_STICKY
        if (owner !== cast) {
            owner = cast
            try {
                startRemote(cast)
                cast.start()
            } catch (_: RuntimeException) {
                cast.finish(error = R.string.cast_service_failed)
                stopSelf(startId)
                return START_NOT_STICKY
            }
        }
        when (intent.action) {
            PAUSE -> cast.setPlaying(false)
            PLAY -> cast.setPlaying(true)
            STOP -> cast.finish()
        }
        return START_NOT_STICKY
    }

    private fun startRemote(cast: CastPlayback) {
        val open = PendingIntent.getActivity(
            this, cast.id.hashCode(), Intent(this, PlayerActivity::class.java)
                .putExtra(EXTRA_SESSION, cast.id)
                .addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        observeState?.cancel()
        session?.release()
        val media = MediaSession(this, CHANNEL)
        session = media
        media.setSessionActivity(open)
        media.setPlaybackToRemote(object : VolumeProvider(VolumeProvider.VOLUME_CONTROL_FIXED, 1, 1) {})
        media.setCallback(object : MediaSession.Callback() {
            override fun onPause() = cast.setPlaying(false)
            override fun onPlay() = cast.setPlaying(true)
            override fun onStop() = cast.finish()
        })
        media.isActive = true
        val type = if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK else 0
        ServiceCompat.startForeground(this, ID, notice(cast, media, open, cast.state.value), type)
        // 进度轮询不刷新通知，只在换集或播放状态变化时更新。
        observeState = scope.launch {
            cast.state.map { it.copy(progress = it.progress?.copy(position = 0, duration = 0), sending = false) }
                .distinctUntilChanged()
                .collect { state ->
                    if (owner !== cast || current !== cast || state.closing) return@collect
                    updateMediaNotice(cast, media, open, state)
                }
        }
    }

    // 仅更新关联有效 MediaSession.Token 的 MediaStyle 通知，属于 Android 13 通知权限的媒体会话豁免。
    // https://developer.android.com/develop/ui/compose/notifications/notification-permission#media-sessions
    @SuppressLint("NotificationPermission")
    private fun updateMediaNotice(cast: CastPlayback, media: MediaSession, open: PendingIntent, state: CastState) {
        if (!media.isActive) return
        val notification = notice(cast, media, open, state)
        try {
            getSystemService(NotificationManager::class.java).notify(ID, notification)
        } catch (_: SecurityException) {
            // 部分手表禁用通知更新，仍可从应用图标返回遥控器。
        }
    }

    @Suppress("DEPRECATION")
    private fun notice(cast: CastPlayback, media: MediaSession, open: PendingIntent, state: CastState): Notification {
        val loading = state.loadingIndex != null
        val index = state.loadingIndex ?: state.progress?.index ?: cast.queue.initial.index
        val status = when {
            loading -> R.string.cast_connecting
            state.completed -> R.string.cast_finished
            state.playing -> R.string.cast_playing
            else -> R.string.cast_paused
        }
        val text = getString(R.string.cast_episodes, cast.queue.episodes[index].number, getString(status))
        val title = getString(R.string.cast_notification)
        media.setMetadata(MediaMetadata.Builder()
            .putString(MediaMetadata.METADATA_KEY_TITLE, title)
            .putString(MediaMetadata.METADATA_KEY_ARTIST, text)
            .build())
        val actions = if (loading) PlaybackState.ACTION_STOP else
            PlaybackState.ACTION_STOP or PlaybackState.ACTION_PLAY_PAUSE or PlaybackState.ACTION_PAUSE or PlaybackState.ACTION_PLAY
        val playback = when {
            loading -> PlaybackState.STATE_BUFFERING
            state.playing -> PlaybackState.STATE_PLAYING
            else -> PlaybackState.STATE_PAUSED
        }
        media.setPlaybackState(PlaybackState.Builder()
            .setActions(actions)
            .setState(playback, PlaybackState.PLAYBACK_POSITION_UNKNOWN, if (state.playing) 1f else 0f)
            .build())
        fun command(action: String): PendingIntent = PendingIntent.getService(
            this, cast.id.hashCode(), Intent(this, CastPlaybackService::class.java)
                .setAction(action).putExtra(EXTRA_SESSION, cast.id),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val builder = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, CHANNEL) else Notification.Builder(this)
        builder.setContentTitle(title).setContentText(text).setContentIntent(open)
            .setOngoing(true).setOnlyAlertOnce(true).setShowWhen(false)
            .setSmallIcon(R.drawable.ic_cast_tv)
            .setCategory(Notification.CATEGORY_TRANSPORT)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
        if (Build.VERSION.SDK_INT >= 31) builder.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
        if (!loading) {
            if (state.playing) builder.addAction(R.drawable.ic_pause, getString(R.string.cast_pause), command(PAUSE))
            else builder.addAction(R.drawable.ic_play, getString(R.string.cast_play), command(PLAY))
        }
        builder.addAction(R.drawable.ic_close, getString(R.string.cast_stop), command(STOP))
        val compact = if (loading) intArrayOf(0) else intArrayOf(0, 1)
        return builder.setStyle(Notification.MediaStyle().setMediaSession(media.sessionToken)
            .setShowActionsInCompactView(*compact)).build()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        scope.cancel()
        session?.release()
        session = null
        owner?.takeIf { it === current }?.finish()
        owner = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    companion object {
        internal const val EXTRA_SESSION = "cast_session_id"
        private const val CHANNEL = "cast_playback"
        private const val ID = 754
        private const val PLAY = "cast.play"
        private const val PAUSE = "cast.pause"
        private const val STOP = "cast.stop"

        // 仅主线程读写。令牌只在当前进程有效，旧通知绝不能误控下一次投屏。
        var current: CastPlayback? = null
            private set

        fun begin(context: Context, cast: CastPlayback): Boolean {
            if (current != null) return false
            current = cast
            return try {
                checkNotNull(ContextCompat.startForegroundService(context, Intent(context, CastPlaybackService::class.java)
                    .putExtra(EXTRA_SESSION, cast.id)))
                true
            } catch (_: RuntimeException) {
                current = null
                false
            }
        }

        fun end(context: Context, cast: CastPlayback) {
            if (current !== cast) return
            current = null
            context.stopService(Intent(context, CastPlaybackService::class.java))
        }
    }
}
