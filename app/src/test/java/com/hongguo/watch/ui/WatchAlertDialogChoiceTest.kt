package com.hongguo.watch.ui

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

/** 纯数据：确认勾选快照字段在单选场景可用（UI 层替换 adapter 前会 capture）。 */
class WatchAlertDialogChoiceTest {
    @Test
    fun choiceSnapshotHoldsSingleSelection() {
        val snap = WatchAlertDialogs.ChoiceSnapshot(
            choiceMode = 1, // AbsListView.CHOICE_MODE_SINGLE
            checkedPosition = 2,
            checkedPositions = intArrayOf(2),
        )
        assertEquals(1, snap.choiceMode)
        assertEquals(2, snap.checkedPosition)
        assertArrayEquals(intArrayOf(2), snap.checkedPositions)
    }

    @Test
    fun choiceSnapshotEqualsByContent() {
        val a = WatchAlertDialogs.ChoiceSnapshot(1, 0, intArrayOf(0))
        val b = WatchAlertDialogs.ChoiceSnapshot(1, 0, intArrayOf(0))
        assertEquals(a, b)
        assertEquals(a.hashCode(), b.hashCode())
    }
}
