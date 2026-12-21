// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.player

/** 复用纹理更新和缓冲回调，只记录明显停顿。没有轮询、逐帧对象或逐帧日志。 */
internal class PlaybackContinuity {
    private var previousFrame = -1L
    private var bufferingSince = -1L
    private var nextFrameReport = 0L
    private var nextBufferReport = 0L

    fun reset() {
        previousFrame = -1L
        bufferingSince = -1L
    }

    fun frame(now: Long): Long {
        if (bufferingSince >= 0L) return 0
        val previous = previousFrame
        previousFrame = now
        val gap = now - previous
        if (previous < 0 || gap < MIN_GAP_MS || now < nextFrameReport) return 0
        nextFrameReport = now + THROTTLE_MS
        return gap
    }

    fun buffering(active: Boolean, now: Long): Long {
        if (active) {
            if (bufferingSince < 0) bufferingSince = now
            previousFrame = -1L
            return 0
        }
        val start = bufferingSince
        bufferingSince = -1L
        if (start < 0L || now - start < MIN_GAP_MS || now < nextBufferReport) return 0
        nextBufferReport = now + THROTTLE_MS
        return now - start
    }

    private companion object {
        const val MIN_GAP_MS = 350L
        const val THROTTLE_MS = 10_000L
    }
}
