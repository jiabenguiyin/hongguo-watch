package com.hongguo.watch.player

import com.hongguo.watch.player.PlayerControlsVisibilityPolicy.Action
import com.hongguo.watch.player.PlayerControlsVisibilityPolicy.LoadOrigin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlayerControlsVisibilityPolicyTest {

    @Test
    fun autoAdvanceDoesNotPopUpControls() {
        assertEquals(
            Action.KEEP_CURRENT,
            PlayerControlsVisibilityPolicy.onEpisodeLoad(LoadOrigin.AUTO_ADVANCE, locked = false),
        )
        assertEquals(
            Action.KEEP_CURRENT,
            PlayerControlsVisibilityPolicy.onEpisodeLoad(LoadOrigin.AUTO_ADVANCE, locked = true),
        )
    }

    @Test
    fun autoRecoveryDoesNotPopUpControls() {
        assertEquals(
            Action.KEEP_CURRENT,
            PlayerControlsVisibilityPolicy.onEpisodeLoad(LoadOrigin.AUTO_RECOVERY, locked = false),
        )
    }

    @Test
    fun initialAndManualLoadsShowControlsUnlessLocked() {
        assertEquals(
            Action.SHOW_CONTROLS,
            PlayerControlsVisibilityPolicy.onEpisodeLoad(LoadOrigin.INITIAL, locked = false),
        )
        assertEquals(
            Action.SHOW_CONTROLS,
            PlayerControlsVisibilityPolicy.onEpisodeLoad(LoadOrigin.MANUAL, locked = false),
        )
        assertEquals(
            Action.KEEP_CURRENT,
            PlayerControlsVisibilityPolicy.onEpisodeLoad(LoadOrigin.INITIAL, locked = true),
        )
        assertEquals(
            Action.KEEP_CURRENT,
            PlayerControlsVisibilityPolicy.onEpisodeLoad(LoadOrigin.MANUAL, locked = true),
        )
    }

    @Test
    fun autoHideOnlyScheduledWhenControlsVisibleAndUnlocked() {
        assertTrue(PlayerControlsVisibilityPolicy.shouldScheduleAutoHide(locked = false, controlsVisible = true))
        assertFalse(PlayerControlsVisibilityPolicy.shouldScheduleAutoHide(locked = false, controlsVisible = false))
        assertFalse(PlayerControlsVisibilityPolicy.shouldScheduleAutoHide(locked = true, controlsVisible = true))
        assertFalse(PlayerControlsVisibilityPolicy.shouldScheduleAutoHide(locked = true, controlsVisible = false))
    }
}
