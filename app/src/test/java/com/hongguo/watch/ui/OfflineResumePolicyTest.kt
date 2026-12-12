package com.hongguo.watch.ui

import com.hongguo.watch.data.cache.VideoCacheEntry
import com.hongguo.watch.data.db.WatchHistoryEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OfflineResumePolicyTest {
    private fun entry(num: Int): VideoCacheEntry = VideoCacheEntry(
        seriesId = "s1",
        episodeId = "ep_$num",
        seriesTitle = "测试剧",
        episodeNumber = num,
        quality = "480p",
        codec = "avc",
        fileName = "s1_ep_$num.mp4",
        sizeBytes = 10_000_000L,
        lastAccessMs = 1000L + num,
        ready = true,
    )

    private fun history(num: Int, posMs: Long, durMs: Long = 100_000L): WatchHistoryEntity =
        WatchHistoryEntity(
            seriesId = "s1",
            seriesTitle = "测试剧",
            cover = "",
            episodeId = "ep_$num",
            episodeNumber = num,
            positionMs = posMs,
            durationMs = durMs,
            updatedAt = 2000L,
            source = "APP",
        )

    @Test
    fun resumesExactCachedEpisodeWithPositionAndPercent() {
        val episodes = listOf(entry(1), entry(2), entry(3))
        val target = OfflineResumePolicy.resolveResumeTarget(
            episodes = episodes,
            history = history(num = 2, posMs = 42_000L, durMs = 100_000L),
            resumePositionMs = 42_000L,
        )!!
        assertEquals(2, target.entry.episodeNumber)
        assertEquals(42_000L, target.startPositionMs)
        assertTrue(target.fromHistory)
        assertEquals(42, target.progressPercent)
    }

    @Test
    fun advancesToNextCachedEpisodeWhenCurrentFinished() {
        val episodes = listOf(entry(1), entry(2), entry(4))
        val target = OfflineResumePolicy.resolveResumeTarget(
            episodes = episodes,
            history = history(num = 2, posMs = 97_000L, durMs = 100_000L),
            resumePositionMs = 0L,
        )!!
        assertEquals(4, target.entry.episodeNumber)
        assertEquals(0L, target.startPositionMs)
        assertTrue(target.fromHistory)
        assertNull(target.progressPercent)
    }

    @Test
    fun fallsBackToNearestUpcomingCachedEpisodeWhenWatchedOneNotCached() {
        val episodes = listOf(entry(5), entry(6), entry(7))
        val target = OfflineResumePolicy.resolveResumeTarget(
            episodes = episodes,
            history = history(num = 3, posMs = 30_000L),
            resumePositionMs = 30_000L,
        )!!
        assertEquals(5, target.entry.episodeNumber)
        assertEquals(0L, target.startPositionMs)
        assertFalse(target.fromHistory)
    }

    @Test
    fun episodeStartPositionMatchesOnlyUnfinishedSameEpisode() {
        val h = history(num = 2, posMs = 35_000L, durMs = 100_000L)
        assertEquals(35_000L, OfflineResumePolicy.episodeStartPositionMs(entry(2), h, 35_000L))
        assertEquals(0L, OfflineResumePolicy.episodeStartPositionMs(entry(3), h, 35_000L))
        assertEquals(0L, OfflineResumePolicy.episodeStartPositionMs(entry(2), null, 35_000L))
    }
}
