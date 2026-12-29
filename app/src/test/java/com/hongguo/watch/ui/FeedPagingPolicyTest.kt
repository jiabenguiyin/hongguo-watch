package com.hongguo.watch.ui

import com.hongguo.watch.data.model.CatalogPage
import com.hongguo.watch.data.model.Series
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FeedPagingPolicyTest {
    @Test fun slowFollowupCannotHoldAlreadyReceivedRowsOrLoseTheirCursor() = runBlocking {
        val first = CatalogPage(listOf(Series("a", "甲")), 1, hasMore = true, nextOffset = 1)
        val second = CatalogPage(listOf(Series("b", "乙")), 2, hasMore = true, nextOffset = 2, sessionId = "s2")
        var cancelled = false
        val result = withTimeout(2000) {
            FeedPagingPolicy.accumulateForFirstPaint(first, extraBudgetMs = 120L) {
                if (it.page == 1) second else try {
                    kotlinx.coroutines.awaitCancellation()
                } finally {
                    cancelled = true
                }
            }
        }
        assertTrue(cancelled)
        assertEquals(listOf("a","b"), result.items.map { it.id })
        assertEquals("s2", result.sessionId)
        assertEquals(2, result.nextOffset)
        assertTrue(result.hasMore)
    }

    @Test fun cancellingTabNeverPublishesAnIncompletePage() = runBlocking {
        val first = CatalogPage(listOf(Series("a","甲")), 1, hasMore = true)
        val result = runCatching {
            FeedPagingPolicy.accumulateForFirstPaint(first) { throw kotlinx.coroutines.CancellationException("leave tab") }
        }
        assertTrue(result.exceptionOrNull() is kotlinx.coroutines.CancellationException)
    }

    @Test
    fun slowNextPageDoesNotBlockShowingTheFirstOrStartADuplicateRequest() = runBlocking {
        val first = CatalogPage(listOf(Series("1", "one")), page = 1, hasMore = true, nextOffset = 4, sessionId = "session")
        val next = CatalogPage(listOf(Series("2", "two")), page = 2, nextOffset = 9)
        val requested = CompletableDeferred<CatalogPage>()
        val deliverNext = CompletableDeferred<CatalogPage>()
        val shownFirst = CompletableDeferred<CatalogPage>()
        val displayed = mutableListOf<Pair<CatalogPage, Boolean>>()
        var requests = 0

        withTimeout(3_000) {
            val load = launch {
                assertFalse(FeedPagingPolicy.showRecommendationStart(first, waitMs = 200, fetchNext = {
                    requests++
                    requested.complete(it)
                    deliverNext.await()
                }) { page, append ->
                    displayed += page to append
                    if (!append) shownFirst.complete(page)
                })
            }
            // 首屏必须先于下一页请求完成
            assertEquals(first, shownFirst.await())
            assertEquals(listOf(first to false), displayed)
            assertEquals(first, requested.await())
            deliverNext.complete(next)
            load.join()
        }
        assertEquals(1, requests)
        assertEquals(listOf(first to false, next to true), displayed)
    }

    @Test
    fun zeroWaitPaintsFirstImmediatelyWithoutFetchingNext() = runBlocking {
        val first = CatalogPage(
            items = listOf(Series("1", "one")),
            page = 1,
            hasMore = true,
            nextOffset = 4,
            sessionId = "session",
        )
        val displayed = mutableListOf<Pair<CatalogPage, Boolean>>()
        var requests = 0
        val hasMore = FeedPagingPolicy.showRecommendationStart(
            first,
            waitMs = 0,
            fetchNext = {
                requests++
                error("must not fetch when waitMs=0")
            },
        ) { page, append ->
            displayed += page to append
        }
        assertTrue(hasMore)
        assertEquals(0, requests)
        assertEquals(listOf(first to false), displayed)
    }

    @Test
    fun initialBatchKeepsOrderAndLatestCursorWithoutDuplicates() {
        val first = CatalogPage(
            items = listOf(Series("1", "one"), Series("2", "two")),
            page = 1, hasMore = true, nextOffset = 2, sessionId = "session",
        )
        val second = CatalogPage(
            items = listOf(Series("2", "two"), Series("3", "three")),
            page = 2, hasMore = true, nextOffset = 4,
        )
        val combined = FeedPagingPolicy.mergeInitialPage(first, second)
        assertEquals(listOf("1", "2", "3"), combined.items.map { it.id })
        assertEquals(2, combined.page)
        assertEquals(4, combined.nextOffset)
        assertEquals("session", combined.sessionId)
    }

    @Test
    fun prefetchTriggersBeforeEnd() {
        assertTrue(FeedPagingPolicy.shouldPrefetch(lastVisiblePosition = 10, itemCount = 16))
        assertTrue(FeedPagingPolicy.shouldPrefetch(lastVisiblePosition = 15, itemCount = 16))
        assertFalse(FeedPagingPolicy.shouldPrefetch(lastVisiblePosition = 4, itemCount = 16))
        assertFalse(FeedPagingPolicy.shouldPrefetch(lastVisiblePosition = -1, itemCount = 16))
    }

    @Test
    fun initialFillStopsAtTargetOrCap() {
        assertTrue(
            FeedPagingPolicy.shouldContinueInitialFill(
                currentItems = 6,
                hasMore = true,
                pagesFetched = 1,
            ),
        )
        assertFalse(
            FeedPagingPolicy.shouldContinueInitialFill(
                currentItems = FeedPagingPolicy.INITIAL_FILL_TARGET,
                hasMore = true,
                pagesFetched = 2,
            ),
        )
        assertFalse(
            FeedPagingPolicy.shouldContinueInitialFill(
                currentItems = 10,
                hasMore = true,
                pagesFetched = FeedPagingPolicy.INITIAL_FILL_MAX_PAGES,
            ),
        )
        assertFalse(
            FeedPagingPolicy.shouldContinueInitialFill(
                currentItems = 3,
                hasMore = false,
                pagesFetched = 1,
            ),
        )
    }

    @Test
    fun accumulateForFirstPaintMergesPagesWithoutUiCallbacks() = runBlocking {
        val first = CatalogPage(
            items = listOf(Series("1", "a"), Series("2", "b"), Series("3", "c")),
            page = 1,
            hasMore = true,
            nextOffset = 3,
            sessionId = "s",
        )
        val second = CatalogPage(
            items = listOf(Series("4", "d"), Series("5", "e"), Series("6", "f")),
            page = 2,
            hasMore = true,
            nextOffset = 6,
            sessionId = "s",
        )
        val third = CatalogPage(
            items = listOf(Series("7", "g"), Series("8", "h"), Series("9", "i"), Series("10", "j"), Series("11", "k"), Series("12", "l")),
            page = 3,
            hasMore = true,
            nextOffset = 12,
            sessionId = "s",
        )
        val queue = ArrayDeque(listOf(second, third))
        var fetches = 0
        val merged = FeedPagingPolicy.accumulateForFirstPaint(
            first,
            targetItems = FeedPagingPolicy.FIRST_SCREEN_TARGET,
        ) { previous ->
            fetches++
            assertEquals(if (fetches == 1) 3 else 6, previous.nextOffset)
            queue.removeFirst()
        }
        assertEquals(2, fetches)
        assertEquals((1..12).map { it.toString() }, merged.items.map { it.id })
        assertEquals(12, merged.nextOffset)
        assertTrue(merged.hasMore)
    }

    @Test
    fun accumulateStopsWhenFirstPageAlreadyFillsScreen() = runBlocking {
        val first = CatalogPage(
            items = (1..12).map { Series(it.toString(), "t$it") },
            page = 1,
            hasMore = true,
            nextOffset = 12,
        )
        var fetches = 0
        val merged = FeedPagingPolicy.accumulateForFirstPaint(first) {
            fetches++
            error("must not fetch when first page already fills screen")
        }
        assertEquals(0, fetches)
        assertEquals(12, merged.items.size)
    }
}
