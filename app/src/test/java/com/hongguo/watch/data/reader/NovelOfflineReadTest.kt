package com.hongguo.watch.data.reader

import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class NovelOfflineReadTest {
    private val cached = NovelDirectory(Novel("7100001", "测试"), (1..2084).map { NovelChapter("8100$it", "第 $it 章") })
    @Test fun offlineDoesNotStartNetworkAndExplicitHitsDoNotWait() = runBlocking {
        val id = cached.chapters[1023].id
        var calls = 0
        for (online in listOf(true, false)) {
            assertSame(cached, NovelReadPlan.directory(online, cached, id, true) { calls++; error("network") })
        }
        assertSame(cached, NovelReadPlan.directory(false, cached, "", false) { calls++; error("network") })
        assertTrue(runCatching { NovelReadPlan.directory(false, null, id, false) { calls++; cached } }
            .exceptionOrNull() is InvalidBook)
        assertEquals(0, calls)
    }

    @Test fun slowRefreshKeepsUsableCacheButDoesNotHideNewChapters() = runBlocking {
        val added = NovelChapter("91000001", "新章节")
        val fresh = cached.copy(chapters = cached.chapters + added)
        assertSame(cached, NovelReadPlan.directory(true, cached, null, false, 50) { awaitCancellation() })
        assertSame(fresh, NovelReadPlan.directory(true, cached, null, false) { fresh })
        assertSame(fresh, NovelReadPlan.directory(true, cached, added.id, true) { fresh })
        assertTrue(runCatching {
            NovelReadPlan.directory(true, cached, null, false) { throw CancellationException("back") }
        }.exceptionOrNull() is CancellationException)
    }

    @Test fun aReconnectedWatchCanReplaceAnOldDirectoryWithoutRestarting() {
        val newId = "98999888"
        assertSame(cached, NovelReadPlan.reusable(cached, newId, false))
        assertNull(NovelReadPlan.reusable(cached, newId, true))
        assertSame(cached, NovelReadPlan.reusable(cached, cached.chapters.last().id, true))
        assertSame(cached, NovelReadPlan.reusable(cached, "", true))
    }

    @Test fun sparseOfflineSelectionUsesOriginalPositions() {
        val expected = listOf(0, 49, 50, 871, 2083)
        val keys = expected.mapTo(hashSetOf()) { cached.chapters[it].id }
        assertEquals(expected, NovelReadPlan.savedIndexes(cached,keys))
        assertTrue(NovelReadPlan.savedIndexes(cached, emptySet()).isEmpty())
    }
}
