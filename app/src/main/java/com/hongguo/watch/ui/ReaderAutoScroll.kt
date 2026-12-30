// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.ui

/**
 * 在线小说自动阅读状态机：控制起停延迟、章尾停顿与异常止损，避免切章失败或失去焦点时循环触发翻章。
 */
internal class ReaderAutoScroll {
    enum class Step { STOPPED, PAUSED, SCROLLED, NEXT_CHAPTER }

    var active: Boolean = false
        private set

    private var holdUntilMs = 0L
    private var lastFrameNanos = 0L
    private var endSinceMs = 0L

    fun start(nowMs: Long, frameNanos: Long) {
        active = true
        endSinceMs = 0L
        holdUntilMs = nowMs + START_HOLD_MS
        lastFrameNanos = frameNanos
    }

    fun stop(): Boolean {
        if (!active) return false
        active = false
        endSinceMs = 0L
        return true
    }

    fun onTouchDown() {
        holdUntilMs = Long.MAX_VALUE
        endSinceMs = 0L
    }

    fun onTouchUp(nowMs: Long) {
        holdUntilMs = nowMs + TOUCH_HOLD_MS
    }

    fun onCrown(nowMs: Long) {
        if (active) {
            holdUntilMs = nowMs + TOUCH_HOLD_MS
            endSinceMs = 0L
        }
    }

    fun onChapterShown(nowMs: Long) {
        holdUntilMs = nowMs + CHAPTER_HOLD_MS
        endSinceMs = 0L
    }

    fun step(
        nowMs: Long,
        frameNanos: Long,
        canScroll: Boolean,
        speedPxPerSec: Float,
        advance: (Float) -> Boolean,
    ): Step {
        if (!active) return Step.STOPPED
        val dt = ((frameNanos - lastFrameNanos) / 1_000_000_000f).coerceIn(0f, MAX_FRAME_DT_SEC)
        lastFrameNanos = frameNanos
        if (!canScroll || nowMs < holdUntilMs) {
            endSinceMs = 0L
            return Step.PAUSED
        }
        val atEnd = advance(speedPxPerSec * dt)
        if (!atEnd) {
            endSinceMs = 0L
            return Step.SCROLLED
        }
        if (endSinceMs == 0L) {
            endSinceMs = nowMs
            return Step.SCROLLED
        }
        if (nowMs - endSinceMs >= END_DWELL_MS) {
            endSinceMs = 0L
            return Step.NEXT_CHAPTER
        }
        return Step.SCROLLED
    }

    companion object {
        const val START_HOLD_MS = 1200L
        const val TOUCH_HOLD_MS = 1200L
        const val CHAPTER_HOLD_MS = 1800L
        const val END_DWELL_MS = 1200L
        private const val MAX_FRAME_DT_SEC = 0.1f
    }
}
