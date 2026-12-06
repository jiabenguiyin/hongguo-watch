// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.player

/**
 * 顶栏（返回/标题/清晰度/弹/评论/画面）在小屏 + 界面缩放下的收纳策略。
 * 横屏钮单独钉在右上，不参与挤位；本类只保证左侧动作行不把标题/间距撑爆。
 */
object PlayerTopChromeFit {
    data class Spec(
        /** 动作行右侧预留给钉住的横屏钮（含间距） */
        val rotateReservePx: Int,
        val backSizePx: Int,
        val actionSizePx: Int,
        val qualityMinWidthPx: Int,
        val qualityPadHPx: Int,
        val titleMinWidthPx: Int,
        /** 横屏钮自身边长 */
        val rotateSizePx: Int,
        /** 相对顶栏右上的扩展点击区（向外扩） */
        val rotateHitExtraPx: Int,
    )

    /**
     * @param availablePx 顶栏内容区可用宽（已扣左右安全 padding）
     * @param density 用于 dp→px 的密度
     */
    fun fit(availablePx: Int, density: Float): Spec {
        val d = density.coerceAtLeast(0.5f)
        fun dp(v: Float): Int = (v * d + 0.5f).toInt()

        // 固定动作宽估算：清晰度 + 弹 + 评论 + 画面（不含横屏，横屏另钉）
        fun estimateRow(
            back: Int,
            action: Int,
            qualityMin: Int,
            qualityPad: Int,
            titleMin: Int,
            rotateReserve: Int,
        ): Int {
            val quality = qualityMin.coerceAtLeast(qualityPad * 2 + dp(28f))
            val gaps = dp(1f) * 3 // 弹/评论/画面之间
            return back + titleMin + quality + action * 3 + gaps + rotateReserve
        }

        val candidates = listOf(
            // 正常
            Spec(
                rotateReservePx = dp(33f),
                backSizePx = dp(34f),
                actionSizePx = dp(32f),
                qualityMinWidthPx = dp(40f),
                qualityPadHPx = dp(6f),
                titleMinWidthPx = dp(24f),
                rotateSizePx = dp(32f),
                rotateHitExtraPx = dp(10f),
            ),
            // 略收
            Spec(
                rotateReservePx = dp(30f),
                backSizePx = dp(30f),
                actionSizePx = dp(28f),
                qualityMinWidthPx = dp(36f),
                qualityPadHPx = dp(4f),
                titleMinWidthPx = dp(8f),
                rotateSizePx = dp(30f),
                rotateHitExtraPx = dp(12f),
            ),
            // 极限：标题可压到 0，动作再缩
            Spec(
                rotateReservePx = dp(28f),
                backSizePx = dp(28f),
                actionSizePx = dp(26f),
                qualityMinWidthPx = dp(32f),
                qualityPadHPx = dp(3f),
                titleMinWidthPx = 0,
                rotateSizePx = dp(28f),
                rotateHitExtraPx = dp(14f),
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
                rotateReserve = spec.rotateReservePx,
            ) <= width
        } ?: candidates.last()
    }
}
