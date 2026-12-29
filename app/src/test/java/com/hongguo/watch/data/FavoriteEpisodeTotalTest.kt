package com.hongguo.watch.data

import org.junit.Assert.assertEquals
import org.junit.Test

class FavoriteEpisodeTotalTest {
    @Test
    fun offlineSelectionIsNeverUsedAsTheWholeSeries() {
        assertEquals(0, ContentRepository.episodeTotal(0, 1, offlineOnly = true))
        assertEquals(0, ContentRepository.episodeTotal(-1, 12, offlineOnly = true))
        assertEquals(36, ContentRepository.episodeTotal(36, 3, offlineOnly = true))
        assertEquals(36, ContentRepository.episodeTotal(36, 3, offlineOnly = false))
        assertEquals(36, ContentRepository.episodeTotal(0, 36, offlineOnly = false))
    }

    @Test
    fun prefersLargerOfSeriesCountAndListSize() {
        assertEquals(80, ContentRepository.episodeTotal(80, 12))
        assertEquals(80, ContentRepository.episodeTotal(0, 80))
        assertEquals(80, ContentRepository.episodeTotal(80, 80))
    }

    @Test
    fun neverTreatsMissingAsNegative() {
        assertEquals(0, ContentRepository.episodeTotal(0, 0))
        assertEquals(0, ContentRepository.episodeTotal(-1, -5))
    }

    @Test
    fun historyProgressIndexMustNotMasqueradeAsTotal() {
        // 看到第 3 集 ≠ 全 3 集；调用方应传详情总集数，而不是 episodeNumber
        val watchedEpisodeNumber = 3
        val realTotal = 86
        assertEquals(86, ContentRepository.episodeTotal(realTotal, realTotal))
        assertEquals(
            "progress index alone is not a total",
            false,
            watchedEpisodeNumber == ContentRepository.episodeTotal(realTotal, realTotal),
        )
    }
}
