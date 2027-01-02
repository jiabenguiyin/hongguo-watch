// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.player

import android.view.View
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.hongguo.watch.ui.WatchDisplayGeometry
import com.hongguo.watch.ui.WatchUi
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * 播放器控件栏 WindowInsets：算出 statusBars / displayCutout / 圆角安全边，
 * 交给可点控件吃；顶/底 chrome **背景**始终贴物理屏边。
 *
 * 布局约定：
 * - 视频层 / [chromeOverlay] / [topChrome] / [bottomBar] **不加** 安全边 padding，
 *   渐变背景贴绝对顶/底，不整栏内浮；
 * - [miniProgress] 贴真底（bottomMargin=0），不随圆角边上抬；
 * - 安全边通过 [onApplied] 只写到命中目标（状态条/顶栏钮/底栏钮等）。
 */
object PlayerChromeInsets {
    /** 底部细条的端点也算在安全区内。视频本身不参与缩放或挪动。 */
    internal data class MiniTrack(
        val diameter: Int,
        val stroke: Float,
        val gap: Float,
        val side: Float,
        val height: Int,
    ) {
        val round get() = diameter > 0
        val radius get() = diameter * .5f - gap
        companion object {
            const val HALF_ANGLE = 26f
        }
    }

    internal fun miniTrack(
        edge: Int,
        round: Boolean,
        reportedRadius: Int,
        density: Float,
        system: Insets,
    ): MiniTrack {
        val stroke = (density * 1.65f).coerceIn(2f, maxOf(2f, edge * .009f))
        val cap = ceil(stroke / 2 + 1f).toInt()
        if (round) {
            val gap = maxOf(edge * .015f, system.bottom + cap.toFloat()).coerceAtMost(edge * .5f)
            val radius = edge * .5f - gap
            val rise = radius * (1 - cos(Math.toRadians(MiniTrack.HALF_ANGLE.toDouble())))
            return MiniTrack(edge, stroke, gap, 0f, ceil(gap + rise + cap).toInt())
        }
        val radius = WatchDisplayGeometry.rectangularRadius(edge, reportedRadius)
        val minimum = WatchDisplayGeometry.cornerSideInset(radius, (edge * .22f).toInt() - cap)
        val bottom = maxOf((edge * .022f).roundToInt(), minimum, system.bottom)
        val side = maxOf(
            WatchDisplayGeometry.cornerSideInset(radius, bottom), system.left, system.right, edge / 25,
        ) + cap
        return MiniTrack(0, stroke, (bottom + cap).toFloat(), side.toFloat(), bottom + 2 * cap)
    }

    data class Padding(
        val left: Int,
        val top: Int,
        val right: Int,
        val bottom: Int,
        val system: Insets = Insets.NONE,
    )

    /** 播放区和弹幕仍用原始边距；这里只计算可见控制栏各行的位置。 */
    internal data class WatchRows(
        val top: Int, val bottom: Int, val side: Int, val headerSide: Int, val buttonSide: Int, val seekSide: Int,
        val seekShift: Int,
        val roundButtonSize: Int? = null,
        val roundClockSize: Float? = null,
        val rectangularButtons: PlayerRoundControlsFit.Spec? = null,
    )

    internal fun watchRows(
        diameter: Int,
        density: Float,
        clockTextPx: Float,
        round: Boolean,
        pad: Padding,
        automaticSides: Boolean,
        automaticEnds: Boolean,
        topRadius: Int = 0,
        bottomRadius: Int = 0,
        rowWidth: Int = diameter,
    ): WatchRows {
        fun dp(value: Int) = (value * density).roundToInt()
        val side = maxOf(pad.left, pad.right, if (round) 0 else (diameter * .05f).roundToInt())
        val obstruction = max(pad.system.left, pad.system.right)
        fun clear(radius: Int, distance: Int): Int =
            max(obstruction, WatchDisplayGeometry.cornerSideInset(radius, distance) + dp(2))
        if (round) {
            val radius = diameter / 2
            // 状态栏只有来源图标、时钟和电量，按文字宽度而非整行按钮的宽度避开上弧。
            val clockSize = minOf(clockTextPx, diameter * .05f)
            val statusWidth = dp(52) + (clockSize * 6).roundToInt()
            val top = maxOf(
                pad.system.top, WatchDisplayGeometry.roundRowInset(diameter, statusWidth),
                if (automaticEnds) (diameter * .065f).roundToInt() else pad.top,
            )
            // 16:9 画面上下各有 7/32 直径的黑边。按钮和轨道一起下移，手调边距和系统遮挡优先。
            val buttonSize = minOf(dp(42), (diameter * .14f).roundToInt())
            val bottom = maxOf(pad.system.bottom, (diameter * .02f).roundToInt(), if (automaticEnds) 0 else pad.bottom)
            val header = max(side, clear(radius, top + dp(12)))
            // 两侧是居中的无底框文字和图标，用按钮中部的弦排布，外侧透明角可以延伸到表圈。
            val buttons = max(side, clear(radius, bottom + buttonSize / 2 - dp(2)))
            val seek = max(
                if (automaticSides) (diameter * .09f).roundToInt() else side,
                clear(radius, bottom + buttonSize),
            )
            // 34dp 的拖动区域保持不变，手动放大界面时也给拇指圆点留出空间。
            val shift = (dp(17) - (diameter * .035f).roundToInt()).coerceIn(dp(8), dp(10))
            return WatchRows(top, bottom, side, header, buttons, seek, shift, buttonSize, clockSize)
        }
        // 方表控件始终以当前窗口的自动边距为下限。系统遮挡和更大的手动边距优先。
        val minimumEnd = (diameter * .04f).roundToInt()
        val top = maxOf(pad.system.top, minimumEnd, if (automaticEnds) 0 else pad.top)
        val bottom = maxOf(pad.system.bottom, minimumEnd, if (automaticEnds) 0 else pad.bottom)
        val upper = WatchDisplayGeometry.rectangularRadius(diameter, topRadius)
        val lower = WatchDisplayGeometry.rectangularRadius(diameter, bottomRadius)
        val header = max(side, clear(upper, top + dp(12)))
        // 两端圆钮高 36dp，居中于 52dp 播放键所在行。
        val buttons = max(side, clear((lower - dp(18)).coerceAtLeast(0), bottom + dp(8)))
        val fit = PlayerRoundControlsFit.fit(rowWidth - 2 * buttons, density)
        val shift = dp(5)
        // 时间行在按钮上方并向下平移。小屏播放键会缩小，按其实际高度避让底部圆角。
        val seek = max(side, clear(lower, bottom + fit.playSizePx - shift))
        return WatchRows(top, bottom, side, header, buttons, seek, shift, rectangularButtons = fit)
    }

    /** 仅当下黑边足够容纳整行时间时撤去衬底。无需采样视频帧。 */
    internal fun timeOverPicture(
        viewport: VideoAspectHelper.Viewport?, transform: VideoAspectHelper.Transform, distanceFromBottom: Int,
    ): Boolean {
        if (viewport == null || distanceFromBottom <= 0) return true
        val blackBar = (viewport.height - viewport.videoHeight * transform.zoom) * .5f - transform.y
        return blackBar < distanceFromBottom
    }

    fun topFactor(roundLayout: Boolean, cornerSafe: Boolean): Float = when {
        roundLayout -> 1f
        cornerSafe -> 0.95f
        else -> 0.5f
    }

    /**
     * @param edgeInsetPx 圆屏 / 大圆角 / 普通边距（[WatchUi.edgeInsetPx]）
     * @param system 已合并的 statusBars | navigationBars | displayCutout
     * @param verticalInsetPx 单独设置的上下边距
     */
    fun compute(
        edgeInsetPx: Int,
        topFactor: Float,
        system: Insets,
        verticalInsetPx: Int = edgeInsetPx,
    ): Padding {
        val topEdge = (verticalInsetPx * topFactor).roundToInt()
        return Padding(
            left = max(edgeInsetPx, system.left),
            top = max(topEdge, max(system.top, 0)),
            right = max(edgeInsetPx, system.right),
            bottom = max(verticalInsetPx, max(system.bottom, 0)),
            system = system,
        )
    }

    fun systemChromeInsets(insets: WindowInsetsCompat): Insets {
        return insets.getInsets(
            WindowInsetsCompat.Type.statusBars() or
                WindowInsetsCompat.Type.navigationBars() or
                WindowInsetsCompat.Type.displayCutout(),
        )
    }

    /**
     * 视频与叠层 / 顶底栏容器满幅贴边；进度条贴真底。
     * 安全边只经 [onApplied] 交给命中目标，避免整栏内浮留黑缝。
     */
    fun install(
        videoRoot: View,
        chromeOverlay: View,
        topChrome: View,
        bottomBar: View,
        miniProgress: View? = null,
        onApplied: ((Padding) -> Unit)? = null,
    ) {
        videoRoot.setPadding(0, 0, 0, 0)
        chromeOverlay.setPadding(0, 0, 0, 0)
        // 保留 XML 顶间距（进度条上方呼吸），底/左右清零——背景贴物理底边
        val bottomTop = bottomBar.paddingTop.coerceAtLeast(0)
        fun applyEdgeFlush() {
            topChrome.setPadding(0, 0, 0, 0)
            bottomBar.setPadding(0, bottomTop, 0, 0)
            miniProgress?.let { progress ->
                val lp = progress.layoutParams as? android.widget.FrameLayout.LayoutParams
                if (lp != null && lp.bottomMargin != 0) {
                    lp.bottomMargin = 0
                    progress.layoutParams = lp
                }
            }
        }
        fun applyPadding(pad: Padding) {
            applyEdgeFlush()
            onApplied?.invoke(pad)
        }
        fun computePreferred(system: Insets): Padding {
            val insets = WatchUi.preferredInsets(chromeOverlay.context)
            return compute(
                edgeInsetPx = insets.horizontal,
                topFactor = insets.topFactor,
                system = system,
                verticalInsetPx = insets.vertical,
            )
        }
        ViewCompat.setOnApplyWindowInsetsListener(chromeOverlay) { _, windowInsets ->
            applyPadding(computePreferred(systemChromeInsets(windowInsets)))
            windowInsets
        }
        // 首帧先使用当前边距，再合并真实系统遮挡。
        applyPadding(computePreferred(Insets.NONE))
        ViewCompat.requestApplyInsets(chromeOverlay)
    }
}
