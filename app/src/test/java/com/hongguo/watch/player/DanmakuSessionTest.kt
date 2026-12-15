package com.hongguo.watch.player

import com.hongguo.watch.upstream.DanmakuItem
import com.hongguo.watch.upstream.DanmakuWindow
import com.hongguo.watch.upstream.TimedCommentWindows
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DanmakuSessionTest {
    private suspend fun awaitFetch() {
        val pending = currentCoroutineContext()[Job]!!.children.toList()
        withTimeout(3_000) { pending.forEach { it.join() } }
    }

    @Test
    fun rewindRefetchesEvictedContentAndKeepsItInTheCache() = runBlocking {
        val starts = mutableListOf<Long>()
        val session = DanmakuSession(this) { series, episode, start, _, _ ->
            starts.add(start)
            val items = List(90) { i -> DanmakuItem("$start-$i", "row$i", start + 3_000 + i * 200) }
            DanmakuWindow(series, episode, start, start + 30_000, items, "", false)
        }
        session.setEnabled(true)
        // Seven 90-item windows evict both of the first two complete windows.
        session.bindEpisode("1", "2", 210_000)
        for (n in 0..6) {
            session.tick(n * 30_000L + 2_000)
            awaitFetch()
            assertTrue(session.currentItems().size <= 480)
        }
        assertEquals(7, starts.size)
        assertTrue(session.currentItems().none { it.timeMs < 60_000 })
        session.tick(0)
        awaitFetch()
        assertEquals(0L, starts.last())
        assertEquals(3_000L, session.currentItems().first().timeMs)
        session.tick(2_000, speed = 3f)
        awaitFetch()
        assertEquals(30_000L, starts.last())
        assertEquals(listOf(0L, 30_000L), starts.takeLast(2))
        session.tick(2_000, speed = 3f)
        awaitFetch()
        assertEquals(9, starts.size)
        assertTrue(session.currentItems().any { it.timeMs < 15_000 })
        assertTrue(session.currentItems().size <= 480)
    }

    @Test
    fun seekDoesNotWaitForBusyFetchOrPublishItsStaleResult() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<Unit>()
        val ready = CompletableDeferred<String>()
        val session = DanmakuSession(this) { series, episode, start, _, _ ->
            if (start == 0L) {
                started.complete(Unit)
                try { awaitCancellation() } finally { cancelled.complete(Unit) }
            }
            DanmakuWindow(series, episode, start, start + 30_000L,
                listOf(DanmakuItem("$start", "current", start)), "", false)
        }
        session.setOnItemsChanged { it.firstOrNull()?.let { item -> ready.complete(item.id) } }
        session.setEnabled(true)
        session.bindEpisode("1", "2", 180_000)
        session.tick(0)
        withTimeout(2_000) { started.await() }
        session.tick(105_000)
        withTimeout(2_000) {
            cancelled.await()
            assertEquals("90000", ready.await())
        }
        assertEquals(1, session.currentItems().size)
    }

    @Test
    fun failedWindowBackoffDoesNotApplyToASeekElsewhere() = runBlocking {
        var count = 0
        val session = DanmakuSession(this) { series, episode, start, _, _ ->
            count++
            if (start == 0L) throw java.io.IOException("simulated timeout")
            DanmakuWindow(series, episode, start, start+30_000,
                listOf(DanmakuItem("2", "current", start)), "", false)
        }
        session.setEnabled(true)
        session.bindEpisode("1", "2", 180_000)
        session.tick(0)
        awaitFetch()
        session.tick(0)
        awaitFetch()
        assertEquals(1, count)
        session.tick(90_000)
        awaitFetch()
        assertEquals("current", session.currentItems().single().text)
    }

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
