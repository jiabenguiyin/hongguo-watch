package com.hongguo.watch.ui

import com.hongguo.watch.data.SettingsStore
import org.junit.Assert.assertEquals
import org.junit.Test

class QualitySheetOptionsTest {
    @Test
    fun emptyLadderShowsAllDefaults() {
        assertEquals(
            listOf(360, 480, 540, 720, 1080),
            QualitySheetOptions.visibleOptions(emptyList()),
        )
    }

    @Test
    fun hidesMissingExactOptions() {
        assertEquals(listOf(480, 720), QualitySheetOptions.visibleOptions(listOf(480, 720)))
        assertEquals(listOf(360, 540), QualitySheetOptions.visibleOptions(listOf(360, 540)))
        assertEquals(listOf(480), QualitySheetOptions.visibleOptions(listOf(480)))
        assertEquals(listOf(1080), QualitySheetOptions.visibleOptions(listOf(1080)))
    }

    @Test
    fun showsOfferedEvenIfNotYetPlayable() {
        // 上游声明 360/480/540/720/1080 → 全部展示给用户
        assertEquals(
            listOf(360, 480, 540, 720, 1080),
            QualitySheetOptions.visibleOptions(
                offeredQualities = listOf(360, 480, 540, 720, 1080),
                playableQualities = listOf(1080),
            ),
        )
    }

    @Test
    fun ignoresNonPositiveAndDuplicates() {
        assertEquals(
            listOf(480, 720),
            QualitySheetOptions.visibleOptions(listOf(0, 480, 480, 720, -1)),
        )
    }

    @Test
    fun mapsOddRungsAndCanonical576To540() {
        assertEquals(listOf(360), QualitySheetOptions.visibleOptions(listOf(240)))
        assertEquals(listOf(540), QualitySheetOptions.visibleOptions(listOf(576)))
        assertEquals(540, SettingsStore.canonicalDecodedQuality(576))
        assertEquals(360, SettingsStore.normalizeQuality(360))
        assertEquals(540, SettingsStore.normalizeQuality(540))
    }
}
