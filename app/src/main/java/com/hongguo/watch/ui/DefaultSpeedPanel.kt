// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.ui

import android.content.Context
import android.view.View
import android.widget.TextView
import android.widget.Toast
import androidx.core.text.buildSpannedString
import androidx.core.text.color
import androidx.core.text.scale
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.hongguo.watch.R
import com.hongguo.watch.data.SettingsStore
import com.hongguo.watch.databinding.ViewVideoSpeedsBinding
import com.hongguo.watch.player.DefaultSpeedMode
import com.hongguo.watch.player.VideoSpeedDefaults
import java.io.IOException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Same touch positions for an immediate speed change and a saved default. */
internal class VideoSpeedGrid(grid: ViewVideoSpeedsBinding) {
    private val choices = with(grid) {
        listOf(speed075, speed100, speed125, speed150, speed200, speed300)
            .zip(SettingsStore.SPEED_OPTIONS)
    }

    fun bind(onSelect: (Float) -> Unit) {
        choices.forEach { (button, speed) ->
            WatchUi.fitButtonLabel(button)
            button.setOnClickListener { onSelect(speed) }
        }
    }

    fun highlight(selected: Float?) = choices.forEach { (button, speed) ->
        button.isSelected = speed == selected
    }

    fun setRowHeight(heightPx: Int) {
        choices.forEach { (button, _) ->
            val params = button.layoutParams
            if (params.height != heightPx) {
                params.height = heightPx
                button.layoutParams = params
            }
        }
    }
}

/** One preference and one picker for Settings and the player's speed sheet.
 * The player starts a new speed session separately. This observer never changes playback. */
internal fun WatchDisplayActivity.bindDefaultSpeed(
    button: View,
    value: TextView,
    store: SettingsStore,
    initial: VideoSpeedDefaults,
    compact: Boolean = false,
    onModeChanged: (DefaultSpeedMode) -> Unit = {},
) {
    var state = initial
    fun render(next: VideoSpeedDefaults) {
        if (state.mode != next.mode) onModeChanged(next.mode)
        state = next
        value.text = speedSummary(next, compact)
        button.contentDescription = getString(R.string.settings_default_speed) + " · " + speedSummary(next, false)
    }
    render(initial)
    onModeChanged(initial.mode)
    button.isEnabled = true
    button.setOnClickListener {
        showSpeedDefaults(state) { mode, fixed ->
            if (state.mode == mode && state.fixed == fixed) return@showSpeedDefaults
            button.isEnabled = false
            lifecycleScope.launch {
                try {
                    val saved = withContext(NonCancellable) { store.setVideoSpeedDefaults(mode, fixed) }
                    if (saved != state) render(saved)
                } catch (_: IOException) {
                    Toast.makeText(this@bindDefaultSpeed, R.string.settings_speed_save_error, Toast.LENGTH_SHORT).show()
                } finally {
                    button.isEnabled = true
                }
            }
        }
    }
    lifecycleScope.launch {
        repeatOnLifecycle(Lifecycle.State.STARTED) {
            store.videoSpeedDefaultsFlow.collect { if (it != state) render(it) }
        }
    }
}

private fun Context.speedSummary(setting: VideoSpeedDefaults, compact: Boolean): String =
    when (setting.mode) {
        DefaultSpeedMode.LAST -> getString(R.string.settings_speed_last)
        DefaultSpeedMode.FIXED -> SettingsStore.formatSpeed(setting.fixed).let {
            if (compact) it else getString(R.string.settings_speed_fixed_value, it)
        }
        DefaultSpeedMode.RECOMMENDED -> when {
            compact -> getString(R.string.settings_speed_recommend)
            setting.recommended != null ->
                getString(R.string.settings_speed_pick, SettingsStore.formatSpeed(setting.recommended))
            else -> getString(R.string.settings_speed_learning)
        }
    }

private fun WatchDisplayActivity.showSpeedDefaults(
    selected: VideoSpeedDefaults,
    save: (DefaultSpeedMode, Float) -> Unit,
) {
    val recommended = buildSpannedString {
        append(getString(R.string.settings_speed_recommend)).append('\n')
        color(getColor(R.color.watch_label)) {
            scale(0.82f) {
                append(selected.recommended?.let {
                    getString(R.string.settings_speed_suggested, SettingsStore.formatSpeed(it))
                } ?: getString(R.string.settings_speed_learn_local))
            }
        }
    }
    val remember = getString(R.string.settings_speed_remember, SettingsStore.formatSpeed(selected.last))
    val modes = listOf(DefaultSpeedMode.RECOMMENDED, DefaultSpeedMode.LAST)
    WatchPanel(this, getText(R.string.settings_default_speed)).apply {
        message(getText(R.string.settings_speed_next), 11f)
        choices(listOf(recommended, remember), modes.indexOf(selected.mode), allowPairs = false) {
            save(modes[it], selected.fixed)
        }
        message(getText(R.string.settings_speed_fixed), 11f)
        val grid = ViewVideoSpeedsBinding.inflate(layoutInflater)
        val options = VideoSpeedGrid(grid)
        options.setRowHeight(WatchUi.dp(context, if (WatchUi.useRoundLayout(context)) 34f else 40f))
        options.highlight(selected.fixed.takeIf { selected.mode == DefaultSpeedMode.FIXED })
        options.bind { speed ->
            dismiss()
            save(DefaultSpeedMode.FIXED, speed)
        }
        body(grid.root)
        message(getText(R.string.settings_speed_info), 11f)
        message(getText(R.string.settings_speed_hint), 11f)
        show()
    }
}
