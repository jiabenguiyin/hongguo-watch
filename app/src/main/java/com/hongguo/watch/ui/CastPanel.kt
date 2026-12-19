// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.ui

import android.content.pm.PackageManager
import android.content.res.Configuration
import android.view.View
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.hongguo.watch.HongguoWatchApp
import com.hongguo.watch.R
import com.hongguo.watch.cast.CastExit
import com.hongguo.watch.cast.CastPlayback
import com.hongguo.watch.cast.CastPlaybackService
import com.hongguo.watch.cast.CastQueue
import com.hongguo.watch.cast.CastState
import com.hongguo.watch.cast.CastVolumeKeys
import com.hongguo.watch.cast.CastVolumeState
import com.hongguo.watch.cast.DlnaNetwork
import com.hongguo.watch.cast.Renderer
import com.hongguo.watch.databinding.PanelCastRemoteBinding
import com.hongguo.watch.player.PlayerSeekTracker
import com.hongguo.watch.player.WatchDecodePolicy
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

/** 只处理选设备与遥控页面。退后台、重新创建页面都不持有或关闭视频中继。 */
internal class CastPanel(
    private val host: PlayerActivity,
    private val queue: CastQueue,
    private val initiallyPlaying: Boolean,
    private val onConnected: () -> Unit,
    private val onExit: (resumeHere: Boolean) -> Unit,
) {
    val sessionId get() = cast?.id
    val progress get() = cast?.state?.value?.progress
    private val episodes get() = queue.episodes
    private val scope = host.lifecycleScope
    private var panel: WatchPanel? = null
    private var picker: WatchPanel? = null
    private var qualityPicker: WatchPanel? = null
    private var commentsPanel: CastCommentsPanel? = null
    private var qualityEpisode: Int? = null
    private var qualityQuery: Job? = null
    private var cast: CastPlayback? = null
    private var searchJob: Job? = null
    private var observer: Job? = null
    private var closed = false
    private var dragging = false
    private var background = false
    private val phoneVolumeKeys = CastVolumeKeys()
    private lateinit var ui: PanelCastRemoteBinding

    fun search(network: DlnaNetwork) {
        searchJob?.cancel()
        val sheet = WatchPanel(host, host.getText(R.string.cast_pick))
        panel = sheet
        val status = TextView(host).apply {
            setText(R.string.cast_searching)
            setTextColor(ContextCompat.getColor(host, R.color.watch_label))
            textSize = 12f
            val gap = WatchUi.dp(host, 6f)
            setPadding(gap, gap, gap, gap)
        }
        sheet.body(status)
        sheet.setOnCancelListener { closeSearch() }
        sheet.confirm(host.getText(R.string.cast_retry)) { search(network) }
        sheet.show()
        searchJob = scope.launch {
            val devices = try {
                network.discover()
            } catch (_: Exception) {
                currentCoroutineContext().ensureActive()
                emptyList()
            }
            if (closed || !sheet.isShowing) return@launch
            status.setText(if (devices.isEmpty()) R.string.cast_no_device else R.string.cast_select_hint)
            devices.forEach { device ->
                sheet.option("${device.name} · ${device.address.hostAddress}") { connect(network, device) }
            }
        }
    }

    private fun closeSearch() {
        if (closed) return
        closed = true
        searchJob?.cancel()
        panel?.dismiss()
        onExit(initiallyPlaying && !background)
    }

    private fun connect(network: DlnaNetwork, tv: Renderer) {
        if (closed) return
        val playback = CastPlayback(host.application as HongguoWatchApp, network, tv, queue)
        if (!CastPlaybackService.begin(host, playback)) {
            toast(R.string.cast_service_failed)
            closeSearch()
            return
        }
        attach(playback)
    }

    fun attach(playback: CastPlayback) {
        cast = playback
        playback.setVisible(!background)
        val sheet = WatchPanel(host, playback.name.take(18), showBack = false)
        panel = sheet
        ui = PanelCastRemoteBinding.inflate(host.layoutInflater)
        val viewport = ScrollView(host).apply {
            isFillViewport = true
            isVerticalScrollBarEnabled = true
            isScrollbarFadingEnabled = false
            addView(ui.root, -1, -2)
        }
        sheet.listBody(viewport)
        if (!WatchUi.useRoundLayout(host) && WatchUi.heightDp(host) >= 255) {
            ui.castTitle.maxLines = 2
            ui.castPlayback.layoutParams.apply {
                width = WatchUi.dp(host, 49f)
                height = width
            }
            ui.castSeek.layoutParams.height = WatchUi.dp(host, 38f)
            ui.root.setPadding(0, 0, 0, WatchUi.dp(host, 6f))
        }
        sheet.collapseAction(host.getText(R.string.cast_minimize)) { minimize() }
        sheet.actions(host.getText(R.string.cast_back), host.getText(R.string.cast_stop), onDecline = {
            playback.finish()
        }) {
            playback.finish(resumeHere = true)
        }
        sheet.setOnCancelListener {
            if (progress != null && !playback.state.value.completed) minimize() else playback.finish()
        }
        ui.castPrevious.setOnClickListener { progress?.let { playback.select(it.index - 1) } }
        ui.castNext.setOnClickListener { progress?.let { playback.select(it.index + 1) } }
        ui.castEpisodes.setOnClickListener { chooseEpisode() }
        ui.castQuality.setOnClickListener { chooseQuality(playback) }
        ui.castComments.visibility = if (queue.offlineOnly) View.GONE else View.VISIBLE
        ui.castComments.setOnClickListener { openComments(playback) }
        ui.castPlayback.setOnClickListener { playback.setPlaying(!playback.state.value.playing) }
        ui.castVolumeDown.setOnClickListener { playback.adjustVolume(-1) }
        ui.castVolumeUp.setOnClickListener { playback.adjustVolume(1) }
        ui.castVolumeLabel.setOnClickListener { playback.queryVolume() }
        if (isPhoneRemote()) {
            sheet.setOnKeyListener { _, keyCode, event ->
                phoneVolumeKeys.dispatch(keyCode, event.action, event.repeatCount) { direction ->
                    !closed && !background && panel === sheet && sheet.isShowing &&
                        sheet.window?.decorView?.hasWindowFocus() == true &&
                        host.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) &&
                        playback.adjustVolumeFromPhoneKey(direction)
                }
            }
        }
        renderVolume(playback.volume.value, playback.state.value.canControl)
        ui.castSeek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onStartTrackingTouch(bar: SeekBar) { dragging = true }
            override fun onProgressChanged(bar: SeekBar, value: Int, fromUser: Boolean) {
                val state = progress ?: return
                if (fromUser) showTime(state.duration * value / 1000, state.duration)
            }
            override fun onStopTrackingTouch(bar: SeekBar) {
                dragging = false
                val state = progress ?: return
                val target = state.duration * bar.progress / 1000
                playback.seek(target)
            }
        })
        sheet.show()
        syncVolumePanelVisibility()
        observer = scope.launch {
            launch { playback.notices.collect { toast(it) } }
            launch {
                playback.volume.collect {
                    if (!closed && !background) renderVolume(it, playback.state.value.canControl)
                }
            }
            var connected = false
            playback.state.collect { state ->
                if (closed) return@collect
                if (state.progress != null && !connected) {
                    connected = true
                    onConnected()
                }
                if (state.exit != null) leave(state.exit)
                else if (!background) render(state)
            }
        }
    }

    private fun syncVolumePanelVisibility() {
        cast?.setVolumePanelVisible(
            !closed && !background && panel?.isShowing == true &&
                picker?.isShowing != true && qualityPicker?.isShowing != true && commentsPanel == null,
        )
    }

    private fun isPhoneRemote(): Boolean {
        val config = host.applicationContext.resources.configuration
        val mode = config.uiMode and Configuration.UI_MODE_TYPE_MASK
        return (mode == Configuration.UI_MODE_TYPE_NORMAL || mode == Configuration.UI_MODE_TYPE_UNDEFINED) &&
            config.smallestScreenWidthDp in 1..599 && !config.isScreenRound &&
            host.packageManager.hasSystemFeature(PackageManager.FEATURE_TOUCHSCREEN) &&
            !WatchDecodePolicy.isWatchLike(host.applicationContext)
    }

    private fun chooseQuality(playback: CastPlayback) {
        val before = playback.state.value
        val index = before.progress?.index ?: return
        if (!before.canControl || before.completed || qualityPicker?.isShowing == true) return
        val sheet = WatchPanel(host, host.getText(R.string.cast_quality_title))
        qualityPicker = sheet
        qualityEpisode = index
        val status = TextView(host).apply {
            setText(R.string.cast_quality_reading)
            setTextColor(ContextCompat.getColor(host, R.color.watch_label))
            textSize = 12f
            val gap = WatchUi.dp(host, 6f)
            setPadding(gap, gap, gap, gap)
        }
        sheet.body(status)
        sheet.setOnDismissListener {
            qualityQuery?.cancel()
            qualityPicker = null
            qualityEpisode = null
            syncVolumePanelVisibility()
        }
        sheet.show()
        syncVolumePanelVisibility()
        qualityQuery = scope.launch {
            val options = try {
                playback.qualityOptions(index)
            } catch (_: Exception) {
                currentCoroutineContext().ensureActive()
                status.setText(R.string.cast_quality_load_failed)
                return@launch
            }
            if (closed || !sheet.isShowing || playback.state.value.progress?.index != index) return@launch
            val active = playback.state.value.quality
            val values = (options + listOf(active).filter { it > 0 }).distinct().sorted()
            if (values.none { it != active }) {
                status.setText(if (queue.offlineOnly) R.string.cast_quality_offline else R.string.cast_quality_no_options)
            } else status.visibility = View.GONE
            sheet.choices(values.map { host.getString(R.string.cast_quality_value, it) }, values.indexOf(active), allowPairs = true) {
                playback.selectQuality(index, values[it])
            }
        }
    }

    private fun chooseEpisode() {
        val current = progress ?: return
        val section = queue.sectionAt(current.index) ?: return
        val localEpisodes = section.season.episodes
        val localIndex = section.localIndex(current.index)
        val sheet = WatchPanel(host, host.getText(R.string.episodes))
        picker = sheet
        cast?.choosingEpisode = true
        val list = RecyclerView(host)
        val columns = WatchUi.episodeColumns(host)
        list.layoutManager = GridLayoutManager(host, columns)
        list.adapter = EpisodeAdapter { item ->
            sheet.dismiss()
            val index = localEpisodes.indexOfFirst { it.id == item.id }
            if (index >= 0 && index != localIndex) cast?.select(section.startIndex + index)
        }.also { it.submit(localEpisodes, localEpisodes[localIndex].id, gridMode = true) }
        list.clipToPadding = false
        list.overScrollMode = View.OVER_SCROLL_NEVER
        list.scrollToPosition(localIndex)
        sheet.listBody(list, scrollBody = list)
        sheet.setOnDismissListener {
            picker = null
            cast?.choosingEpisode = false
            syncVolumePanelVisibility()
        }
        sheet.show()
        syncVolumePanelVisibility()
    }

    private fun controls(enabled: Boolean) {
        val state = progress
        fun View.enabledWhen(active: Boolean) {
            isEnabled = active
            alpha = if (active) 1f else 0.4f
        }
        val section = state?.let { queue.sectionAt(it.index) }
        ui.castEpisodes.enabledWhen(enabled && (section?.season?.episodes?.size ?: 0) > 1)
        ui.castPrevious.enabledWhen(enabled && state != null && section != null && state.index > section.startIndex)
        ui.castNext.enabledWhen(enabled && state != null && section != null && state.index < section.lastIndex)
        ui.castPlayback.enabledWhen(enabled)
        ui.castSeek.isEnabled = enabled && state != null && state.duration > 0L
    }

    private fun openComments(playback: CastPlayback) {
        if (closed || background || queue.offlineOnly || commentsPanel != null) return
        val episode = castCommentEpisode(playback.state.value, episodes) ?: return
        val repo = (host.application as HongguoWatchApp).container.repository
        val sheet = CastCommentsPanel(host, repo, { castCommentEpisode(playback.state.value, episodes) }) {
            commentsPanel = null
            syncVolumePanelVisibility()
        }
        commentsPanel = sheet
        sheet.show(episode)
        syncVolumePanelVisibility()
    }

    private fun render(snapshot: CastState) {
        val commentEpisode = if (queue.offlineOnly) null else castCommentEpisode(snapshot, episodes)
        ui.castComments.isEnabled = commentEpisode != null
        ui.castComments.alpha = if (commentEpisode != null) 1f else 0.4f
        if (castCommentSessionDone(snapshot)) commentsPanel?.dismiss()
        else commentsPanel?.update(commentEpisode)
        val state = snapshot.progress ?: queue.initial
        val episode = episodes[snapshot.loadingIndex ?: state.index]
        val playing = snapshot.playing
        controls(snapshot.canControl)
        if (qualityEpisode != null && qualityEpisode != snapshot.progress?.index) qualityPicker?.dismiss()
        val canChooseQuality = snapshot.canControl && !snapshot.completed && !snapshot.preparingQuality
        ui.castQuality.isEnabled = canChooseQuality
        ui.castQuality.alpha = if (canChooseQuality) 1f else 0.4f
        ui.castQuality.text = if (snapshot.quality > 0) host.getString(R.string.cast_quality_value, snapshot.quality)
            else host.getText(R.string.cast_quality)
        ui.castQuality.contentDescription = if (snapshot.quality > 0) {
            host.getString(R.string.cast_quality_accessibility, snapshot.quality)
        } else host.getText(R.string.cast_quality_title)
        cast?.let { renderVolume(it.volume.value, snapshot.canControl) }
        ui.castTitle.text = episode.seriesTitle
        val label = when {
            snapshot.closing -> R.string.cast_returning
            snapshot.switchingQuality -> R.string.cast_quality_switching
            snapshot.preparingQuality -> R.string.cast_quality_preparing
            snapshot.loadingIndex != null -> if (snapshot.progress == null) R.string.cast_connecting else R.string.cast_loading
            snapshot.completed -> R.string.cast_finished
            playing -> R.string.cast_playing
            else -> R.string.cast_paused
        }
        ui.castState.text = host.getString(R.string.cast_episodes, episode.number, host.getText(label))
        val active = playing && !snapshot.closing && snapshot.loadingIndex == null && !snapshot.switchingQuality
        ui.castState.setTextColor(ContextCompat.getColor(host, if (active) R.color.watch_teal else R.color.watch_label))
        ui.castPlayback.setImageResource(if (active) R.drawable.ic_pause else R.drawable.ic_play)
        ui.castPlayback.contentDescription = host.getText(if (active) R.string.cast_pause else R.string.cast_play)
        if (!dragging) {
            val switching = snapshot.loadingIndex != null && snapshot.progress != null
            ui.castSeek.progress = if (switching) 0 else PlayerSeekTracker.progressPermille(state.position, state.duration)
            if (switching) showTime(0, 0) else showTime(state.position, state.duration)
        }
    }

    private fun renderVolume(state: CastVolumeState, canControl: Boolean) {
        val available = state as? CastVolumeState.Available
        val enabled = canControl && available != null && cast?.state?.value?.completed != true
        ui.castVolumeDown.isEnabled = enabled && available?.volume?.canLower == true
        ui.castVolumeUp.isEnabled = enabled && available?.volume?.canRaise == true
        ui.castVolumeDown.alpha = if (ui.castVolumeDown.isEnabled) 1f else 0.4f
        ui.castVolumeUp.alpha = if (ui.castVolumeUp.isEnabled) 1f else 0.4f
        ui.castVolumeLabel.text = when (state) {
            is CastVolumeState.Available -> host.getString(when {
                state.sending -> R.string.cast_volume_working
                !state.volume.adjustable -> R.string.cast_volume_read_only
                else -> R.string.cast_volume_level
            }, state.volume.level)
            CastVolumeState.Checking -> host.getText(R.string.cast_volume_checking)
            CastVolumeState.Unsupported -> host.getText(R.string.cast_volume_unsupported)
            CastVolumeState.Retry -> host.getText(R.string.cast_volume_retry)
        }
        ui.castVolumeLabel.isClickable = canControl &&
            (state == CastVolumeState.Retry || available != null && !available.sending)
        ui.castVolumeLabel.isFocusable = ui.castVolumeLabel.isClickable
    }

    private fun showTime(position: Long, duration: Long) {
        fun time(ms: Long) = "%d:%02d".format(ms / 60_000, ms / 1000 % 60)
        ui.castTime.text = time(position)
        ui.castDuration.text = if (duration > 0) time(duration) else "--:--"
    }

    private fun toast(message: Int) {
        if (!background && !host.isFinishing) Toast.makeText(host, message, Toast.LENGTH_SHORT).show()
    }

    private fun minimize() {
        if (closed || host.isFinishing || cast?.state?.value?.closing == true) return
        if (!host.moveTaskToBack(true)) {
            if (panel?.isShowing == false) panel?.show()
            toast(R.string.cast_minimize_failed)
        }
    }

    fun foreground() {
        background = false
        if (closed) return
        cast?.let {
            it.setVisible(true)
            if (panel?.isShowing == false && !it.state.value.closing) panel?.show()
            syncVolumePanelVisibility()
            render(it.state.value)
        }
    }

    fun background() {
        background = true
        phoneVolumeKeys.reset()
        qualityPicker?.dismiss()
        commentsPanel?.dismiss()
        if (closed) return
        val playback = cast ?: return closeSearch()
        syncVolumePanelVisibility()
        playback.setVisible(false)
    }

    fun detach(finishing: Boolean) {
        val wasOpen = !closed
        closed = true
        syncVolumePanelVisibility()
        phoneVolumeKeys.reset()
        searchJob?.cancel()
        observer?.cancel()
        picker?.dismiss()
        qualityPicker?.dismiss()
        commentsPanel?.dismiss()
        panel?.dismiss()
        if (wasOpen) {
            if (finishing) cast?.finish() else cast?.setVisible(false)
        }
    }

    private fun leave(exit: CastExit) {
        closed = true
        syncVolumePanelVisibility()
        phoneVolumeKeys.reset()
        picker?.dismiss()
        qualityPicker?.dismiss()
        commentsPanel?.dismiss()
        panel?.dismiss()
        exit.error?.let { toast(it) }
        fun canPlayHere() = !background && !host.isFinishing && host.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
        val resume = if (progress == null) initiallyPlaying else exit.resumeHere
        if (!resume || !canPlayHere() || exit.stopped) {
            onExit(resume && canPlayHere())
        } else {
            scope.launch {
                val confirmed = host.awaitWatchApproval(
                    R.string.cast_back, host.getText(R.string.cast_stop_uncertain),
                    R.string.cast_continue_here, R.string.update_cancel,
                )
                onExit(confirmed && canPlayHere())
            }
        }
        observer?.cancel()
    }
}
