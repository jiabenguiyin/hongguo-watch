// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.cast

import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import com.hongguo.watch.BuildConfig
import com.hongguo.watch.HongguoWatchApp
import com.hongguo.watch.R
import com.hongguo.watch.player.PlayerDiagLog
import com.hongguo.watch.player.PlayerSeekTracker
import java.io.IOException
import kotlin.math.abs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import org.json.JSONObject
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** 每次用户选中的投屏归前台服务管理。所有控制、换集与状态提交均在主线程串行执行。 */
internal class CastPlayback(
    private val app: HongguoWatchApp,
    private val network: DlnaNetwork,
    private val renderer: Renderer,
    val queue: CastQueue,
) {
    val id = UUID.randomUUID().toString()
    val name get() = renderer.name
    private val tv = DlnaSession(network.local, renderer, network.transport, SystemClock::elapsedRealtime)
    private val tvVolume = DlnaVolume(renderer, network.transport)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val mutable = MutableStateFlow(CastState(loadingIndex = queue.initial.index))
    val state = mutable.asStateFlow()
    private val mutableVolume = MutableStateFlow<CastVolumeState>(
        if (renderer.rendering == null) CastVolumeState.Unsupported else CastVolumeState.Checking,
    )
    val volume = mutableVolume.asStateFlow()
    private val messages = MutableSharedFlow<Int>(extraBufferCapacity = 1)
    val notices = messages.asSharedFlow()
    private val promptPoll = Channel<Unit>(Channel.CONFLATED)
    private val seekTracker = PlayerSeekTracker(settleTimeoutMs = 3200L)
    private var request: Job? = null
    private var poll: Job? = null
    private var volumeJob: Job? = null
    private var volumeReadJob: Job? = null
    private var volumePoll: Job? = null
    private val volumeReadFence = CastVolumeReadFence()
    private val volumePresses = CastVolumePressQueue()
    private var volumePanelVisible = false
    private var qualityJob: Job? = null
    private var activeCodec = ""
    private var lastTick = 0L
    private var lastSave = 0L
    private var lastSyncDiag = -10_000L
    private var lastForcedProgress: CastProgress? = null
    private var wake: PowerManager.WakeLock? = null
    private var renewAt = 0L
    private var visible = true
    var choosingEpisode = false
    private var heldWithNext = false
    private var seasonProbe: Pair<Int, Deferred<CastSeason?>>? = null

    fun start() {
        playEpisode(queue.initial.index, queue.initial.position)
    }

    fun setVisible(value: Boolean) {
        if (visible == value || state.value.closing) return
        visible = value
        updateVolumeObservation()
        if (!visible && state.value.completed && !state.value.decidingNext) {
            val index = state.value.progress?.index
            if (heldWithNext && index != null && index < queue.episodes.lastIndex) {
                heldWithNext = false
                playEpisode(index + 1)
            } else finish(tellTv = false)
            return
        }
        syncWake()
        promptPoll.trySend(Unit)
    }

    fun setVolumePanelVisible(value: Boolean) {
        if (volumePanelVisible == value) return
        volumePanelVisible = value
        updateVolumeObservation()
    }

    private fun updateVolumeObservation() {
        val active = visible && volumePanelVisible && !state.value.closing
        if (!volumeReadFence.setVisible(active)) return
        if (!active) {
            stopVolumeObservation()
            return
        }
        queryVolume()
        volumePoll = scope.launch {
            while (isActive && volumeReadFence.visible) {
                delay(1_500L)
                queryVolume()
            }
        }
    }

    private fun stopVolumeObservation() {
        volumePoll?.cancel()
        volumePoll = null
        volumeReadJob?.cancel()
        volumePresses.clear()
    }

    private fun canObserveVolume(): Boolean {
        val playback = state.value
        return volumeReadFence.visible && playback.canControl && !playback.completed &&
            !playback.closing && network.available()
    }

    fun queryVolume() {
        if (!canObserveVolume() || volumeReadJob?.isCompleted == false || volumeJob?.isActive == true ||
            volume.value == CastVolumeState.Unsupported
        ) return
        val generation = volumeReadFence.generation
        volumeReadJob = scope.launch {
            try {
                // A read never changes either the baseline or the UI until its result is accepted on Main.
                val observed = tvVolume.observe()
                currentCoroutineContext().ensureActive()
                if (canObserveVolume() && volumeJob?.isActive != true &&
                    volumeReadFence.accepts(generation, observed.level, SystemClock.elapsedRealtime())
                ) {
                    tvVolume.acceptObserved(observed)
                    mutableVolume.value = CastVolumeState.Available(observed)
                }
            } catch (error: Exception) {
                currentCoroutineContext().ensureActive()
                // A failed background read must not disable a working write path or consume a queued press.
                if (volumeReadFence.generation == generation && canObserveVolume() &&
                    volume.value !is CastVolumeState.Available
                ) {
                    mutableVolume.value = if (error is TvVolumeUnsupported) CastVolumeState.Unsupported
                        else CastVolumeState.Retry
                }
            }
        }
    }

    fun adjustVolume(direction: Int) {
        enqueueVolume(direction, CastVolumeInput.PANEL)
    }

    /** Only a focused phone remote passes key presses here; repeat events are filtered by CastVolumeKeys. */
    fun adjustVolumeFromPhoneKey(direction: Int): Boolean = enqueueVolume(direction, CastVolumeInput.PHONE_KEY)

    private fun enqueueVolume(direction: Int, input: CastVolumeInput): Boolean {
        val current = volume.value as? CastVolumeState.Available ?: return false
        val inRange = when (direction) {
            -1 -> current.volume.canLower
            1 -> current.volume.canRaise
            else -> false
        }
        if (!canObserveVolume() || !inRange) return false
        // If the user outruns the network, don't build an unbounded queue or let a captured key
        // suddenly adjust the phone's own audio. A held key is still only one queued press.
        if (!volumePresses.offer(direction, input)) return true
        volumeReadFence.writeStarted()
        volumeReadJob?.cancel()
        if (volumeJob?.isActive == true) return true
        mutableVolume.value = current.copy(sending = true)
        volumeJob = scope.launch {
            try {
                while (canObserveVolume()) {
                    val press = volumePresses.poll() ?: break
                    val adjustment = try {
                        writeVolume(press)
                    } catch (_: TvVolumeUnsupported) {
                        mutableVolume.value = CastVolumeState.Unsupported
                        break
                    } catch (_: Exception) {
                        currentCoroutineContext().ensureActive()
                        messages.tryEmit(R.string.cast_volume_failed)
                        mutableVolume.value = CastVolumeState.Retry
                        break
                    }
                    if (adjustment.outcome == VolumeChangeOutcome.CHANGED) {
                        volumeReadFence.writeAccepted(adjustment.volume.level, SystemClock.elapsedRealtime())
                    }
                    mutableVolume.value = CastVolumeState.Available(
                        adjustment.volume, sending = volumePresses.hasPending,
                    )
                }
            } finally {
                volumePresses.clear()
                (volume.value as? CastVolumeState.Available)?.takeIf { it.sending }?.let {
                    mutableVolume.value = it.copy(sending = false)
                }
            }
        }
        return true
    }

    private suspend fun writeVolume(press: CastVolumePress): TvVolumeChange {
        val started = SystemClock.elapsedRealtime()
        val adjustment = tvVolume.adjust(press.direction) { trace ->
            val outcome = when (trace.outcome) {
                VolumeChangeOutcome.CHANGED -> "changed"
                VolumeChangeOutcome.AT_LIMIT -> "at_limit"
                VolumeChangeOutcome.NOT_CONFIRMED -> "not_confirmed"
                null -> when (trace.failure) {
                    is TvVolumeUnsupported -> "unsupported"
                    is TimeoutCancellationException -> "failed"
                    is CancellationException -> "cancelled"
                    else -> "failed"
                }
            }
            logCast("volume", trace.phase, outcome, started, trace.failure) {
                put("input_source", press.input.diagnosticLabel)
                trace.before?.let {
                    put("read_before", it.level)
                    put("minimum", it.minimum)
                    it.maximum?.let { n -> put("maximum", n) }
                    put("step", it.step)
                }
                trace.requested?.let { put("requested", it) }
                if (trace.readAttempts > 0) {
                    trace.after?.let { put("read_after", it.level) }
                    put("read_attempts", trace.readAttempts)
                }
            }
        }
        if (adjustment.outcome == VolumeChangeOutcome.NOT_CONFIRMED) {
            messages.tryEmit(R.string.cast_volume_unchanged)
        }
        return adjustment
    }

    private fun logCast(
        operation: String,
        phase: String,
        outcome: String,
        started: Long,
        failure: Throwable? = null,
        fields: JSONObject.() -> Unit = {},
    ) {
        // No device name/address, URLs, title, IDs, or raw errors enter this payload.
        runCatching {
            val row = JSONObject().put("receiver_kind", "dlna")
                .put("operation", operation).put("phase", phase).put("outcome", outcome)
                .put("elapsed_ms", (SystemClock.elapsedRealtime() - started).coerceAtLeast(0L))
            renderer.service.substringAfterLast(':').toIntOrNull()?.let { row.put("avtransport_version", it) }
            renderer.rendering?.type?.substringAfterLast(':')?.toIntOrNull()?.let { row.put("rendering_version", it) }
            if (failure != null) {
                row.put("fault_category", when (failure) {
                    is TvVolumeUnsupported -> "unsupported"
                    is DlnaFault -> "upnp_fault"
                    is TimeoutCancellationException -> "timeout"
                    is CancellationException -> "cancelled"
                    is IOException -> "io"
                    is IllegalArgumentException -> "invalid_data"
                    else -> "other"
                })
                if (failure is DlnaFault) row.put("fault_code", failure.code)
            }
            row.fields()
            PlayerDiagLog.castControl(row)
        }
    }

    private fun publish(value: CastState) {
        mutable.value = value
        syncWake()
    }

    private fun syncWake() {
        if (!state.value.needsWake(visible)) {
            wake?.let { if (it.isHeld) it.release() }
            wake = null
            return
        }
        val now = SystemClock.elapsedRealtime()
        if (wake?.isHeld == true && now < renewAt) return
        val power = app.getSystemService(PowerManager::class.java) ?: return
        val lock = wake ?: power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "HongguoWatch:cast").apply {
            setReferenceCounted(false)
        }
        // 不点亮屏幕。只有持续收到播放状态时才续期，暂停、结束和断网立即释放。
        lock.acquire(10 * 60_000L)
        wake = lock
        renewAt = now + 8 * 60_000L
    }

    fun select(index: Int) {
        if (state.value.canControl && index in queue.episodes.indices) playEpisode(index)
    }

    suspend fun qualityOptions(index: Int): List<Int> {
        val before = state.value
        if (before.progress?.index != index || !before.canControl) return emptyList()
        return queue.qualityOptions(index, activeCodec)
    }

    fun selectQuality(index: Int, height: Int) {
        val start = state.value
        if (!start.canControl || start.completed || start.progress?.index != index ||
            start.quality == height || height !in 240..1080 || qualityJob?.isActive == true
        ) return
        val codec = activeCodec
        val started = SystemClock.elapsedRealtime()
        fun qualityDiag(phase: String, outcome: String, error: Throwable? = null) {
            logCast("quality", phase, outcome, started, error) {
                put("previous_quality", start.quality)
                put("requested_quality", height)
            }
        }
        publish(start.copy(preparingQuality = true))
        qualityJob = scope.launch {
            var item: CastItem? = null
            var passedToReceiver = false
            var swapping = false
            try {
                if (!network.available()) return@launch finish(error = R.string.cast_disconnected)
                item = queue.prepareQuality(index, height, codec)
                val latest = state.value
                val current = latest.progress
                if (current?.index != index || !latest.canControl || latest.completed) {
                    if (!latest.closing) messages.tryEmit(R.string.cast_quality_kept)
                    qualityDiag("prepare", "kept")
                    return@launch
                }
                if (!network.available()) return@launch finish(error = R.string.cast_disconnected)
                if (!queue.mayContinue(0L)) return@launch finish()
                // 发起网络准备时旧进度继续轮询；只在真正切换时暂时独占 AVTransport。
                val before = state.value
                if (!before.canControl || before.completed || before.progress?.index != index) return@launch
                poll?.cancel()
                swapping = true
                publish(before.copy(preparingQuality = false, switchingQuality = true))
                val episode = queue.episodes[index]
                passedToReceiver = true
                val result = tv.replaceVariant(item.media, "${episode.seriesTitle} · ${episode.title}")
                if (result.applied) {
                    activeCodec = item.codec
                    qualityDiag("switch", "applied")
                } else {
                    qualityDiag(if (result.restored) "restore" else "switch", if (result.restored) "restored" else "kept")
                    messages.tryEmit(R.string.cast_quality_kept)
                }
                val duration = result.position.durationMs ?: current.duration
                val position = result.position.positionMs ?: current.position
                seekTracker.clear()
                lastTick = SystemClock.elapsedRealtime()
                lastSave = 0L
                publish(before.copy(
                    progress = current.copy(position = position, duration = duration),
                    playing = result.position.advancing,
                    quality = if (result.applied) item.quality else before.quality,
                    preparingQuality = false,
                    switchingQuality = false,
                ))
                refresh()
            } catch (error: TvSourceChanged) {
                qualityDiag("switch", "source_changed", error)
                finish(error = R.string.cast_other_input, tellTv = false)
            } catch (error: TvVariantRecoveryFailed) {
                qualityDiag("restore", "failed", error)
                finish(error = R.string.cast_quality_recovery_failed)
            } catch (error: Exception) {
                currentCoroutineContext().ensureActive()
                qualityDiag(if (swapping) "switch" else "prepare", "kept", error)
                messages.tryEmit(R.string.cast_quality_kept)
                val latest = state.value
                if (swapping && !latest.closing) {
                    publish(latest.copy(preparingQuality = false, switchingQuality = false))
                    refresh()
                }
            } finally {
                if (!passedToReceiver) item?.media?.close()
                val latest = state.value
                if (!latest.closing && latest.progress?.index == index && latest.preparingQuality) {
                    publish(latest.copy(preparingQuality = false))
                }
            }
        }
    }

    private fun playEpisode(index: Int, start: Long = 0L) {
        val episode = queue.episodes.getOrNull(index) ?: return
        val before = state.value
        if (before.closing) return
        poll?.cancel()
        request?.cancel()
        qualityJob?.cancel()
        seekTracker.clear()
        heldWithNext = false
        publish(before.copy(loadingIndex = index, completed = false, decidingNext = false, preparingQuality = false))
        request = scope.launch {
            var switching = false
            try {
                if (!network.available()) return@launch finish(error = R.string.cast_disconnected)
                if (before.progress != null) save(before.progress, true)
                if (!queue.mayContinue(0L)) return@launch finish()
                val item = queue.prepare(index)
                if (!network.available()) {
                    item.media.close()
                    return@launch finish(error = R.string.cast_disconnected)
                }
                switching = true
                val resumed = tv.start(item.media, "${episode.seriesTitle} · ${episode.title}", start)
                if (!resumed) messages.tryEmit(R.string.cast_seek_unsupported)
                val duration = if (before.progress == null) queue.initial.duration else 0L
                lastTick = SystemClock.elapsedRealtime()
                lastSave = 0L
                if (resumed && start >= 1000L) seekTracker.onSeekRequested(start, duration, lastTick)
                activeCodec = item.codec
                publish(CastState(CastProgress(index, if (resumed) start else 0L, duration), playing = true, quality = item.quality))
                refresh()
                if (before.progress == null) {
                    logCast("receiver", "connected", "ready", SystemClock.elapsedRealtime())
                    if (volume.value !is CastVolumeState.Available) queryVolume()
                }
            } catch (error: Exception) {
                currentCoroutineContext().ensureActive()
                val message = if (error is IncompatibleCastSource) R.string.cast_no_media else R.string.cast_failed
                if (!switching && before.progress != null && !before.completed) {
                    // 新集尚未交给电视，继续控制原来正在播放的节目。
                    messages.tryEmit(message)
                    publish(before.copy(preparingQuality = false))
                    refresh()
                } else finish(error = message)
            }
        }
    }

    fun setPlaying(play: Boolean) {
        val snapshot = state.value
        if (!snapshot.canControl || snapshot.playing == play) return
        if (snapshot.completed && play) return select(snapshot.progress!!.index)
        control { if (play) tv.play() else tv.pause() }
    }

    fun seek(target: Long) {
        val progress = state.value.progress ?: return
        if (progress.duration <= 0) return
        control {
            val requested = PlayerSeekTracker.clampPosition(target, progress.duration)
            tv.seek(requested)
            seekTracker.onSeekRequested(requested, progress.duration, SystemClock.elapsedRealtime())
            publish(state.value.copy(progress = progress.copy(position = requested), completed = false))
        }
    }

    private fun control(action: suspend () -> Unit) {
        if (!state.value.canControl) return
        poll?.cancel()
        publish(state.value.copy(sending = true))
        request = scope.launch {
            try {
                if (!network.available()) return@launch finish(error = R.string.cast_disconnected)
                action()
            } catch (_: Exception) {
                currentCoroutineContext().ensureActive()
                messages.tryEmit(R.string.cast_control_failed)
            }
            refresh()
        }
    }

    private suspend fun save(progress: CastProgress, force: Boolean) {
        val now = SystemClock.elapsedRealtime()
        if (force && progress == lastForcedProgress) return
        if (!force && lastSave > 0 && now - lastSave < 5000) return
        try {
            queue.save(progress, force)
            lastForcedProgress = if (force) progress else null
            lastSave = now
        } catch (failure: Exception) {
            currentCoroutineContext().ensureActive()
            if (BuildConfig.DEBUG) Log.d("HgCast", "history: ${failure.javaClass.simpleName}")
        }
    }

    private fun warmFollowing(index: Int): Deferred<CastSeason?>? {
        if (queue.offlineOnly || index != queue.episodes.lastIndex) return null
        val previous = seasonProbe
        if (previous?.first == index) return previous.second
        previous?.second?.cancel()
        return scope.async {
            try {
                queue.resolveFollowing(index)
            } catch (failure: Exception) {
                currentCoroutineContext().ensureActive()
                null
            }
        }.also { seasonProbe = index to it }
    }

    private fun refresh() {
        poll = scope.launch {
            var failures = 0
            var missingNetwork = false
            var previousMixedZero = false
            val endTracker = CastEndTracker()
            while (isActive && !state.value.closing) {
                if (!network.available()) {
                    if (missingNetwork) return@launch finish(error = R.string.cast_disconnected)
                    missingNetwork = true
                    delay(500)
                    continue
                }
                missingNetwork = false
                val before = state.value
                val previous = before.progress ?: return@launch
                val queryStart = SystemClock.elapsedRealtime()
                val result = try {
                    tv.position()
                } catch (_: TvSourceChanged) {
                    return@launch finish(error = R.string.cast_other_input, tellTv = false)
                } catch (failure: Exception) {
                    currentCoroutineContext().ensureActive()
                    if (BuildConfig.DEBUG) Log.d("HgCast", "poll: ${failure.javaClass.simpleName}")
                    if (++failures >= 3) return@launch finish(error = R.string.cast_disconnected)
                    publish(before.copy(sending = false))
                    delay(1500)
                    continue
                }
                failures = 0
                val now = SystemClock.elapsedRealtime()
                val elapsed = if (before.playing) (now - lastTick).coerceAtLeast(0) else 0L
                lastTick = now
                val length = result.durationMs ?: previous.duration
                val advancingZero = result.advancing && result.positionMs == 0L
                val mixedZeroAtTail = advancingZero && !previousMixedZero && before.playing &&
                    length > 0 && length - previous.position in 0..3500L && !seekTracker.hasPendingSeek()
                previousMixedZero = advancingZero
                val raw = result.positionMs?.takeUnless { it == 0L && (result.stopped || mixedZeroAtTail) }
                    ?: previous.position
                val position = seekTracker.resolvePosition(raw, length, now)
                val settling = seekTracker.hasPendingSeek()
                val end = endTracker.observe(result, before.playing, previous.duration, now, settling)
                val verifyingStop = end == CastEndObservation.VERIFY_STOP
                val completed = end == CastEndObservation.EPISODE_FINISHED
                val playing = if (settling && result.stopped) before.playing else result.advancing
                if (visible && !before.sending && !settling && !result.stopped && now - lastSyncDiag >= 1800L) {
                    val changedState = playing != before.playing
                    val expected = previous.position + elapsed
                    val jumped = result.positionMs?.let { abs(it - expected) >= 3500L } == true
                    if (changedState || jumped) {
                        val reason = if (changedState && jumped) "both" else if (changedState) "state_change" else "progress_jump"
                        logCast("sync", "poll", reason, queryStart) { put("interval_ms", before.pollDelayMs(true)) }
                        lastSyncDiag = now
                    }
                }
                val progress = previous.copy(position = if (completed) length else position, duration = length)
                // 保存历史和检查定时器都可能挂起。决定是否换集前不要释放后台唤醒锁，
                // 也不能让此刻发生的 Home 把这次片尾当成“已播完且等待退出”。
                val update = CastState(progress, playing = playing, completed = completed, decidingNext = completed,
                    quality = before.quality, preparingQuality = before.preparingQuality)
                if (!verifyingStop) {
                    publish(update)
                    save(progress, !settling && (result.stopped || before.playing && !playing))
                }
                val allowed = try {
                    queue.mayContinue(elapsed)
                } catch (_: Exception) {
                    currentCoroutineContext().ensureActive()
                    false
                }
                if (!allowed) return@launch finish()
                if (settling || verifyingStop) {
                    delay(350)
                    continue
                }
                if (completed) {
                    val stopAfterEpisode = queue.sleepTimer.consumeEpisodeCompletionStop()
                    if (!stopAfterEpisode && progress.index == queue.episodes.lastIndex) {
                        val candidate = withTimeoutOrNull(4_000L) { warmFollowing(progress.index)?.await() }
                        if (candidate != null && !state.value.closing && state.value.progress?.index == progress.index) {
                            if (!network.available()) return@launch finish(error = R.string.cast_disconnected)
                            val stillAllowed = try {
                                queue.mayContinue(0L)
                            } catch (_: Exception) {
                                currentCoroutineContext().ensureActive()
                                false
                            }
                            if (!stillAllowed) return@launch finish()
                            queue.appendFollowing(progress.index, candidate)
                        }
                    }
                    val hasNext = progress.index < queue.episodes.lastIndex
                    when (afterCastEpisode(hasNext, stopAfterEpisode, visible, choosingEpisode)) {
                        CastCompletion.NEXT -> playEpisode(progress.index + 1)
                        CastCompletion.END -> finish(tellTv = false)
                        CastCompletion.HOLD -> {
                            heldWithNext = hasNext && !stopAfterEpisode
                            publish(update.copy(decidingNext = false))
                        }
                    }
                    return@launch
                }
                if (playing && length > 0L && progress.position >= length / 2) warmFollowing(progress.index)
                if (end == CastEndObservation.EXTERNAL_STOP) return@launch finish(tellTv = false)
                withTimeoutOrNull(update.pollDelayMs(visible, SystemClock.elapsedRealtime() - queryStart)) {
                    promptPoll.receive()
                }
            }
        }
    }

    fun finish(resumeHere: Boolean = false, error: Int? = null, tellTv: Boolean = true) {
        val before = state.value
        if (before.closing) return
        publish(before.copy(closing = true))
        request?.cancel()
        poll?.cancel()
        volumeReadFence.setVisible(false)
        stopVolumeObservation()
        volumeJob?.cancel()
        qualityJob?.cancel()
        seasonProbe?.second?.cancel()
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                try {
                    tv.close()
                    if (!tellTv) TvStopResult(true)
                    else if (network.available()) withTimeoutOrNull(1800) { tv.stopIfOurs() } else null
                } catch (_: TvSourceChanged) {
                    TvStopResult(true)
                } catch (_: Exception) {
                    null
                }
            }
            var progress = before.progress
            val last = result?.positionMs
            if (progress != null && last != null && last > 0 && !seekTracker.hasPendingSeek() &&
                !before.completed && before.loadingIndex == null
            ) {
                progress = progress.copy(position = PlayerSeekTracker.clampPosition(last, progress.duration))
            }
            if (progress != null) save(progress, true)
            val exit = CastExit(resumeHere, result?.stopped == true, error)
            CastPlaybackService.end(app, this@CastPlayback)
            publish(state.value.copy(progress = progress, exit = exit))
            scope.cancel()
        }
    }
}
