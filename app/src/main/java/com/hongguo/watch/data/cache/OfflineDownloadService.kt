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
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/** 仅用户发起的离线任务需要前台优先级。无常驻、无声音、无亮屏或周期唤醒。 */
internal class OfflineDownloadService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val queue get() = (application as HongguoWatchApp).container.downloads
    private val manager by lazy { getSystemService(NotificationManager::class.java) }
    private val builder by lazy {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, DownloadsActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_watch_download)
            .setContentTitle(getString(R.string.download_list_title))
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
            ServiceCompat.startForeground(
                this, NOTIFICATION_ID, builder.build(), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
            )
        } catch (_: RuntimeException) {
            // 个别精简 ROM 禁用前台服务，应用内队列和失败记录仍可用。
            stopSelf()
            return
        }
        running = true
        scope.launch {
            val pending = queue.tasks.map { list -> list.count { it.status == DownloadStatus.QUEUED } }
            pending.combine(queue.network) { count, network -> count to network }
                .distinctUntilChanged().collectLatest { (count, network) ->
                    if (count == 0) {
                        // 避免相邻批次交接时反复创建通知。
                        delay(500)
                        stopSelf()
                    } else {
                        val text = when (network) {
                            DownloadNetwork.READY -> getString(R.string.download_pending_count, count)
                            DownloadNetwork.WAIT_WIFI -> getString(R.string.download_wait_wifi)
                            DownloadNetwork.OFFLINE -> getString(R.string.download_wait_network)
                        }
                        runCatching { manager.notify(NOTIFICATION_ID, builder.setContentText(text).build()) }
                        if (network != DownloadNetwork.READY) {
                            delay(120_000)
                            stopSelf()
                        }
                    }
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
