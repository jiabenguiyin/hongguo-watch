package com.hongguo.watch.ui

import android.app.Activity
import android.content.Context
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Point
import android.hardware.display.DisplayManager
import android.os.Build
import android.util.TypedValue
import android.view.Display
import android.view.Gravity
import android.view.RoundedCorner
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.widget.TextViewCompat
import com.hongguo.watch.R
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** 手表小屏度量与沉浸式辅助（含纯圆盘屏）。 */
object WatchUi {
    data class HomeNavigation(val bar: View, val minimumWidthPx: Int)

    fun widthDp(context: Context): Int {
        val metrics = context.resources.displayMetrics
        return (metrics.widthPixels / metrics.density).roundToInt()
    }

    fun heightDp(context: Context): Int {
        val metrics = context.resources.displayMetrics
        return (metrics.heightPixels / metrics.density).roundToInt()
    }

    fun isCompactWatch(context: Context): Boolean {
        val platform = context.applicationContext.resources
        val density = platform.displayMetrics.density
        val metrics = context.resources.displayMetrics
        val shortest = (min(metrics.widthPixels, metrics.heightPixels) / density).roundToInt()
        val config = platform.configuration
        val smallWatch = WatchDisplayGeometry.hasWatchDimensions(metrics.widthPixels, metrics.heightPixels)
        return shortest <= 360 ||
            smallWatch ||
            config.smallestScreenWidthDp in 1..360 ||
            (config.uiMode and Configuration.UI_MODE_TYPE_MASK) == Configuration.UI_MODE_TYPE_WATCH
    }

    /**
     * 自动圆屏检测。仅信任系统 [Configuration.isScreenRound]；
     * **不再**把极小正方屏近似成圆盘——CD12 Max 等方屏大圆角机会被误判，
     * 导致默认边距过大或布局错位。方屏大圆角改走 [needsCornerSafeInset]。
     * 设置里「圆屏适配」仍可强制开/关。
     */
    fun isRoundScreen(context: Context): Boolean {
        val config = context.resources.configuration
        return Build.VERSION.SDK_INT >= 23 && config.isScreenRound
    }

    /**
     * 布局是否按圆屏处理：设置强制开/关优先，否则跟随 [isRoundScreen]。
     */
    fun useRoundLayout(context: Context): Boolean =
        WatchDisplaySettings.load(context).useRoundLayout(isRoundScreen(context))

    fun useCompactRoundLayout(context: Context): Boolean =
        useRoundLayout(context) && (availableWidthDp(context) < 205 || heightDp(context) < 255)

    fun isRectangularWatch(context: Context): Boolean {
        val size = windowSize(context)
        return WatchDisplayGeometry.isRectangularWatch(size.x, size.y, isCompactWatch(context), useRoundLayout(context))
    }

    /**
     * 普通方屏但大圆角（如 CD12 Max / 华强北方表）：四角仍会裁切 chrome，
     * 不能只靠「圆屏适配」开关。
     */
    fun needsCornerSafeInset(context: Context): Boolean = isCompactWatch(context)

    internal fun preferredInsets(context: Context): WatchDisplayGeometry.PreferredInsets {
        val metrics = context.resources.displayMetrics
        val settings = WatchDisplaySettings.load(context)
        return WatchDisplayGeometry.preferredInsets(
            widthPx = metrics.widthPixels,
            heightPx = metrics.heightPixels,
            platformDensity = if (settings.scaleMode == WatchDisplaySettings.ScaleMode.AUTO ||
                context is DisplaySettingsActivity
            ) metrics.density else context.applicationContext.resources.displayMetrics.density,
            layoutDensity = metrics.density,
            round = settings.useRoundLayout(isRoundScreen(context)),
            compact = needsCornerSafeInset(context),
            horizontalPercent = settings.horizontalPercent,
            verticalPercent = settings.verticalPercent,
        )
    }

    fun edgeInsetPx(context: Context): Int = preferredInsets(context).horizontal

    fun availableWidthDp(context: Context): Int =
        (widthDp(context) - 2 * (edgeInsetPx(context) / context.resources.displayMetrics.density)).roundToInt()
            .coerceAtLeast(1)

    internal fun hasShortViewport(context: Context): Boolean =
        WatchPresentation.shortViewport(heightDp(context), availableWidthDp(context))

    internal fun navigationHeight(context: Context): Int =
        dp(context, WatchPresentation.navigationHeightDp(useRoundLayout(context), hasShortViewport(context)).toFloat())

    /** 圆屏 / 大圆角方屏侧栏额外内收，避免贴圆弧。 */
    fun sideMeterMarginPx(context: Context): Int {
        val base = edgeInsetPx(context)
        if (WatchDisplaySettings.load(context).horizontalPercent >= 0) return base
        return when {
            useRoundLayout(context) -> (base * 0.85f).roundToInt()
            needsCornerSafeInset(context) -> (base * 0.7f).roundToInt().coerceAtLeast(dp(context, 8f))
            else -> dp(context, 6f)
        }
    }

    fun dp(context: Context, value: Float): Int {
        return TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value,
            context.resources.displayMetrics,
        ).roundToInt()
    }

    /** 仅供固定尺寸的短按钮使用。保留当前字号上限与点击范围，空间不够时才缩字。 */
    fun fitButtonLabel(button: TextView) {
        val preferred = button.textSize.roundToInt()
        val minimum = dp(button.context, 8f).coerceAtLeast(1)
        button.maxLines = 1
        if (preferred > minimum) {
            TextViewCompat.setAutoSizeTextTypeUniformWithConfiguration(
                button, minimum, preferred, 1, TypedValue.COMPLEX_UNIT_PX,
            )
        }
    }

    /** 方表的书架和书城共用一行返回键、标题、操作和时间。先分配宽度，避免大字挤掉标题。 */
    internal fun fitBookToolbar(title: TextView, clock: TextView, vararg actions: TextView) {
        val context = title.context
        if (!isRectangularWatch(context) || windowSize(context).x > dp(context, 360f)) return
        val height = context.resources.getDimensionPixelSize(R.dimen.watch_top_h)
        fun fit(label: TextView, weight: Float, paddingDp: Float) {
            val params = label.layoutParams as LinearLayout.LayoutParams
            params.width = 0
            params.height = height
            params.weight = weight
            params.marginStart = 0
            label.layoutParams = params
            label.gravity = Gravity.CENTER
            val horizontal = dp(context, paddingDp)
            label.setPadding(horizontal, 0, horizontal, 0)
            fitButtonLabel(label)
        }
        // 「小说书城」四字，「书架」两字。时钟留足五个半角字符的宽度。
        fit(title, if (actions.size == 1) 2.12f else 1.12f, 1f)
        actions.forEach { fit(it, 1f, 2f) }
        fit(clock, 1.16f, 1f)
    }

    /**
     * 手表弹窗可用宽度：屏幕宽减去两侧圆角安全边，避免窄面板 + 底栏按钮被裁。
     */
    fun dialogContentWidthPx(context: Context): Int {
        val metrics = context.resources.displayMetrics
        return WatchDialogLayout.contentWidthPx(
            screenWidthPx = metrics.widthPixels,
            edgeInsetPx = edgeInsetPx(context),
            minWidthPx = dp(context, 200f),
        )
    }

    /**
     * 更新说明区最大高度：为标题/元信息/三键预留空间，保证按钮始终可见。
     */
    fun updateNotesMaxHeightPx(context: Context): Int {
        val metrics = context.resources.displayMetrics
        return WatchDialogLayout.notesMaxHeightPx(
            screenHeightPx = metrics.heightPixels,
            reservedPx = dp(context, 220f),
            minHeightPx = dp(context, 72f),
        )
    }

    fun episodeColumns(context: Context): Int {
        val w = widthDp(context)
        val preferred = when {
            w < 280 -> 4
            w < 360 -> 5
            else -> 6
        }
        return preferred.coerceAtMost((availableWidthDp(context) / 43).coerceAtLeast(2))
    }

    fun applyImmersive(activity: Activity) {
        val window = activity.window
        // 与 fitsSystemWindows=false 一致：内容可画入系统栏区域，由各页自行 padding。
        // 不使用 FLAG_LAYOUT_NO_LIMITS（会打乱 inset 与刘海避让）。
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.TRANSPARENT
        if (Build.VERSION.SDK_INT >= 28) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller.hide(WindowInsetsCompat.Type.systemBars())
    }

    /** Restore only this focused window. Do not intercept touches, change navigation mode
     * or fight a system gesture while the keyboard is open. */
    internal fun restoreImmersiveOnFocus(window: Window) {
        val decor = window.decorView
        decor.post {
            if (!decor.isAttachedToWindow || !decor.hasWindowFocus()) return@post
            val insets = ViewCompat.getRootWindowInsets(decor) ?: return@post
            if (insets.isVisible(WindowInsetsCompat.Type.ime())) return@post
            val nav = WindowInsetsCompat.Type.navigationBars()
            val stable = insets.getInsetsIgnoringVisibility(nav).bottom
            val tappable = insets.getInsets(WindowInsetsCompat.Type.tappableElement()).bottom
            // Some Android 11 three-button builds drop the sticky flag on the first frame.
            if (WatchDisplayGeometry.needsThreeButtonFallback(Build.VERSION.SDK_INT, stable, tappable)) {
                restoreStickyFlags(decor)
            }
            if (insets.isVisible(nav) || insets.isVisible(WindowInsetsCompat.Type.statusBars())) {
                WindowInsetsControllerCompat(window, decor).apply {
                    systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                    hide(WindowInsetsCompat.Type.systemBars())
                }
            }
        }
    }

    @Suppress("DEPRECATION")
    internal fun restoreStickyFlags(decor: View) {
        val old = decor.systemUiVisibility
        val flags = old or View.SYSTEM_UI_FLAG_LAYOUT_STABLE or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
            View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_FULLSCREEN or
            View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
        if (flags != old) decor.systemUiVisibility = flags
    }

    /**
     * 手表安全边距。小屏沉浸式时**忽略** systemBars inset——
     * 系统栏已隐藏，若仍按其高度 padding，底 Tab 会被挤出可视区。
     *
     * @param bottomChromeContentPadding 为 true 时，底栏用与设置页相同的四角几何，
     * 但以 **padding** 内收文字（全宽底色保留，避免 margin 挤成悬浮灰条）。
     * 显示设置保存钮等仍默认 false（整钮 margin 内收）。
     * @param pillHeight 底部胶囊按钮的高度（像素），用于计算两端圆弧能安全放下的宽度。
     */
    fun applySafePadding(
        view: View,
        topChrome: View? = null,
        bottomChrome: View? = null,
        bottomChromeContentPadding: Boolean = false,
        pillHeight: Int = 0,
        roundHomeNavigation: HomeNavigation? = null,
        scrollBodies: List<ViewGroup> = emptyList(),
    ) {
        val roundClock = if (view is LinearLayout && view.orientation == LinearLayout.VERTICAL &&
            useRoundLayout(view.context)
        ) WatchToolbarClock.moveToRoundHeader(view) else null

        fun apply(insets: WindowInsetsCompat?) {
            val context = view.context
            val preferred = preferredInsets(context)
            val compact = isCompactWatch(context)
            val types = WindowInsetsCompat.Type.displayCutout() or
                if (compact) 0 else WindowInsetsCompat.Type.systemBars()
            val system = insets?.getInsets(types) ?: Insets.NONE
            val left = max(preferred.horizontal, system.left)
            val right = max(preferred.horizontal, system.right)
            var top = max(preferred.top, system.top)
            var bottom = max(preferred.vertical, system.bottom)
            if (topChrome != null || bottomChrome != null || roundClock != null || scrollBodies.isNotEmpty()) {
                val settings = WatchDisplaySettings.load(context)
                // Resource metrics may exclude the hidden navigation bar, making a square watch look tall or wide.
                val size = windowSize(context)
                val round = settings.useRoundLayout(isRoundScreen(context))
                val shortEdge = min(size.x, size.y)
                val rectangular = WatchDisplayGeometry.isRectangularWatch(size.x, size.y, compact, round)
                val fallback = WatchDisplayGeometry.fallbackCornerRadius(
                    size.x, size.y, round, compact,
                )
                val fitRoundBars = round && settings.horizontalPercent < 0
                // 首页另有列表、海报和「我的」共用的视口。其余页面只放宽卡片所在的容器。
                if (round && roundHomeNavigation == null) {
                    val extra = RoundListMotion.cardExpansion(
                        shortEdge, context.resources.displayMetrics.density, preferred.horizontal,
                        max(system.left, system.right), fitRoundBars,
                    )
                    view.applyRoundCardWidth(extra)
                }
                if (fitRoundBars) {
                    val desired = WatchPresentation.roundPageInset(
                        shortEdge, context.resources.displayMetrics.density,
                        context.resources.getDimension(R.dimen.watch_title),
                        roundHomeNavigation?.minimumWidthPx ?: 0,
                    )
                    // 手调为 0 时也不能让可用弦长变成 0。手动加大的边距始终保留。
                    val minimum = WatchDisplayGeometry.roundRowInset(shortEdge, dp(context, 128f))
                        .coerceAtMost(desired)
                    fun endInset(current: Int, systemMinimum: Int) = maxOf(
                        systemMinimum,
                        if (settings.verticalPercent < 0) desired else maxOf(current, minimum),
                    )
                    if (topChrome != null) top = endInset(top, system.top)
                    if (bottomChrome != null) bottom = endInset(bottom, system.bottom)
                }
                val clearance = dp(context, 2f)
                val guardFixedBars = rectangular && pillHeight > 0 && fallback > 0 &&
                    settings.verticalPercent < 0 && settings.horizontalPercent < 0
                fun barInsets(
                    reported: Int, vertical: Int, systemInset: Int, dockHeight: Int = 0,
                ): WatchDisplayGeometry.BarInsets {
                    if (rectangular) {
                        return WatchDisplayGeometry.rectangularBar(
                            shortEdge, reported, clearance, systemInset,
                            customInset = vertical.takeIf { settings.verticalPercent >= 0 },
                            dockHeight = dockHeight,
                        )
                    }
                    val radius = if (round || reported == 0) fallback else reported
                    val safe = WatchDisplayGeometry.barVerticalInset(
                        vertical, shortEdge, radius, settings.verticalPercent < 0 && !fitRoundBars,
                    )
                    val arc = WatchDisplayGeometry.cornerSideInset(radius, safe)
                    return WatchDisplayGeometry.BarInsets(safe, if (arc > 0) arc + clearance else 0)
                }
                if (topChrome != null) {
                    val reported = roundedCornerRadius(insets, upper = true)
                    val safe = barInsets(reported, top, system.top)
                    top = safe.vertical
                    val side = when {
                        guardFixedBars && reported == 0 -> max(safe.side,
                            WatchDisplayGeometry.cornerSideInset(fallback, top + dp(context, 12f)) + clearance)
                        rectangular || settings.horizontalPercent < 0 -> safe.side
                        else -> 0
                    }
                    applyBarSides(topChrome, left, right, side)
                    if (round && roundHomeNavigation != null) {
                        applyBarSides(roundHomeNavigation.bar, left, right, side)
                    }
                }
                if (bottomChrome != null) {
                    val reported = roundedCornerRadius(insets, upper = false)
                    // On watches the bottom follows the glass shape and cutout. A phantom
                    // navigation strip must not shift the controls or shrink the scroll area.
                    val customRoundDock = round && roundHomeNavigation != null && !fitRoundBars
                    val baseline = if (customRoundDock) {
                        WatchDisplayGeometry.roundDock(shortEdge, pillHeight, bottom, dp(context, 132f), clearance)
                    } else {
                        barInsets(reported, bottom, system.bottom, dockHeight = pillHeight)
                    }
                    val safe = if (guardFixedBars && reported == 0) {
                        WatchDisplayGeometry.fixedActionInsets(shortEdge, fallback, pillHeight, clearance, baseline)
                    } else baseline
                    bottom = safe.vertical
                    val side = if (rectangular || customRoundDock || settings.horizontalPercent < 0) safe.side else 0
                    applyBarSides(bottomChrome, left, right, side, bottomChromeContentPadding)
                }
                if (roundClock != null) {
                    WatchToolbarClock.fitRoundHeader(roundClock, shortEdge, system.top, top)
                    top = 0
                }
                // 让列表使用整个视口，只在滚到末尾时用内容内边距保护最后一行。
                if (scrollBodies.isNotEmpty() && (round || rectangular)) {
                    val end = if (rectangular) {
                        val radius = WatchDisplayGeometry.rectangularRadius(shortEdge, roundedCornerRadius(insets, false))
                        max(bottom, WatchDisplayGeometry.cornerSideInset(radius, min(left, right)) + clearance)
                    } else {
                        // 圆屏滚到底部时，让满宽选项卡片底部完全露出在可见弦长内，不被底弧裁切
                        val radius = (shortEdge / 2).coerceAtLeast(1)
                        max(bottom, WatchDisplayGeometry.cornerSideInset(radius, min(left, right)) + clearance)
                    }
                    for (body in scrollBodies) {
                        if (body is android.widget.ScrollView && body.childCount > 0) {
                            // WearOS / 高版本 ScrollView 在子内容本身高度低于视口高度时，仅设外层 paddingBottom 可能无法触发滑动；
                            // 将底部安全留白落在内容容器上，确保滚动范围稳定生效且末项可滚出圆弧裁切区。
                            body.setPadding(body.paddingLeft, body.paddingTop, body.paddingRight, 0)
                            val child = body.getChildAt(0)
                            child.setPadding(child.paddingLeft, child.paddingTop, child.paddingRight, end)
                        } else {
                            body.clipToPadding = false
                            body.setPadding(body.paddingLeft, body.paddingTop, body.paddingRight, end)
                        }
                    }
                    bottom = 0
                }
            }
            view.setPadding(left, top, right, bottom)
        }
        apply(ViewCompat.getRootWindowInsets(view))
        ViewCompat.setOnApplyWindowInsetsListener(view) { _, insets ->
            apply(insets)
            insets
        }
        ViewCompat.requestApplyInsets(view)
    }

    /** 已进入页面时可取当前窗口；attachBaseContext 期间只能使用已初始化的应用环境。 */
    internal fun windowSize(context: Context): Point {
        if (Build.VERSION.SDK_INT >= 30 && context is Activity) {
            val bounds = context.getSystemService(WindowManager::class.java).currentWindowMetrics.bounds
            if (!bounds.isEmpty) return Point(bounds.width(), bounds.height())
        }
        val size = Point()
        try {
            // 使用 Application 的 DisplayManager，旧系统的 Activity 此时尚未绑定 baseContext。
            @Suppress("DEPRECATION")
            context.applicationContext?.getSystemService(DisplayManager::class.java)
                ?.getDisplay(Display.DEFAULT_DISPLAY)?.getRealSize(size)
        } catch (_: RuntimeException) {
            // 个别系统启动时还没有默认显示器，仍可用资源尺寸完成布局。
        }
        if (size.x > 0 && size.y > 0) return size
        val metrics = context.resources.displayMetrics
        return Point(metrics.widthPixels, metrics.heightPixels)
    }

    internal fun roundedCornerRadius(insets: WindowInsetsCompat?, upper: Boolean): Int {
        if (Build.VERSION.SDK_INT < 31) return 0
        val window = insets?.toWindowInsets() ?: return 0
        val first = if (upper) RoundedCorner.POSITION_TOP_LEFT else RoundedCorner.POSITION_BOTTOM_LEFT
        val second = if (upper) RoundedCorner.POSITION_TOP_RIGHT else RoundedCorner.POSITION_BOTTOM_RIGHT
        return maxOf(window.getRoundedCorner(first)?.radius ?: 0, window.getRoundedCorner(second)?.radius ?: 0)
    }

    internal fun rectangularPanelInset(view: View, panelRadiusDp: Float): Int {
        val context = view.context
        val size = windowSize(context)
        val insets = ViewCompat.getRootWindowInsets(view)
        val reported = max(roundedCornerRadius(insets, true), roundedCornerRadius(insets, false))
        val radius = WatchDisplayGeometry.rectangularRadius(min(size.x, size.y), reported)
        return WatchDisplayGeometry.panelInset(radius, dp(context, panelRadiusDp), dp(context, 2f))
    }

    private fun applyBarSides(
        bar: View,
        left: Int,
        right: Int,
        side: Int,
        useContentPadding: Boolean = false,
    ) {
        val params = bar.layoutParams as? ViewGroup.MarginLayoutParams ?: return
        val extra = (side - left).coerceAtLeast(0)
        val extraRight = (side - right).coerceAtLeast(0)
        if (useContentPadding) {
            // 全宽底色 + 内容内收：清 margin，避免悬浮灰条；左右用与设置页相同的侧向安全量
            if (params.leftMargin != 0 || params.rightMargin != 0) {
                params.leftMargin = 0
                params.rightMargin = 0
                bar.layoutParams = params
            }
            if (bar.paddingLeft != extra || bar.paddingRight != extraRight) {
                bar.setPadding(extra, bar.paddingTop, extraRight, bar.paddingBottom)
            }
        } else {
            if (params.leftMargin != extra || params.rightMargin != extraRight) {
                params.leftMargin = extra
                params.rightMargin = extraRight
                bar.layoutParams = params
            }
        }
    }
}
