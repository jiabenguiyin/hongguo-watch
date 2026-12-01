package com.hongguo.watch.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class QualitySheetOptionsTest {
    @Test
    fun emptyLadderShowsAllDefaults() {
        assertEquals(listOf(480, 720, 1080), QualitySheetOptions.visibleOptions(emptyList()))
    }

    @Test
    fun hidesMissingExactOptions() {
        assertEquals(listOf(480, 720), QualitySheetOptions.visibleOptions(listOf(480, 720)))
        assertEquals(listOf(480), QualitySheetOptions.visibleOptions(listOf(480)))
        assertEquals(listOf(1080), QualitySheetOptions.visibleOptions(listOf(1080)))
    }

    @Test
    fun ignoresNonPositiveAndDuplicates() {
        assertEquals(
            listOf(480, 720),
            QualitySheetOptions.visibleOptions(listOf(0, 480, 480, 720, -1)),
        )
    }

    @Test
    fun mapsOddRungsWhenNoExactChipMatch() {
        // 仅 360/540：归到 480（normalize），不展示空的 720/1080
        assertEquals(listOf(480), QualitySheetOptions.visibleOptions(listOf(360, 540)))
    }
}
