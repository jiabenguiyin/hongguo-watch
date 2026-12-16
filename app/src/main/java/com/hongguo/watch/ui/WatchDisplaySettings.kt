package com.hongguo.watch.ui

import android.content.Context
import android.content.res.Configuration
import android.util.DisplayMetrics
import kotlin.math.min
import kotlin.math.roundToInt

/** App-only display preferences. Read before Activity resources and views are created. */
internal data class WatchDisplaySettings(
    val scalePercent: Int = 100,
    val textPercent: Int = 100,
    val horizontalPercent: Int = AUTO_MARGIN,
    val verticalPercent: Int = AUTO_MARGIN,
    val shape: Shape = Shape.AUTO,
    val scaleMode: ScaleMode = ScaleMode.AUTO,
) {
    enum class Shape { AUTO, ROUND, RECTANGLE }
    enum class ScaleMode { AUTO, SYSTEM, MANUAL }

    fun useRoundLayout(systemRound: Boolean): Boolean = when (shape) {
        Shape.AUTO -> systemRound
        Shape.ROUND -> true
        Shape.RECTANGLE -> false
    }

    fun layoutDensityDpi(context: Context): Int {
        val display = context.resources.displayMetrics
        val config = context.resources.configuration
        val size = WatchUi.windowSize(context)
        return resolveDensity(
            display.densityDpi, size.x, size.y,
            config.isScreenRound,
            (config.uiMode and Configuration.UI_MODE_TYPE_MASK) == Configuration.UI_MODE_TYPE_WATCH,
        )
    }

    fun resolveDensity(
        stockDensity: Int,
        widthPx: Int,
        heightPx: Int,
        systemRound: Boolean,
        watchDevice: Boolean,
    ): Int {
        val edge = min(widthPx, heightPx)
        if (edge <= 0 || stockDensity <= 0) return stockDensity
        return when (scaleMode) {
            ScaleMode.SYSTEM -> stockDensity
            ScaleMode.MANUAL -> effectiveDensity(stockDensity, edge)
            ScaleMode.AUTO -> {
                // 部分方表报告为普通 Android 设备。按像素和形状识别，避免受用户改过的 DPI 影响。
                val watchSize = WatchDisplayGeometry.hasWatchDimensions(widthPx, heightPx)
                if (!watchDevice && !systemRound && !watchSize) return stockDensity
                val round = useRoundLayout(systemRound)
                // 以短边 dp 留出触控和排版空间。圆屏的弧边占用更多空间。
                val minDp = if (round) 260 else 248
                val maxDp = if (round) 308 else 328
                val lower = (edge * DisplayMetrics.DENSITY_DEFAULT + maxDp - 1) / maxDp
                val upper = edge * DisplayMetrics.DENSITY_DEFAULT / minDp
                stockDensity.coerceIn(lower, upper.coerceAtLeast(lower))
            }
        }
    }

    fun withDisplayResources(context: Context): Context {
        val density = layoutDensityDpi(context)
        if (density == context.resources.displayMetrics.densityDpi && textPercent == 100) return context
        val configuration = Configuration().apply {
            densityDpi = density
            fontScale = context.resources.configuration.fontScale * textPercent / 100f
        }
        return context.createConfigurationContext(configuration)
    }

    /** 手动缩放仍以系统 DPI 为基准，保留旧版的滑杆范围和窄屏保护。 */
    fun effectiveDensity(stockDensity: Int, shortSidePx: Int): Int {
        val requested = (stockDensity * (scalePercent / 100f)).roundToInt().coerceAtLeast(1)
        if (shortSidePx <= 0 || requested <= stockDensity) return requested
        // Do not narrow the app's layout below 192dp, or below an already narrower device.
        val layoutLimit = shortSidePx * DisplayMetrics.DENSITY_DEFAULT / 192
        return min(requested, maxOf(stockDensity, layoutLimit))
    }

    fun save(context: Context) {
        preferences(context).edit()
            .putString(SCALE_MODE, scaleMode.name)
            .putInt(SCALE, scalePercent)
            .putInt(TEXT, textPercent)
            .putInt(HORIZONTAL, horizontalPercent)
            .putInt(VERTICAL, verticalPercent)
            .putString(SHAPE, shape.name)
            .apply()
    }

    companion object {
        const val MIN_SCALE = 80
        const val MAX_SCALE = 145
        const val MIN_TEXT = 85
        const val MAX_TEXT = 135
        const val AUTO_MARGIN = -1
        // 方屏快捷按钮与原有上下边距滑杆共用同一个值，旧设置无需迁移。
        const val FULL_MARGIN = 2
        const val GUARDED_MARGIN = 10
        const val MAX_MARGIN = 20
        const val SIZE_STEP = 5

        fun maximumScalePercent(stockDensity: Int, shortSidePx: Int): Int {
            if (stockDensity <= 0 || shortSidePx <= 0) return MAX_SCALE
            val limit = maxOf(stockDensity, shortSidePx * DisplayMetrics.DENSITY_DEFAULT / 192)
            return (MAX_SCALE downTo 100 step SIZE_STEP).first { percent ->
                (stockDensity * (percent / 100f)).roundToInt() <= limit
            }
        }

        private const val SCALE_MODE = "scale_mode"
        private const val SCALE = "scale"
        private const val TEXT = "text"
        private const val HORIZONTAL = "horizontal"
        private const val VERTICAL = "vertical"
        private const val SHAPE = "shape"

        private fun preferences(context: Context) =
            context.getSharedPreferences("watch_display", Context.MODE_PRIVATE)

        fun restoredScaleMode(saved: String?, oldScale: Int, oldText: Int): ScaleMode =
            ScaleMode.entries.firstOrNull { it.name == saved }
                ?: if (oldScale != 100 || oldText != 100) ScaleMode.MANUAL else ScaleMode.AUTO

        fun load(context: Context): WatchDisplaySettings {
            val prefs = preferences(context)
            val scale = prefs.getInt(SCALE, 100).coerceIn(MIN_SCALE, MAX_SCALE)
            val text = prefs.getInt(TEXT, 100).coerceIn(MIN_TEXT, MAX_TEXT)
            return WatchDisplaySettings(
                scalePercent = scale,
                textPercent = text,
                scaleMode = restoredScaleMode(prefs.getString(SCALE_MODE, null), scale, text),
                horizontalPercent = prefs.getInt(HORIZONTAL, AUTO_MARGIN).coerceIn(AUTO_MARGIN, MAX_MARGIN),
                verticalPercent = prefs.getInt(VERTICAL, AUTO_MARGIN).coerceIn(AUTO_MARGIN, MAX_MARGIN),
                shape = Shape.entries.firstOrNull { it.name == prefs.getString(SHAPE, null) } ?: Shape.AUTO,
            )
        }

        /** Preserve the old round-screen switch the first time the new settings are used. */
        fun migrateShape(context: Context, oldRound: Boolean?) {
            if (oldRound == null) return
            val prefs = preferences(context)
            if (!prefs.contains(SHAPE)) {
                val shape = if (oldRound) Shape.ROUND else Shape.RECTANGLE
                prefs.edit().putString(SHAPE, shape.name).apply()
            }
        }
    }
}
