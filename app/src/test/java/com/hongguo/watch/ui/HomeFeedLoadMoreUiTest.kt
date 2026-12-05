package com.hongguo.watch.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HomeFeedLoadMoreUiTest {
    @Test
    fun slowHintAfterTimeoutWhileLoading() {
        assertEquals(
            HomeFeedLoadMoreUi.State.LOADING,
            HomeFeedLoadMoreUi.afterDurationMs(1_000L, stillLoading = true),
        )
        assertEquals(
            HomeFeedLoadMoreUi.State.SLOW,
            HomeFeedLoadMoreUi.afterDurationMs(HomeFeedLoadMoreUi.SLOW_HINT_MS, stillLoading = true),
        )
        assertEquals(
            HomeFeedLoadMoreUi.State.HIDDEN,
            HomeFeedLoadMoreUi.afterDurationMs(10_000L, stillLoading = false),
        )
    }

    @Test
    fun hardTimeoutAfterSlowHint() {
        assertTrue(HomeFeedLoadMoreUi.HARD_TIMEOUT_MS > HomeFeedLoadMoreUi.SLOW_HINT_MS)
    }

    @Test
    fun failedBlocksAutoPrefetchUntilRetry() {
        assertFalse(
            HomeFeedLoadMoreUi.allowAutoPrefetch(
                state = HomeFeedLoadMoreUi.State.FAILED,
                hasMore = true,
                loading = false,
            ),
        )
        assertTrue(
            HomeFeedLoadMoreUi.allowAutoPrefetch(
                state = HomeFeedLoadMoreUi.State.HIDDEN,
                hasMore = true,
                loading = false,
            ),
        )
        assertFalse(
            HomeFeedLoadMoreUi.allowAutoPrefetch(
                state = HomeFeedLoadMoreUi.State.HIDDEN,
                hasMore = true,
                loading = true,
            ),
        )
    }
}
