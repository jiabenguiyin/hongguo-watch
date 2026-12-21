package com.hongguo.watch.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MineScrollViewTest {
    @Test fun smallFingerMovementOnWatchShortcutsStaysWithinTapTolerance() {
        // Android 11 模拟器 378×496 和 466×466 实测系统滚动阈值分别为 12、14 px。
        assertTrue(withinShortcutSlop(12, 75, 78, 4f, 19f))
        assertTrue(withinShortcutSlop(12, 75, 78, 0f, -15f))
        assertTrue(withinShortcutSlop(14, 84, 80, 3f, 22f))
        assertTrue(withinShortcutSlop(14, 84, 80, -4f, -17f))
    }

    @Test fun realScrollAndLongDiagonalAreNotTreatedAsTaps() {
        assertFalse(withinShortcutSlop(12, 75, 78, 0f, 25f))
        assertFalse(withinShortcutSlop(14, 84, 80, 0f, -42f))
        assertFalse(withinShortcutSlop(14, 84, 80, 18f, 18f))
    }

    @Test fun smallOrPartiallyVisibleKeysCannotIncreaseToleranceIndefinitely() {
        assertFalse(withinShortcutSlop(30, 45, 80, 0f, 16f))
        assertFalse(withinShortcutSlop(30, 90, 36, 0f, 13f))
        assertFalse(withinShortcutSlop(12, 70, 0, 0f, 0f))
    }
}
