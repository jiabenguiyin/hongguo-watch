// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.ui

import android.app.Activity
import android.database.ContentObserver
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.widget.ScrollView
import android.widget.SeekBar
import com.hongguo.watch.R
import com.hongguo.watch.databinding.PanelAudiobookVolumeBinding
import kotlin.math.roundToInt

/** The system owns the volume for the active output. Never restore a saved level on entry. */
internal fun Activity.showAudiobookVolume() {
    val panel = WatchPanel(this, getText(R.string.audiobook_volume))
    val audio = getSystemService(AudioManager::class.java)
    val stream = AudioManager.STREAM_MUSIC
    panel.setVolumeControlStream(stream)
    if (audio == null || audio.isVolumeFixed) {
        panel.message(getString(R.string.audiobook_volume_fixed))
        panel.show()
        return
    }
    val ui = PanelAudiobookVolumeBinding.inflate(layoutInflater)
    ui.root.gravity = Gravity.CENTER_VERTICAL
    val controls = ScrollView(this).apply {
        isFillViewport = true
        isVerticalScrollBarEnabled = false
        addView(ui.root, -1, -2)
    }
    panel.listBody(controls, controls)
    panel.confirm(getString(R.string.audiobook_volume_done)) {}

    fun minimum() = if (Build.VERSION.SDK_INT >= 28) audio.getStreamMinVolume(stream) else 0

    fun refresh() {
        val min = minimum()
        val max = audio.getStreamMaxVolume(stream).coerceAtLeast(min)
        val current = audio.getStreamVolume(stream).coerceIn(min, max)
        val range = (max - min).coerceAtLeast(1)
        ui.volumeBar.max = range
        ui.volumeBar.progress = current - min
        ui.volumeBar.isEnabled = max > min
        ui.level.text = getString(R.string.audiobook_volume_percent, ((current - min) * 100f / range).roundToInt())
        ui.lower.isEnabled = current > min
        ui.raiseVolume.isEnabled = current < max
        ui.lower.alpha = if (ui.lower.isEnabled) 1f else 0.35f
        ui.raiseVolume.alpha = if (ui.raiseVolume.isEnabled) 1f else 0.35f
    }

    fun adjust(target: Int) {
        try {
            val min = minimum()
            val max = audio.getStreamMaxVolume(stream).coerceAtLeast(min)
            audio.setStreamVolume(stream, target.coerceIn(min, max), 0)
        } catch (_: SecurityException) {
            android.widget.Toast.makeText(this, R.string.audiobook_volume_fixed, android.widget.Toast.LENGTH_SHORT).show()
        }
        refresh()
    }
    ui.lower.setOnClickListener { adjust(audio.getStreamVolume(stream) - 1) }
    ui.raiseVolume.setOnClickListener { adjust(audio.getStreamVolume(stream) + 1) }
    ui.volumeBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
        override fun onProgressChanged(bar: SeekBar, progress: Int, fromUser: Boolean) {
            if (fromUser) adjust(minimum() + progress)
        }
        override fun onStartTrackingTouch(bar: SeekBar) = Unit
        override fun onStopTrackingTouch(bar: SeekBar) = refresh()
    })
    val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
        override fun onChange(selfChange: Boolean) {
            if (panel.isShowing && !ui.volumeBar.isPressed) refresh()
        }
    }
    // WatchPanel owns its show listener for immersive mode and round-screen insets.
    refresh()
    panel.show()
    val registered = runCatching {
        contentResolver.registerContentObserver(Settings.System.CONTENT_URI, true, observer)
    }.isSuccess
    if (registered) panel.setOnDismissListener { contentResolver.unregisterContentObserver(observer) }
}
