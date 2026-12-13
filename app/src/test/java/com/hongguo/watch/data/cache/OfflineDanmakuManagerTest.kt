package com.hongguo.watch.data.cache

import com.hongguo.watch.upstream.DanmakuItem
import com.hongguo.watch.upstream.DanmakuWindow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException

class OfflineDanmakuManagerTest {
    @get:Rule
    val tmp: TemporaryFolder = TemporaryFolder()

    @Test
    fun downloadEpisodePaginatesAcrossWindowsAndDeduplicates() = runBlocking {
        val store = DanmakuCacheStore(tmp.newFolder("danmaku_dl"))
        val requestedStarts = mutableListOf<Long>()
        val manager = OfflineDanmakuManager(
            store = store,
            fetchWindow = { seriesId, episodeId, startMs, durationMs ->
                requestedStarts += startMs
                when (startMs) {
                    0L -> DanmakuWindow(
                        seriesId = seriesId,
                        episodeId = episodeId,
                        startMs = 0L,
                        nextMs = 30_000L,
                        items = listOf(
                            DanmakuItem("1", "开场", 1_000L),
                            DanmakuItem("2", "中段", 25_000L),
                        ),
                        nextCursor = "",
                        hasMore = false,
                    )
                    else -> DanmakuWindow(
                        seriesId = seriesId,
                        episodeId = episodeId,
                        startMs = startMs,
                        nextMs = durationMs,
                        items = listOf(
                            DanmakuItem("2", "中段重复", 25_000L),
                            DanmakuItem("3", "高潮", 45_000L),
                        ),
                        nextCursor = "",
                        hasMore = false,
                    )
                }
            },
            durationHintProvider = { _, _ -> 60_000L },
        )

        val record = manager.downloadEpisode("1001", "2001")
        assertEquals(listOf(0L, 30_000L), requestedStarts)
        assertEquals(listOf("1", "2", "3"), record.items.map { it.id })
        assertEquals(3, store.read("1001", "2001")?.items?.size)
    }

    @Test
    fun refreshFailureOnSecondWindowKeepsPreviousCache() = runBlocking {
        val dir = tmp.newFolder("danmaku_interrupted")
        val store = DanmakuCacheStore(dir)
        val old = store.write("1001", "2001", listOf(DanmakuItem("old", "原弹幕", 40_000L)), 1L)
        val manager = OfflineDanmakuManager(
            store = store,
            fetchWindow = { seriesId, episodeId, startMs, _ ->
                if (startMs > 0) throw IOException("connection lost")
                DanmakuWindow(
                    seriesId = seriesId,
                    episodeId = episodeId,
                    startMs = 0L,
                    nextMs = 30_000L,
                    items = listOf(DanmakuItem("new", "第一段", 1_000L)),
                    nextCursor = "",
                    hasMore = false,
                )
            },
            durationHintProvider = { _, _ -> 60_000L },
        )

        val result = manager.refreshBatch(listOf("1001" to "2001"))
        assertEquals(DanmakuRefreshResult(total = 1, succeeded = 0, failed = 1, totalItems = 0), result)
        assertEquals(old.toMeta(), store.readMeta("1001", "2001"))
        assertEquals(old, DanmakuCacheStore(dir).read("1001", "2001"))
    }

    @Test
    fun refreshBatchClearsUpstreamCacheAndReportsProgress() = runBlocking {
        val store = DanmakuCacheStore(tmp.newFolder("danmaku_refresh"))
        store.write("1001", "2001", listOf(DanmakuItem("old", "旧弹幕", 1_000L)), updatedAtMs = 1L)
        var cleared = 0
        val manager = OfflineDanmakuManager(
            store = store,
            fetchWindow = { seriesId, episodeId, startMs, durationMs ->
                if (episodeId == "2002") throw IllegalStateException("network error")
                DanmakuWindow(
                    seriesId = seriesId,
                    episodeId = episodeId,
                    startMs = startMs,
                    nextMs = durationMs,
                    items = listOf(DanmakuItem("new", "最新弹幕", 2_000L)),
                    nextCursor = "",
                    hasMore = false,
                )
            },
            clearUpstreamCache = { cleared++ },
            durationHintProvider = { _, _ -> 30_000L },
        )

        val progressEvents = mutableListOf<Triple<Int, Int, Int>>()
        val result = manager.refreshBatch(
            targets = listOf("1001" to "2001", "1001" to "2002"),
            onProgress = { done, total, ok -> progressEvents += Triple(done, total, ok) },
        )
        assertEquals(1, cleared)
        assertEquals(2, result.total)
        assertEquals(1, result.succeeded)
        assertEquals(1, result.failed)
        assertEquals(1, result.totalItems)
        assertEquals(listOf(Triple(1, 2, 1), Triple(2, 2, 1)), progressEvents)
        val refreshed = store.read("1001", "2001")
        assertEquals(listOf("最新弹幕"), refreshed?.items?.map { it.text })
        assertTrue((refreshed?.updatedAtMs ?: 0L) > 1L)
    }
}
