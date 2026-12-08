// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.ui

/** 根据首帧前的耗时限制开屏的额外等待。 */
object SplashTimingPolicy {
    private const val VISIBLE_MS = 320L
    private const val MAX_ARTIFICIAL_MS = 600L
    const val ENTER_MS = 150L
    const val ENTER_SCALE_FROM = 0.94f

    fun visibleDurationMs(elapsedBeforeFirstFrameMs: Long): Long =
        (MAX_ARTIFICIAL_MS - elapsedBeforeFirstFrameMs).coerceIn(0L, VISIBLE_MS)
}
