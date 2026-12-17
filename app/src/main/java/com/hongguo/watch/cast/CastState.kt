// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.cast

internal data class CastProgress(val index: Int, val position: Long, val duration: Long)

internal data class CastExit(val resumeHere: Boolean, val stopped: Boolean, val error: Int?)

/** 遥控器和系统媒体控件共享同一份状态，界面重建不需要重放 Play。 */
internal data class CastState(
    val progress: CastProgress? = null,
    val loadingIndex: Int? = null,
    val playing: Boolean = false,
    val completed: Boolean = false,
    val sending: Boolean = false,
    val decidingNext: Boolean = false,
    val closing: Boolean = false,
    val exit: CastExit? = null,
    val quality: Int = 0,
    val preparingQuality: Boolean = false,
    val switchingQuality: Boolean = false,
) {
    val canControl get() = progress != null && loadingIndex == null && !sending && !decidingNext && !closing && !switchingQuality

    fun needsWake(visible: Boolean) = !visible && !closing &&
        (loadingIndex != null || switchingQuality || decidingNext || playing && !completed)

    fun pollDelayMs(visible: Boolean, elapsedSinceQueryStarted: Long = 0L): Long {
        if (!playing) return if (visible) 1250L else 8000L
        val interval = if (visible) 1000L else 4000L
        val current = progress ?: return interval
        val remaining = current.duration - current.position
        if (current.duration <= 0 || remaining !in 0..12_000L) return interval
        // Both foreground and Home use the short tail cadence; don't add a full
        // pause on top of the receiver's SOAP latency, but keep a single-flight gap.
        val target = (remaining - 1000L).coerceIn(800L, 1000L)
        return (target - elapsedSinceQueryStarted.coerceAtLeast(0L)).coerceAtLeast(350L)
    }
}

internal enum class CastCompletion { NEXT, HOLD, END }

internal fun afterCastEpisode(
    hasNext: Boolean,
    stopAfterEpisode: Boolean,
    visible: Boolean,
    choosingEpisode: Boolean,
): CastCompletion = when {
    hasNext && !stopAfterEpisode && !(visible && choosingEpisode) -> CastCompletion.NEXT
    visible -> CastCompletion.HOLD
    else -> CastCompletion.END
}
