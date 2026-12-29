package com.hongguo.watch.ui

import com.hongguo.watch.data.InterestGroup
import com.hongguo.watch.data.ViewingInterests
import com.hongguo.watch.data.model.CatalogPage
import com.hongguo.watch.data.model.Series
import java.net.SocketTimeoutException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class RecommendationFeedTest {
    private fun row(i: Int) = Series("id$i", "剧 $i")
    private fun page(n: Int, vararg ids: Int) =
        CatalogPage(ids.map(::row), page = n, hasMore = true, nextOffset = n * 3, sessionId = "s$n")

    @Test fun singleHeroCanLoadTheNextPageWithoutAnyScrollEvent() {
        val first = RecommendationFeed().replace(page(1, 1), emptyList(), false)
        assertEquals(1, first.size)
        assertTrue(first.canContinue)
        val next = first.append(page(2, 1, 2, 3, 4, 5))
        assertEquals((1..5).map(::row), next.lead)
        assertEquals(1, next.bannerCount)
        assertEquals(5, next.size)
        assertEquals("s2", next.page?.sessionId)
        assertEquals(6, next.page?.nextOffset)
    }

    @Test fun discoveryIsSeparateAndLateNetworkAppendsBelowTheCurrentSelection() {
        val preview = RecommendationFeed().supplement((1..24).map(::row))
        assertEquals(12, preview.size)
        assertNull(preview.page)
        val updated = preview.replace(page(1, 1, 13, 14), emptyList(), keepPosition = true)
        assertEquals(preview.picks, updated.picks)
        assertEquals(listOf(row(13), row(14)), updated.tail)
        val next = updated.append(page(2, 13, 12, 15))
        assertEquals(15, next.size)
        assertEquals(listOf(1,13,14,12,15).map(::row), next.page?.items)
        assertEquals(6, next.page?.nextOffset)
        assertEquals(3, next.tail.size)
    }

    @Test fun mergedResultsNeverIncludeAFallbackIdTwice() {
        val pool = (1..30).map(::row)
        val initial = RecommendationFeed().replace(page(1, 2, 2, 3, 4), pool, false)
        assertEquals(3, initial.bannerCount)
        assertEquals(15, initial.size)
        val next = initial.append(page(2, 4, 5, 6, 30))
        assertEquals(16, next.size)
        assertEquals(listOf(row(30)), next.tail)
        assertEquals(6, next.page?.items?.size)
        assertSame(next, next.supplement(pool))
    }

    @Test fun emptyOrSmallerRefreshDoesNotBlankAnExistingScreen() {
        val previous = RecommendationFeed().replace(page(1, 1, 2, 3, 4, 5, 6), emptyList(), false)
        assertSame(previous, previous.replace(page(1), emptyList(), false))
        val updated = previous.replace(page(1,9), emptyList(), false)
        assertEquals(7, updated.size)
        assertEquals(listOf(row(9)), updated.page?.items)
        assertEquals(3, updated.page?.nextOffset)
    }

    @Test fun staleOrNonAdvancingCursorEndsAutomaticPaging() {
        val first = RecommendationFeed().replace(page(1, 1), emptyList(), false)
        assertFalse(first.append(page(2, 1).copy(nextOffset=3)).canContinue)
        assertFalse(first.append(page(1, 4).copy(nextOffset=9)).canContinue)
        assertFalse(first.append(page(2, 1).copy(nextOffset=Int.MAX_VALUE)).canContinue)
        assertFalse(first.append(page(50, 1)).canContinue)
        assertFalse(first.append(page(2, 1).copy(hasMore=false)).canContinue)
        assertFalse(HomeFeedLoadMoreUi.allowAutoPrefetch(HomeFeedLoadMoreUi.State.CONTINUE, true, false))
        assertFalse(HomeFeedLoadMoreUi.allowAutoPrefetch(HomeFeedLoadMoreUi.State.RETRY_HOME, true, false))
    }

    @Test fun theChoiceChangesTheHeroWithoutRewritingTheServerPage() {
        val raw = page(1, 1, 2).copy(items = listOf(row(1), Series("2","城南谜案")))
        val regular = RecommendationFeed().replace(raw, emptyList(), false)
        val pref = ViewingInterests(labels = mapOf("悬疑" to InterestGroup.THEME))
        val personal = regular.ordered(pref, emptyList())
        assertEquals("城南谜案", personal.lead.first().title)
        assertEquals(raw, personal.page)
        assertEquals(regular.lead, personal.ordered(ViewingInterests(), emptyList()).lead)
        assertEquals(personal.lead, RecommendationFeed().replace(raw, emptyList(), false, pref).lead)
    }

    @Test fun timeoutIsNotHeldByAnUncooperativeWorker() = runBlocking {
        val release = CountDownLatch(1)
        val owner = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val failure = withTimeout(2_000L) {
                runCatching {
                    RecommendationFeed.fetchWithin(owner, 150L) {
                        release.await(6L, TimeUnit.SECONDS)
                        "late"
                    }
                }.exceptionOrNull()
            }
            assertTrue(failure is SocketTimeoutException)
            assertEquals("retry", RecommendationFeed.fetchWithin(owner, 1_000L) { "retry" })
        } finally {
            release.countDown()
            owner.cancel()
        }
    }

    @Test fun changingTabsCancelsOnlyThePendingHomeWorker() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val ended = CompletableDeferred<Unit>()
        val owner = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            withTimeout(2000L) {
                val task = launch {
                    RecommendationFeed.fetchWithin<Unit>(owner, 5_000L) {
                        started.complete(Unit)
                        try { awaitCancellation() } finally { ended.complete(Unit) }
                    }
                }
                started.await()
                task.cancelAndJoin()
                ended.await()
                assertTrue(owner.isActive)
            }
        } finally { owner.cancel() }
    }
}
