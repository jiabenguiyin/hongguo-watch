// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.cast

/** Main-thread ordering and a finite grace period for receivers that report an old value after a write. */
internal class CastVolumeReadFence(private val settleMillis: Long = 1_800L) {
    var visible = false
        private set
    var generation = 0L
        private set
    private var lastTarget: Int? = null
    private var settleUntil = 0L

    fun setVisible(value: Boolean): Boolean {
        if (visible == value) return false
        visible = value
        generation++
        return true
    }

    fun writeStarted() {
        generation++
    }

    fun writeAccepted(level: Int, nowMillis: Long) {
        lastTarget = level
        settleUntil = nowMillis + settleMillis
    }

    fun accepts(ticket: Long, actual: Int, nowMillis: Long): Boolean =
        visible && ticket == generation && (lastTarget == actual || nowMillis >= settleUntil)
}

internal data class CastVolumePress(val direction: Int, val input: CastVolumeInput)

/** Independent taps can be sent in order without racing or endlessly queueing writes. */
internal class CastVolumePressQueue(private val capacity: Int = 6) {
    private val entries = ArrayDeque<CastVolumePress>()
    val hasPending get() = entries.isNotEmpty()

    fun offer(direction: Int, input: CastVolumeInput): Boolean {
        if (entries.size >= capacity) return false
        entries.addLast(CastVolumePress(direction, input))
        return true
    }

    fun poll(): CastVolumePress? = entries.removeFirstOrNull()
    fun clear() = entries.clear()
}
