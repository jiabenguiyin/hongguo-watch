package com.hongguo.watch.player

import com.hongguo.watch.upstream.DanmakuItem
import com.hongguo.watch.upstream.DanmakuWindow
import com.hongguo.watch.upstream.TimedCommentWindows
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DanmakuSessionTest {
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
    }
}
