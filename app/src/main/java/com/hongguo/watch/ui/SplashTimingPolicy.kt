// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.ui

/**
 * 开屏时序预算（冷启动人为占用）。
 * 可见 ≤[MAX_VISIBLE_MS]；含 Theme/淡出的人为上限 ≈[MAX_ARTIFICIAL_MS]；
 * 首页就绪可提前收；无最短可见强制。
 */
object SplashTimingPolicy {
    const val MAX_VISIBLE_MS = 450L
    const val MAX_ARTIFICIAL_MS = 600L
    const val ENTER_MS = 150L
    const val ARC_MS = 180L
    const val FADE_OUT_MS = 120L
    const val ENTER_SCALE_FROM = 0.94f

    /**
     * @param visibleElapsedMs 首帧可见后的时长
     * @param artificialElapsedMs 自 Splash onCreate（含 Theme 之后）起的人为占用
     * @param homeReady 首页壳/首帧已就绪
     * @param enterFinished 入场动效已结束（或减动画跳过）
     */
    fun shouldDismiss(
        visibleElapsedMs: Long,
        artificialElapsedMs: Long,
        homeReady: Boolean,
        enterFinished: Boolean,
    ): Boolean {
        if (artificialElapsedMs >= MAX_ARTIFICIAL_MS) return true
        if (visibleElapsedMs >= MAX_VISIBLE_MS) return true
        // 首页就绪且入场结束（或不需要入场）即可提前收；不强制最短可见。
        if (homeReady && enterFinished) return true
        return false
    }

    /** 淡出需落在人为上限内：最迟在该可见时刻开始淡出。 */
    fun latestFadeStartVisibleMs(): Long =
        (MAX_VISIBLE_MS).coerceAtMost(MAX_ARTIFICIAL_MS - FADE_OUT_MS).coerceAtLeast(0L)
}
