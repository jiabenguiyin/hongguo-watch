package com.hongguo.watch.data

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.TaskStackBuilder
import androidx.core.content.ContextCompat
import com.hongguo.watch.R
import com.hongguo.watch.ui.DetailActivity
import com.hongguo.watch.ui.MainActivity

/**
 * 手表端「新剧上线提醒」通知渠道与推送器。
 *
 * - Android 8.0+ 自动创建独立通知渠道（[CHANNEL_ID]）。
 * - Android 13+ 发送前检查 `POST_NOTIFICATIONS` 权限，未授权时不强弹、不崩溃。
 * - 点开通知通过 [TaskStackBuilder] 直达剧集详情页，返回键回到首页。
 */
internal object ReservationNotificationCenter {
    const val CHANNEL_ID = "reservation_online"
    private const val NOTIFICATION_BASE_ID = 74000

    fun ensureChannel(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        val existing = manager.getNotificationChannel(CHANNEL_ID)
        if (existing != null) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            context.getString(R.string.reservation_notify_channel_name),
            NotificationManager.IMPORTANCE_DEFAULT,
        ).apply {
            description = context.getString(R.string.reservation_notify_channel_desc)
            enableVibration(true)
        }
        manager.createNotificationChannel(channel)
    }

    fun hasRuntimePermission(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return true
        return ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.POST_NOTIFICATIONS,
        ) == PackageManager.PERMISSION_GRANTED
    }

    fun canPostNotifications(context: Context): Boolean {
        if (!hasRuntimePermission(context)) return false
        return runCatching { NotificationManagerCompat.from(context).areNotificationsEnabled() }
            .getOrDefault(true)
    }

    fun postReleasedAlerts(context: Context, alerts: List<ReleasedReservation>): Int {
        if (alerts.isEmpty() || !canPostNotifications(context)) return 0
        ensureChannel(context)
        val nm = NotificationManagerCompat.from(context)
        var posted = 0
        for (alert in alerts) {
            val detailIntent = Intent(context, DetailActivity::class.java).apply {
                putExtra(DetailActivity.EXTRA_SERIES_ID, alert.seriesId)
                putExtra(DetailActivity.EXTRA_SERIES_TITLE, alert.title)
                putExtra(DetailActivity.EXTRA_COVER, alert.cover)
                putExtra(DetailActivity.EXTRA_EXPLICITLY_UPCOMING, false)
            }
            val mainIntent = Intent(context, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            }
            val requestCode = notificationIdFor(alert.seriesId)
            val pendingIntent = TaskStackBuilder.create(context)
                .addNextIntent(mainIntent)
                .addNextIntent(detailIntent)
                .getPendingIntent(
                    requestCode,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                ) ?: continue

            val title = context.getString(R.string.reservation_notify_title, alert.title)
            val body = if (alert.episodeCount > 0) {
                context.getString(R.string.reservation_notify_body_episodes, alert.episodeCount)
            } else {
                context.getString(R.string.reservation_notify_body_generic)
            }
            val notification = NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_reservation_bell)
                .setContentTitle(title)
                .setContentText(body)
                .setStyle(NotificationCompat.BigTextStyle().bigText(body))
                .setPriority(NotificationCompat.PRIORITY_DEFAULT)
                .setCategory(NotificationCompat.CATEGORY_RECOMMENDATION)
                .setAutoCancel(true)
                .setContentIntent(pendingIntent)
                .build()

            try {
                nm.notify(requestCode, notification)
                posted += 1
            } catch (_: SecurityException) {
                // 权限被系统收回时安静放弃
            }
        }
        return posted
    }

    private fun notificationIdFor(seriesId: String): Int {
        val hash = seriesId.hashCode() and 0x0FFF
        return NOTIFICATION_BASE_ID + hash
    }
}
