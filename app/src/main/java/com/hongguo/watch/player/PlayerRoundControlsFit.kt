// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.player

import kotlin.math.roundToInt

/**
 * 播放器底栏圆形控件在小屏 / 界面缩放下的收纳。
 *
 * 底栏：选集 · 上 · 播 · 下 · 横屏（倍速已移中区右侧）。
 * 禁止「固定高度 + width=0/weight」只拉宽——oval 会被拉扁。
 */
object PlayerRoundControlsFit {
    data class Spec(
        /** 红圆播放/暂停 */
        val playSizePx: Int,
        /** 选集 / 横屏等圆形钮 */
        val pillSizePx: Int,
        /** 上/下集图标区最小边 */
        val prevNextMinPx: Int,
        val playPadPx: Int,
        val iconPadPx: Int,
        val pillPadHPx: Int,
    ) {
        /** 五键行：选集+上+播+下+横屏 + 间隙 */
        fun rowMinWidthPx(gapPx: Int): Int =
            pillSizePx * 2 + playSizePx + prevNextMinPx * 2 + gapPx * 4
    }

    fun fit(availablePx: Int, density: Float): Spec {
        val d = density.coerceAtLeast(0.5f)
        fun dp(v: Float): Int = (v * d + 0.5f).toInt()
        val gap = dp(4f)
        val width = availablePx.coerceAtLeast(0)

        val ideal = Spec(
            playSizePx = dp(52f),
            pillSizePx = dp(36f),
            prevNextMinPx = dp(36f),
            playPadPx = dp(14f),
            iconPadPx = dp(8f),
            pillPadHPx = dp(6f),
        )
        val need = ideal.rowMinWidthPx(gap)
        if (need <= width || need <= 0) return ideal

        var scale = (width.toFloat() / need).coerceIn(0.45f, 1f)
        fun scaled(px: Int): Int = (px * scale).roundToInt().coerceAtLeast(1)
        fun build(): Spec = Spec(
            playSizePx = scaled(ideal.playSizePx),
            pillSizePx = scaled(ideal.pillSizePx),
            prevNextMinPx = scaled(ideal.prevNextMinPx),
            playPadPx = scaled(ideal.playPadPx),
            iconPadPx = scaled(ideal.iconPadPx),
            pillPadHPx = scaled(ideal.pillPadHPx),
        )
        var spec = build()
        var guard = 0
        while (spec.rowMinWidthPx(gap) > width && scale > 0.4f && guard < 4) {
            scale *= 0.96f
            spec = build()
            guard++
        }
        return spec
    }
}
