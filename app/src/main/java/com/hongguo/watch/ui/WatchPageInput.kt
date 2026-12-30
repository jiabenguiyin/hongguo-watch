// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.ui

import android.view.KeyEvent
import android.view.MotionEvent
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

internal object WatchPageInput {
    fun step(axis: Float, vertical: Float): Int? {
        val value = axis.takeIf { it.isFinite() && it != 0f }
            ?: vertical.takeIf { it.isFinite() && it != 0f } ?: return null
        return if (value > 0f) -1 else 1
    }

    fun rotation(event: MotionEvent): Int? =
        if (event.actionMasked == MotionEvent.ACTION_SCROLL) {
            val crown = if (android.os.Build.VERSION.SDK_INT >= 26) event.getAxisValue(MotionEvent.AXIS_SCROLL) else 0f
            step(crown, event.getAxisValue(MotionEvent.AXIS_VSCROLL))
        } else null

    fun key(code: Int): Int? = when (code) {
        KeyEvent.KEYCODE_PAGE_UP, KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_LEFT -> -1
        KeyEvent.KEYCODE_PAGE_DOWN, KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_RIGHT -> 1
        else -> null
    }

    /**
     * A tap in the middle opens controls by default; when [fullScreenTap] is enabled,
     * tapping anywhere turns forward while swipe/crown/long-press still go back or open menu.
     * Ambiguous moves don't trigger a tap.
     */
    fun action(
        width: Int,
        height: Int,
        x: Float,
        dx: Float,
        dy: Float,
        slop: Int,
        fullScreenTap: Boolean = false,
    ): Int? {
        if (min(width, height) <= 0 || !x.isFinite() || !dx.isFinite() || !dy.isFinite()) return null
        val distance = max(abs(dx), abs(dy))
        if (distance <= slop) {
            if (fullScreenTap) return 1
            return when {
                x < width * .32f -> -1
                x > width * .68f -> 1
                else -> 0
            }
        }
        if (distance < max(slop * 1.5f, min(width, height) * .095f)) return null
        val move = if (abs(dx) > abs(dy)) dx else dy
        return if (move > 0f) -1 else 1
    }
}
