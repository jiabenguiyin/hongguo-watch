// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.player

import com.hongguo.watch.data.SettingsStore

internal enum class DefaultSpeedMode { LAST, FIXED, RECOMMENDED }

internal data class VideoSpeedDefaults(
    val mode: DefaultSpeedMode,
    val last: Float,
    val fixed: Float,
    val recommended: Float?,
)

/** One instance in the application container. Learning cannot change a running session. */
internal class SpeedSession {
    private var sessionSpeed: Float? = null

    fun start(defaults: VideoSpeedDefaults): Float = when (defaults.mode) {
        DefaultSpeedMode.LAST -> defaults.last
        DefaultSpeedMode.FIXED -> defaults.fixed
        DefaultSpeedMode.RECOMMENDED ->
            sessionSpeed ?: (defaults.recommended ?: defaults.last).also { sessionSpeed = it }
    }

    fun selected(speed: Float) { sessionSpeed = speed }
    fun reset() { sessionSpeed = null }
}

/** Local duration totals only. No titles, profile IDs, play history or timestamps. */
internal object SpeedHabit {
    const val MIN_MS = 5 * 60_000L
    const val DECAY_MS = 60 * 60_000L

    fun recommend(times: LongArray): Float? {
        if (times.size != SettingsStore.SPEED_OPTIONS.size || times.any { it !in 0..DECAY_MS }) return null
        val total = times.sum()
        if (total < MIN_MS) return null
        val best = times.indices.maxByOrNull { times[it] } ?: return null
        return SettingsStore.SPEED_OPTIONS[best].takeIf { times[best] * 2 > total }
    }

    fun merge(previous: LongArray, added: LongArray): LongArray {
        require(previous.size == added.size)
        val result = LongArray(previous.size) {
            previous[it].coerceIn(0, DECAY_MS) + added[it].coerceIn(0, DECAY_MS)
        }
        // Bound the influence of older sessions without a timer, wall clock, or event history.
        if (result.sum() >= DECAY_MS) for (i in result.indices) result[i] /= 2L
        return result
    }
}

/** Reuses the player's progress loop. Credit elapsed viewing time, never seek distance or boost. */
internal class SpeedUsage {
    private val pending = LongArray(SettingsStore.SPEED_OPTIONS.size)
    private var pendingMs = 0L
    private var lastTick = -1L
    private var lastPosition = 0L
    private var lastSpeed = 1f
    private var lastGeneration = -1

    fun interrupt() { lastTick = -1L }

    fun sample(now: Long, position: Long, speed: Float, generation: Int): Boolean {
        val elapsed = now - lastTick
        val progress = position - lastPosition
        if (lastTick >= 0 && elapsed in 1..5000 && generation == lastGeneration &&
            speed == lastSpeed && progress > 0 && progress <= elapsed * speed + 500
        ) {
            val index = SettingsStore.SPEED_OPTIONS.indexOf(speed)
            if (index >= 0) {
                val watched = minOf(elapsed, (progress / speed).toLong())
                pending[index] += watched
                pendingMs += watched
            }
        }
        lastTick = now
        lastPosition = position
        lastSpeed = speed
        lastGeneration = generation
        return pendingMs >= 60_000L
    }

    fun drain(): LongArray? {
        if (pendingMs == 0L) return null
        pendingMs = 0
        return pending.copyOf().also { pending.fill(0) }
    }
}
