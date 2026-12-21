// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.player

/**
 * Sample cumulative decoder counters from the existing foreground progress loop.
 * No per-frame allocations, logging, network timers or background sampling.
 */
internal class PlaybackHealth {
    private var since = -1L
    private var renderedBase = 0
    private var droppedBase = 0
    private var previousPosition = -1L
    private var maxDelayMs = 0L
    private var lastLogMs = -1L
    private var lastWarningMs = -1L
    private var until = 0L

    data class Window(
        val durationMs: Long,
        val output: Int,
        val drops: Int,
        val uiDelayMs: Long,
        val clockLagMs: Long,
        val bufferMs: Long,
        val busy: Boolean,
        val log: Boolean,
    )

    fun reset() {
        interrupt()
        lastLogMs = -1
        lastWarningMs = -1
        until = 0
    }

    fun interrupt() {
        since = -1
        maxDelayMs = 0
    }

    fun busy(now: Long): Boolean = now < until

    fun backOff(now: Long) {
        until = now + COOLDOWN_MS
    }

    fun due(now: Long, progressDelayMs: Long): Boolean {
        if (since < 0) return true
        maxDelayMs = maxOf(maxDelayMs, progressDelayMs)
        return now - since >= WINDOW_MS
    }

    /** IJK counts presented textures. Media3 counts decoder output and drops. */
    fun sample(
        now: Long, rendered: Int, dropped: Int, bufferMs: Long,
        positionMs: Long = -1L, speed: Float = 1f,
    ): Window? {
        val duration = now - since
        val valid = since >= 0 && duration >= WINDOW_MS && duration < 2 * WINDOW_MS &&
            rendered >= renderedBase && dropped >= droppedBase
        val output = rendered - renderedBase
        val drops = dropped - droppedBase
        val lag = maxDelayMs
        val clockLag = if (valid && previousPosition >= 0 && positionMs >= previousPosition && speed > 0f) {
            (duration - ((positionMs - previousPosition) / speed).toLong()).coerceAtLeast(0)
        } else 0L
        previousPosition = positionMs
        renderedBase = rendered
        droppedBase = dropped
        since = now
        maxDelayMs = 0
        if (!valid) return null

        // Do not classify a low frame-rate source as decode failure solely from FPS.
        val dropBurst = drops >= 5 && drops * 20 >= output + drops
        val stressed = lag >= 180 || clockLag >= 750 || dropBurst || output == 0
        if (stressed) backOff(now)
        val log = lastLogMs < 0 || now - lastLogMs >= 60_000 ||
            (stressed && (lastWarningMs < 0 || now - lastWarningMs >= 15_000))
        if (log) {
            lastLogMs = now
            if (stressed) lastWarningMs = now
        }
        return Window(duration, output, drops, lag, clockLag, bufferMs.coerceAtLeast(0), stressed, log)
    }

    companion object {
        const val WINDOW_MS = 5_000L
        const val COOLDOWN_MS = 12_000L
        const val BUSY_DANMAKU_NS = 48_000_000L
    }
}
