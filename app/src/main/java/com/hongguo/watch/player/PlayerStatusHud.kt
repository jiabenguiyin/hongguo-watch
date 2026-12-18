// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.player

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.view.View
import android.widget.ImageView
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import com.hongguo.watch.R
import com.hongguo.watch.ui.WatchStatusFormat
import com.hongguo.watch.ui.WatchToolbarClock
import kotlin.math.max
import kotlin.math.min

/** 播放器顶栏播放来源 / 网络类型状态（时间左侧图标）。 */
enum class PlaybackSourceKind {
    LOCAL_CACHE,
    WIFI,
    CELLULAR,
    OFFLINE,
}

/**
 * 播放器手表状态条：播放来源/网络图标 + 当前时间 + 电量%（充电时着色）。
 * 挂在控件叠层内，随 chrome 同显隐（含锁定藏栏）；勿单独常驻画面。
 * TIME_TICK / BATTERY_CHANGED / NetworkCallback 生命周期内注册、离开注销。
 */
class PlayerStatusHud(
    private val activity: Activity,
    private val strip: View,
    private val timeView: TextView,
    private val batteryIcon: ImageView,
    private val batteryText: TextView,
    private val sourceIcon: ImageView? = null,
    private val onNetworkChange: () -> Unit = {},
) : DefaultLifecycleObserver {
    private val clock = WatchToolbarClock(activity, timeView)
    private val batteryDrawable = BatteryIconDrawable(
        initialColor = ContextCompat.getColor(activity, R.color.text_primary),
    )
    private val connectivityManager =
        activity.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
    private var batteryRegistered = false
    private var networkRegistered = false
    private var lastPercent = -1
    private var lastCharging = false
    private var playingFromCache = false
    private var lastSourceKind: PlaybackSourceKind? = null

    private val batteryReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent == null) return
            applyBatteryIntent(intent)
        }
    }

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            postRefreshSource()
        }

        override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
            postRefreshSource()
        }

        override fun onLost(network: Network) {
            postRefreshSource()
        }
    }

    init {
        batteryIcon.clearColorFilter()
        batteryIcon.setImageDrawable(batteryDrawable)
        (activity as LifecycleOwner).lifecycle.addObserver(this)
        refreshBatterySticky()
        refreshSourceIcon()
    }

    /** 与控件栏同步显隐；锁定态应由控件叠层一并隐藏。 */
    fun setVisible(visible: Boolean) {
        strip.visibility = if (visible) View.VISIBLE else View.GONE
    }

    /** 更新是否为本地离线缓存播放；离线播放时固定显示绿色本地图标，不显示网络图标。 */
    fun setLocalCachePlayback(fromCache: Boolean) {
        if (playingFromCache == fromCache && lastSourceKind != null) return
        playingFromCache = fromCache
        refreshSourceIcon()
    }

    override fun onStart(owner: LifecycleOwner) {
        registerBattery()
        registerNetwork()
        refreshBatterySticky()
        refreshSourceIcon()
        clock.refresh()
    }

    override fun onStop(owner: LifecycleOwner) {
        unregisterBattery()
        unregisterNetwork()
    }

    override fun onDestroy(owner: LifecycleOwner) {
        unregisterBattery()
        unregisterNetwork()
        owner.lifecycle.removeObserver(this)
    }

    private fun registerNetwork() {
        if (networkRegistered || sourceIcon == null) return
        val cm = connectivityManager ?: return
        runCatching {
            cm.registerDefaultNetworkCallback(networkCallback)
            networkRegistered = true
        }
    }

    private fun unregisterNetwork() {
        if (!networkRegistered) return
        val cm = connectivityManager
        if (cm != null) {
            runCatching { cm.unregisterNetworkCallback(networkCallback) }
        }
        networkRegistered = false
    }

    private fun postRefreshSource() {
        val icon = sourceIcon ?: return
        icon.post {
            refreshSourceIcon()
            onNetworkChange()
        }
    }

    private fun refreshSourceIcon() {
        val icon = sourceIcon ?: return
        val kind = detectCurrentSourceKind()
        if (kind == lastSourceKind) return
        lastSourceKind = kind
        val (drawableRes, colorRes, cdRes) = when (kind) {
            PlaybackSourceKind.LOCAL_CACHE -> Triple(
                R.drawable.ic_status_local_cache,
                R.color.rating_good,
                R.string.cd_play_source_local,
            )
            PlaybackSourceKind.WIFI -> Triple(
                R.drawable.ic_status_wifi,
                R.color.text_primary,
                R.string.cd_play_source_wifi,
            )
            PlaybackSourceKind.CELLULAR -> Triple(
                R.drawable.ic_status_cellular,
                R.color.status_cellular,
                R.string.cd_play_source_cellular,
            )
            PlaybackSourceKind.OFFLINE -> Triple(
                R.drawable.ic_status_offline,
                R.color.text_secondary,
                R.string.cd_play_source_offline,
            )
        }
        icon.setImageResource(drawableRes)
        icon.setColorFilter(ContextCompat.getColor(activity, colorRes))
        icon.contentDescription = activity.getString(cdRes)
        icon.visibility = View.VISIBLE
    }

    private fun detectCurrentSourceKind(): PlaybackSourceKind {
        if (playingFromCache) return PlaybackSourceKind.LOCAL_CACHE
        val cm = connectivityManager ?: return PlaybackSourceKind.OFFLINE
        val caps = runCatching { cm.getNetworkCapabilities(cm.activeNetwork) }.getOrNull()
            ?: return PlaybackSourceKind.OFFLINE
        val hasInternet = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        val hasWifi = hasInternet && (
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
            )
        val hasCellular = hasInternet && caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
        return resolvePlaybackSourceKind(
            playingFromCache = false,
            hasWifi = hasWifi,
            hasCellular = hasCellular,
            hasOtherInternet = hasInternet,
        )
    }

    companion object {
        internal fun resolvePlaybackSourceKind(
            playingFromCache: Boolean,
            hasWifi: Boolean,
            hasCellular: Boolean,
            hasOtherInternet: Boolean,
        ): PlaybackSourceKind = when {
            playingFromCache -> PlaybackSourceKind.LOCAL_CACHE
            hasWifi -> PlaybackSourceKind.WIFI
            hasCellular -> PlaybackSourceKind.CELLULAR
            hasOtherInternet -> PlaybackSourceKind.WIFI
            else -> PlaybackSourceKind.OFFLINE
        }
    }

    private fun registerBattery() {
        if (batteryRegistered) return
        val filter = IntentFilter(Intent.ACTION_BATTERY_CHANGED)
        ContextCompat.registerReceiver(
            activity,
            batteryReceiver,
            filter,
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        batteryRegistered = true
    }

    private fun unregisterBattery() {
        if (!batteryRegistered) return
        runCatching { activity.unregisterReceiver(batteryReceiver) }
        batteryRegistered = false
    }

    private fun refreshBatterySticky() {
        val sticky = runCatching {
            ContextCompat.registerReceiver(
                activity,
                null,
                IntentFilter(Intent.ACTION_BATTERY_CHANGED),
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
        }.getOrNull()
        if (sticky != null) {
            applyBatteryIntent(sticky)
        } else {
            // 极少设备无 sticky：退回 BatteryManager 容量
            val bm = activity.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
            val pct = bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: -1
            if (pct in 0..100) {
                bindBattery(pct, charging = false)
            }
        }
    }

    private fun applyBatteryIntent(intent: Intent) {
        val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
        if (level < 0) return
        val percent = WatchStatusFormat.batteryPercent(level, scale)
        val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, BatteryManager.BATTERY_STATUS_UNKNOWN)
        val plugged = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0)
        val charging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
            status == BatteryManager.BATTERY_STATUS_FULL ||
            plugged != 0
        bindBattery(percent, charging)
    }

    private fun bindBattery(percent: Int, charging: Boolean) {
        if (percent == lastPercent && charging == lastCharging) return
        lastPercent = percent
        lastCharging = charging
        batteryText.text = WatchStatusFormat.formatBatteryPercent(percent)
        val colorRes = when {
            charging -> R.color.rating_good
            percent <= 20 -> R.color.accent
            else -> R.color.text_primary
        }
        val color = ContextCompat.getColor(activity, colorRes)
        batteryText.setTextColor(color)
        batteryDrawable.update(percent = percent, color = color)
        batteryIcon.invalidate()
        batteryIcon.contentDescription = if (charging) {
            activity.getString(R.string.cd_battery_charging, percent)
        } else {
            activity.getString(R.string.cd_battery, percent)
        }
        batteryText.contentDescription = batteryIcon.contentDescription
    }
}

/**
 * 自绘电池图标：外框 + 正极凸起 + 按实时电量比例裁切的内部填充。
 * 不使用 LayerDrawable+ClipDrawable+ImageView.setColorFilter，避免 API 28 上
 * ImageView.applyColorMod() 触发 LayerDrawable.mutate() 克隆子 Drawable 导致电量条冻结。
 */
internal class BatteryIconDrawable(
    initialColor: Int,
) : Drawable() {
    private var percent: Int = 0
    private var tintColor: Int = initialColor

    private val outlinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = initialColor
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = initialColor
    }
    private val bodyRect = RectF()
    private val capRect = RectF()
    private val fillRect = RectF()

    fun update(percent: Int, color: Int) {
        val clamped = percent.coerceIn(0, 100)
        if (clamped == this.percent && color == this.tintColor) return
        this.percent = clamped
        this.tintColor = color
        outlinePaint.color = color
        fillPaint.color = color
        invalidateSelf()
    }

    override fun draw(canvas: Canvas) {
        val b = bounds
        val w = b.width().toFloat()
        val h = b.height().toFloat()
        if (w <= 0f || h <= 0f) return

        val unit = min(w / 16f, h / 10f)
        val stroke = max(1f, unit * 1.1f)
        outlinePaint.strokeWidth = stroke

        val bodyOuterRight = b.left + w * BODY_WIDTH_RATIO
        bodyRect.set(
            b.left + stroke / 2f,
            b.top + stroke / 2f,
            bodyOuterRight - stroke / 2f,
            b.bottom - stroke / 2f,
        )
        val bodyRadius = max(1f, unit * 1.4f)
        canvas.drawRoundRect(bodyRect, bodyRadius, bodyRadius, outlinePaint)

        capRect.set(
            b.left + w * CAP_LEFT_RATIO,
            b.top + h * CAP_VERTICAL_INSET_RATIO,
            b.right.toFloat(),
            b.bottom - h * CAP_VERTICAL_INSET_RATIO,
        )
        val capRadius = max(0.8f, unit * 0.6f)
        canvas.drawRoundRect(capRect, capRadius, capRadius, fillPaint)

        val gap = max(1f, stroke * 0.85f)
        val innerLeft = b.left + stroke + gap
        val innerTop = b.top + stroke + gap
        val innerRight = bodyOuterRight - stroke - gap
        val innerBottom = b.bottom - stroke - gap
        val innerWidth = (innerRight - innerLeft).coerceAtLeast(0f)
        val fillWidth = fillWidthPx(percent, innerWidth)
        if (fillWidth > 0f && innerBottom > innerTop) {
            fillRect.set(innerLeft, innerTop, innerLeft + fillWidth, innerBottom)
            val fillRadius = max(0.5f, unit * 0.45f)
            canvas.drawRoundRect(fillRect, fillRadius, fillRadius, fillPaint)
        }
    }

    override fun mutate(): Drawable = this

    override fun setAlpha(alpha: Int) {
        outlinePaint.alpha = alpha
        fillPaint.alpha = alpha
        invalidateSelf()
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        outlinePaint.colorFilter = colorFilter
        fillPaint.colorFilter = colorFilter
        invalidateSelf()
    }

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT

    companion object {
        private const val BODY_WIDTH_RATIO = 0.84f
        private const val CAP_LEFT_RATIO = 0.89f
        private const val CAP_VERTICAL_INSET_RATIO = 0.27f
        private const val MIN_VISIBLE_FILL_PX = 1.5f

        /** 按 [WatchStatusFormat.batteryDrawableLevel] 算内部填充宽度；1..100% 保证低电仍有可见细条。 */
        internal fun fillWidthPx(percent: Int, innerWidthPx: Float): Float {
            if (innerWidthPx <= 0f) return 0f
            val level = WatchStatusFormat.batteryDrawableLevel(percent)
            if (level <= 0) return 0f
            val scaled = innerWidthPx * (level / 10_000f)
            return min(innerWidthPx, max(MIN_VISIBLE_FILL_PX, scaled))
        }
    }
}
