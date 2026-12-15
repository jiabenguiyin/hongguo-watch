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
            // 实时进度只在下载列表可见时刷新，避免逐集发送系统通知或额外请求通知权限。
            queue.hasWork.combine(queue.network) { pending, network -> pending to network }
                .distinctUntilChanged().collectLatest { (pending, network) ->
                    if (pending && network == DownloadNetwork.READY) return@collectLatest
                    // 短暂断网保留任务，长时间无网不常驻。任务恢复会取消这里的延时。
                    delay(if (pending) 120_000L else 500L)
                    stopSelf()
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
