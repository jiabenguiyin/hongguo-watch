// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.player

import android.os.SystemClock
import kotlin.math.abs

/**
 * 弹幕播放时钟：用 elapsedRealtime 插值，周期性与播放器 reconcile；
 * 大偏差（seek）硬校正。播放倍速直接驱动时钟与弹幕流速（0.75x–2.0x 及长按 2.0x 均同步变速），
 * 切换倍速时先以旧倍速锚定当前位置，避免跳变。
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
        if (!isPlaying) {
            playbackSpeed = spd
            basePositionMs = pos
            baseRealtimeMs = realtime()
            playing = false
            return
        }
        val now = realtime()
        val predicted = if (playing) {
            basePositionMs + ((now - baseRealtimeMs) * playbackSpeed).toLong()
        } else {
            pos
        }
        val speedChanged = playing && spd != playbackSpeed
        val drifted = !playing || abs(pos - predicted) > hardSeekThresholdMs
        if (drifted) {
            basePositionMs = pos
            baseRealtimeMs = now
        } else if (speedChanged) {
            // 倍速切换时以旧倍速插值出的当前位置重新锚定，避免历史 elapsed 被新倍速放大/缩小导致跳变
            basePositionMs = predicted
            baseRealtimeMs = now
        }
        playbackSpeed = spd
        playing = true
    }

    fun current(): Long {
        if (!playing) return basePositionMs
        val elapsed = realtime() - baseRealtimeMs
        return basePositionMs + (elapsed * playbackSpeed).toLong()
    }

    fun isPlaying(): Boolean = playing
}
