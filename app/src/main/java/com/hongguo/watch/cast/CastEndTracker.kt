// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.cast

internal enum class CastEndObservation { ACTIVE, VERIFY_STOP, EPISODE_FINISHED, EXTERNAL_STOP }

/** Uses receiver evidence from one episode/seek epoch; never invents a next queue entry. */
internal class CastEndTracker {
    private data class Playing(val position: Long, val duration: Long, val receivedAt: Long)
    private enum class StopEvidence { NONE, EARLY_POSITION, TIMED_RESET, EXACT_END }
    private var lastPlaying: Playing? = null
    private var firstStop: StopEvidence? = null
    private var sawZeroWhilePlaying = false

    fun observe(
        sample: TvPosition, wasPlaying: Boolean, knownDuration: Long, now: Long, settling: Boolean,
    ): CastEndObservation {
        if (settling) {
            lastPlaying = null
            firstStop = null
            sawZeroWhilePlaying = false
            return CastEndObservation.ACTIVE
        }

        val length = sample.durationMs ?: knownDuration
        val position = sample.positionMs
        if (!sample.stopped) {
            firstStop = null
            if (sample.state == "PLAYING" && position != null && position in 1..length) {
                lastPlaying = Playing(position, length, now)
                sawZeroWhilePlaying = false
            } else if (sample.state == "PLAYING" && position == 0L) {
                // The two SOAP reads may straddle EOS, briefly pairing PLAYING with zero.
                // Keep one recent tail sample, not an ongoing rewind or a new episode.
                if (sawZeroWhilePlaying || lastPlaying?.let { length - it.position > minOf(length / 4, 3500L) } != false) {
                    lastPlaying = null
                }
                sawZeroWhilePlaying = true
            } else if (!sample.advancing) {
                lastPlaying = null
                sawZeroWhilePlaying = false
            }
            return CastEndObservation.ACTIVE
        }

        val observedAt = sample.stateReceivedAtElapsed ?: now
        val mark = classify(wasPlaying, length, position, observedAt)
        val first = firstStop
        if (first == null) {
            firstStop = mark
            return CastEndObservation.VERIFY_STOP
        }
        return when {
            mark == StopEvidence.EXACT_END -> CastEndObservation.EPISODE_FINISHED
            mark == StopEvidence.EARLY_POSITION -> CastEndObservation.EXTERNAL_STOP
            first == StopEvidence.EXACT_END || first == StopEvidence.TIMED_RESET -> CastEndObservation.EPISODE_FINISHED
            else -> CastEndObservation.EXTERNAL_STOP
        }
    }

    private fun classify(wasPlaying: Boolean, duration: Long, position: Long?, stateAt: Long): StopEvidence {
        if (!wasPlaying || duration <= 0L) return StopEvidence.NONE
        if (position != null && position > 0) {
            return if (position >= duration) StopEvidence.EXACT_END else StopEvidence.EARLY_POSITION
        }
        val anchor = lastPlaying ?: return StopEvidence.NONE
        if (anchor.duration != duration) return StopEvidence.NONE
        val remaining = duration - anchor.position
        val age = stateAt - anchor.receivedAt
        // A reset position alone is not EOS. Keep the existing tail bound and allow
        // sub-second DLNA clock rounding, but never turn a later recheck into first evidence.
        return if (remaining in 0..minOf(duration / 4, 3500L) &&
            age in (remaining - 850L).coerceAtLeast(0L)..6500L
        ) StopEvidence.TIMED_RESET else StopEvidence.NONE
    }
}
