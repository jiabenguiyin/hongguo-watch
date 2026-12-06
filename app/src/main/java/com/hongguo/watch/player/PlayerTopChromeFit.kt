// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.player

/**
 * 顶栏（返回/标题/清晰度/弹/评论/画面）在小屏 + 界面缩放下的收纳策略。
 * 横屏已改底栏右角、倍速在中区右侧，顶栏不再预留横屏位。
 */
object PlayerTopChromeFit {
    data class Spec(
        val backSizePx: Int,
        val actionSizePx: Int,
        val qualityMinWidthPx: Int,
        val qualityPadHPx: Int,
        val titleMinWidthPx: Int,
    )

    /**
     * @param availablePx 顶栏内容区可用宽（已扣左右安全 padding）
     * @param density 用于 dp→px 的密度
     */
    fun fit(availablePx: Int, density: Float): Spec {
        val d = density.coerceAtLeast(0.5f)
        fun dp(v: Float): Int = (v * d + 0.5f).toInt()

        fun estimateRow(
            back: Int,
            action: Int,
            qualityMin: Int,
            qualityPad: Int,
            titleMin: Int,
        ): Int {
            val quality = qualityMin.coerceAtLeast(qualityPad * 2 + dp(28f))
            val gaps = dp(1f) * 3 // 弹/评论/画面之间
            return back + titleMin + quality + action * 3 + gaps
        }

        val candidates = listOf(
            Spec(
                backSizePx = dp(34f),
                actionSizePx = dp(32f),
                qualityMinWidthPx = dp(40f),
                qualityPadHPx = dp(6f),
                titleMinWidthPx = dp(24f),
            ),
            Spec(
                backSizePx = dp(30f),
                actionSizePx = dp(28f),
                qualityMinWidthPx = dp(36f),
                qualityPadHPx = dp(4f),
                titleMinWidthPx = dp(8f),
            ),
            Spec(
                backSizePx = dp(28f),
                actionSizePx = dp(26f),
                qualityMinWidthPx = dp(32f),
                qualityPadHPx = dp(3f),
                titleMinWidthPx = 0,
            ),
        )

        val width = availablePx.coerceAtLeast(0)
        return candidates.firstOrNull { spec ->
            estimateRow(
                back = spec.backSizePx,
                action = spec.actionSizePx,
                qualityMin = spec.qualityMinWidthPx,
                qualityPad = spec.qualityPadHPx,
                titleMin = spec.titleMinWidthPx,
            ) <= width
        } ?: candidates.last()
    }
}
