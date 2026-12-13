package com.hongguo.watch.player

import com.hongguo.watch.upstream.DanmakuItem
import com.hongguo.watch.upstream.DanmakuWindow
import com.hongguo.watch.upstream.TimedCommentWindows
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DanmakuSessionTest {
    @Test
    fun cancelledFetchDoesNotThrottleTheNextEpisode() = runBlocking {
        val requested = CompletableDeferred<Unit>()
        val loaded = CompletableDeferred<String>()
        val session = DanmakuSession(this) { series, episode, start, _, _ ->
            if (episode == "old") {
                requested.complete(Unit)
                awaitCancellation()
            }
            DanmakuWindow(series, episode, start, start + 30_000,
                listOf(DanmakuItem(episode, "新一集", start)), "", false)
        }
        session.setOnItemsChanged { items -> items.firstOrNull()?.let { loaded.complete(it.id) } }
        session.setEnabled(true)
        session.bindEpisode("show", "old", 90_000)
        session.tick(0)
        withTimeout(2_000) { requested.await() }
        session.bindEpisode("show", "new", 90_000)
        yield()
        session.tick(0)
        assertEquals("new", withTimeout(2_000) { loaded.await() })
    }

    @Test
    fun resumeFetchesCurrentWindowFirstAndHonorsIrregularBoundaries() {
        assertEquals(60_000L, TimedCommentWindows.next(emptyList(), 62_000, 100_000))
        val loaded = listOf(DanmakuWindow("1", "2", 60_000, 88_000, emptyList(), "", false))
        assertEquals(null, TimedCommentWindows.next(loaded, 62_000, 100_000))
        assertEquals(88_000L, TimedCommentWindows.next(loaded, 65_000, 100_000))
        assertEquals(null, TimedCommentWindows.next(loaded, 100_000, 100_000))
    }

    @Test
    fun bindEpisodeDurationUpdatePreservesLoadedWindowsAndItems() = runBlocking {
        var fetchCount = 0
        val session = DanmakuSession(this) { series, episode, start, _, _ ->
            fetchCount++
            DanmakuWindow(
                seriesId = series,
                episodeId = episode,
                startMs = start,
                nextMs = start + 30_000L,
                items = listOf(DanmakuItem("d1", "开头弹幕", 1_500L)),
                nextCursor = "",
                hasMore = false,
            )
        }
        session.setEnabled(true)
        session.bindEpisode("100001", "200001", 90_000L)
        session.tick(0L)
        // 等待 IO 协程完成
        repeat(30) {
            if (session.currentItems().isNotEmpty()) return@repeat
            delay(20L)
        }
        assertEquals(1, fetchCount)
        assertEquals(1, session.currentItems().size)

        // 播放器解析出真实片长后再次 bindEpisode：不应清空已拉到的首窗，也不应重拉
        session.bindEpisode("100001", "200001", 62_450L)
        session.tick(2_000L)
        delay(40L)
        assertEquals(1, fetchCount)
        assertEquals(1, session.currentItems().size)

        // 切换到新集时必须清空旧弹幕
        session.bindEpisode("100001", "200002", 65_000L)
        assertTrue(session.currentItems().isEmpty())
        session.clear()
    }

    @Test
    fun timedCommentWindowsPrefetchesEarlyBeforeBoundary() {
        val firstWindow = listOf(
            DanmakuWindow("1", "2", 0L, 30_000L, emptyList(), "", false),
        )
        // 播放到 6s 时距离 30s 还有 24s（小于 25s 预取余量），应提前拉取 30s 窗
        assertEquals(30_000L, TimedCommentWindows.next(firstWindow, position = 6_000L, duration = 90_000L))
        // 播放到 2s 时距离 30s 还有 28s，暂不需要预取下一窗
        assertEquals(null, TimedCommentWindows.next(firstWindow, position = 2_000L, duration = 90_000L))
        assertEquals(30_000L, TimedCommentWindows.next(firstWindow, 2_000, 90_000, speed = 2f))
        val twoWindows = firstWindow + DanmakuWindow("1", "2", 30_000, 60_000, emptyList(), "", false)
        assertEquals(null, TimedCommentWindows.next(twoWindows, 0, 90_000, speed = 3f))
    }
}
