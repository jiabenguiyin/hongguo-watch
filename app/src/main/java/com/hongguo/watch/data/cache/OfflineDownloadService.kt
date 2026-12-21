// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.data.cache

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.hongguo.watch.HongguoWatchApp
import com.hongguo.watch.R
import com.hongguo.watch.ui.DownloadsActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

/** 仅用户发起的离线任务需要前台优先级。无常驻、无声音、无亮屏或周期唤醒。 */
internal class OfflineDownloadService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val container get() = (application as HongguoWatchApp).container
    private val manager by lazy { getSystemService(NotificationManager::class.java) }
    private val builder by lazy {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, DownloadsActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_watch_download)
            .setContentTitle(getString(R.string.download_list_title))
            .setContentText(getString(R.string.download_notification_hint))
            .setContentIntent(open)
            .setOnlyAlertOnce(true).setSilent(true).setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        try {
            if (Build.VERSION.SDK_INT >= 26) {
                manager.createNotificationChannel(NotificationChannel(
                    CHANNEL, getString(R.string.download_list_title), NotificationManager.IMPORTANCE_LOW,
                ).apply { setSound(null, null); enableVibration(false) })
            }
            val type = if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0
            ServiceCompat.startForeground(this, NOTIFICATION_ID, builder.build(), type)
        } catch (_: RuntimeException) {
            // 个别精简 ROM 禁用前台服务，应用内队列和失败记录仍可用。
            stopSelf()
            return
        }
        running = true
        scope.launch {
            container.downloadDemand.collectLatest { (pending, available) ->
                if (available) return@collectLatest
                // 短暂断网保留任务，长时间无网不常驻。
                delay(if (pending) 120_000L else 500L)
                stopSelf()
            }
        }
        scope.launch {
            val books = container.bookDownloads
            // 沿用同一条静音通知。合并密集的音频进度回调，避免频繁刷新表盘。
            combine(books.tasks, books.progress, books.running) { tasks, progress, id ->
                val task = tasks.firstOrNull { it.id == id && it.status == DownloadStatus.QUEUED }
                if (task == null) null else {
                    val p = progress[id] ?: BookProgress(task.done, 0)
                    val kind = if (task.audio) "听书" else "小说"
                    "$kind · ${p.done}/${task.chapters.size} 章" to p.percent(task.chapters.size)
                }
            }.distinctUntilChanged().conflate().collect { item ->
                if (item == null) {
                    builder.setContentText(getString(R.string.download_notification_hint)).setProgress(0, 0, false)
                } else {
                    builder.setContentText("${item.first} · ${item.second}%").setProgress(100, item.second, false)
                }
                runCatching { manager.notify(NOTIFICATION_ID, builder.build()) }
                delay(1500L)
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int) = START_NOT_STICKY

    override fun onDestroy() {
        running = false
        scope.cancel()
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL = "offline_downloads"
        private const val NOTIFICATION_ID = 731
        private var running = false

        fun startWhileVisible(context: Context) {
            if (running) return
            runCatching {
                ContextCompat.startForegroundService(context, Intent(context, OfflineDownloadService::class.java))
            }
        }
    }
}
