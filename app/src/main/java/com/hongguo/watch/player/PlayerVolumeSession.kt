// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.player

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Gesture state and callbacks belong to the player's main scope. Only system audio calls
 * run on IO. A slow audio service must never block input or queue a backlog of volume changes.
 */
internal class PlayerVolumeSession(
    scope: CoroutineScope,
    private val read: () -> Level,
    private val write: (Int) -> Unit,
    private val setGain: (Float) -> Unit,
    private val showPercent: (Int) -> Unit,
    private val unavailable: () -> Unit,
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    data class Level(val index: Int, val max: Int)
    private data class Input(val id: Long, val delta: Float?, val time: Long)

    private val input = Channel<Input>(Channel.CONFLATED)
    @Volatile private var id = 0L
    private var dragging = false
    private var previous: Level? = null
    private var fineFraction: Float? = null

    init {
        scope.launch {
            var loaded = -1L
            var start = 0f
            for (request in input) {
                if (request.id != id) continue
                try {
                    if (loaded != id) {
                        val actual = withContext(Dispatchers.IO) { read() }
                        if (request.id != id) continue
                        check(actual.max > 0 && actual.index in 0..actual.max)
                        if (actual != previous) {
                            if (fineFraction != null) setGain(1f)
                            fineFraction = null
                            previous = actual
                        }
                        start = fineFraction ?: PlayerVolumeControl.fractionFromStream(actual.index, actual.max)
                        loaded = id
                    }
                    val latest = input.tryReceive().getOrNull() ?: request
                    val delta = latest.delta ?: continue
                    // Do not apply a stale swipe after a binder stall or an audio service restart.
                    if (!isCurrent(latest)) continue
                    val stream = checkNotNull(previous)
                    val target = PlayerVolumeControl.resolve(start + delta, stream.max)
                    if (dragging) showPercent(target.percent)
                    if (target.streamIndex != stream.index) {
                        val sent = withContext(Dispatchers.IO) {
                            if (!isCurrent(latest)) return@withContext false
                            write(target.streamIndex)
                            true
                        }
                        if (!sent || latest.id != id) continue
                        previous = Level(target.streamIndex, stream.max)
                    }
                    fineFraction = target.fraction
                    setGain(target.playerGain)
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (_: Exception) {
                    if (request.id != id) continue
                    if (dragging) unavailable()
                    cancelGesture()
                }
            }
        }
    }

    private fun isCurrent(request: Input) = request.id == id && nowMs() - request.time <= 500L

    fun refresh() {
        if (!dragging) input.trySend(Input(++id, null, nowMs()))
    }

    fun begin() {
        id++
        dragging = true
    }

    fun move(delta: Float) {
        if (dragging && delta.isFinite()) input.trySend(Input(id, delta, nowMs()))
    }

    fun finish() {
        dragging = false
    }

    fun cancelGesture() {
        dragging = false
        id++
    }
}
