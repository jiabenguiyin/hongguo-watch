// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.player

import android.os.SystemClock
import kotlin.math.abs

/**
 * 弹幕播放时钟：用 elapsedRealtime 插值，周期性与播放器 reconcile；
 * 大偏差（seek）硬校正。播放倍速只推进时钟，不叠加到横穿速度。
 */
class DanmakuClock(
    private val hardSeekThresholdMs: Long = 800L,
    private val realtime: () -> Long = SystemClock::elapsedRealtime,
) {
    private var basePositionMs = 0L
    private var baseRealtimeMs = 0L
    private var playing = false
    private var playbackSpeed = 1f

    fun reset(positionMs: Long = 0L) {
        basePositionMs = positionMs.coerceAtLeast(0L)
        baseRealtimeMs = realtime()
        playing = false
    }

    fun reconcile(positionMs: Long, isPlaying: Boolean, speed: Float) {
        val pos = positionMs.coerceAtLeast(0L)
        val spd = speed.coerceIn(0.25f, 4f)
        playbackSpeed = spd
        if (!isPlaying) {
            basePositionMs = pos
            baseRealtimeMs = realtime()
            playing = false
            return
        }
        val now = realtime()
        val drifted = !playing || abs(pos - current()) > hardSeekThresholdMs
        if (drifted) {
            basePositionMs = pos
            baseRealtimeMs = now
        }
        playing = true
    }

    fun current(): Long {
        if (!playing) return basePositionMs
        val elapsed = realtime() - baseRealtimeMs
        return basePositionMs + (elapsed * playbackSpeed).toLong()
    }

    fun isPlaying(): Boolean = playing
}
