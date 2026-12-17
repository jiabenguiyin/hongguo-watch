// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.cast

import android.view.KeyEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CastVolumeKeysTest {
    private val keys = CastVolumeKeys()
    private val routed = mutableListOf<Int>()
    private fun send(key: Int, action: Int, repeats: Int = 0, route: Boolean = true) =
        keys.dispatch(key, action, repeats) { direction ->
            routed.add(direction)
            route
        }

    @Test fun oneHeldVolumePressIsRoutedExactlyOnceAndKeepsItsKeyUp() {
        assertTrue(send(KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.ACTION_DOWN))
        for (repeat in 1..20) assertTrue(send(KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.ACTION_DOWN, repeats = repeat))
        assertTrue(send(KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.ACTION_UP, route = false))
        assertEquals(listOf(1), routed)
        assertTrue(send(KeyEvent.KEYCODE_VOLUME_DOWN, KeyEvent.ACTION_DOWN))
        assertTrue(send(KeyEvent.KEYCODE_VOLUME_DOWN, KeyEvent.ACTION_UP))
        assertEquals(listOf(1, -1), routed)
    }

    @Test fun systemKeepsUnavailableKeyForItsWholePressEvenIfRemoteBecomesAvailable() {
        assertFalse(send(KeyEvent.KEYCODE_VOLUME_DOWN, KeyEvent.ACTION_DOWN, route = false))
        assertFalse(send(KeyEvent.KEYCODE_VOLUME_DOWN, KeyEvent.ACTION_DOWN, repeats = 1, route = true))
        assertFalse(send(KeyEvent.KEYCODE_VOLUME_DOWN, KeyEvent.ACTION_UP))
        assertEquals(listOf(-1), routed)
        assertTrue(send(KeyEvent.KEYCODE_VOLUME_DOWN, KeyEvent.ACTION_DOWN))
        assertEquals(listOf(-1, -1), routed)
    }

    @Test fun resetHandsFurtherRepeatsAndReleaseToSystemAndOtherKeysNeverRoute() {
        assertFalse(send(KeyEvent.KEYCODE_VOLUME_MUTE, KeyEvent.ACTION_DOWN))
        assertFalse(send(KeyEvent.KEYCODE_BACK, KeyEvent.ACTION_DOWN))
        assertTrue(send(KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.ACTION_DOWN))
        keys.reset()
        assertFalse(send(KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.ACTION_DOWN, repeats = 2))
        assertFalse(send(KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.ACTION_UP))
        assertEquals(listOf(1), routed)
    }
}
