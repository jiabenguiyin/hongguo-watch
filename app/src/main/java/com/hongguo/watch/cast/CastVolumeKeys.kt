// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.cast

import android.view.KeyEvent

internal enum class CastVolumeInput(val diagnosticLabel: String) { PANEL("panel"), PHONE_KEY("phone_key") }

/** Pair only keys this window took on initial DOWN. Repeats of other keys belong to Android. */
internal class CastVolumeKeys {
    private val captured = mutableSetOf<Int>()

    fun dispatch(keyCode: Int, action: Int, repeats: Int, onInitialPress: (Int) -> Boolean): Boolean {
        val direction = when (keyCode) {
            KeyEvent.KEYCODE_VOLUME_UP -> 1
            KeyEvent.KEYCODE_VOLUME_DOWN -> -1
            else -> return false
        }
        return when (action) {
            KeyEvent.ACTION_DOWN -> {
                if (repeats > 0) keyCode in captured else {
                    captured.remove(keyCode)
                    onInitialPress(direction).also { if (it) captured.add(keyCode) }
                }
            }
            KeyEvent.ACTION_UP -> captured.remove(keyCode)
            else -> false
        }
    }

    fun reset() = captured.clear()
}
