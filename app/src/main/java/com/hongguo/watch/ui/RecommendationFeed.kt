// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.ui

import com.hongguo.watch.data.model.CatalogPage
import com.hongguo.watch.data.model.Series
import com.hongguo.watch.data.ViewingInterests
import java.net.SocketTimeoutException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The server cursor belongs to recommendation results alone. Discovery cards and retained
 * rows may fill gaps on screen but must never advance that cursor or enter its disk snapshot.
 * Once the user starts scrolling, subsequent items are added below the visible sections.
 */
internal data class RecommendationFeed(
    val page: CatalogPage? = null,
    val lead: List<Series> = emptyList(),
    val picks: List<Series> = emptyList(),
    val tail: List<Series> = emptyList(),
    val bannerCount: Int = 0,
) {
    val size: Int get() = lead.size + picks.size + tail.size
    val canContinue: Boolean get() =
        page != null && page.hasMore && page.page in 1 until MAX_PAGES && page.nextOffset in 1..1_000_000

    private fun newItems(rows: List<Series>): List<Series> {
        val seen = HashSet<String>(size)
        lead.forEach { seen += it.id }
        picks.forEach { seen += it.id }
        tail.forEach { seen += it.id }
        return rows.filter { seen.add(it.id) }
    }

    fun supplement(pool: List<Series>): RecommendationFeed {
        if (size >= USEFUL_PAGE || pool.isEmpty() || picks.isNotEmpty() || tail.isNotEmpty()) return this
        val extra = newItems(pool).take(PICK_COUNT)
        return if (extra.isEmpty()) this else copy(picks = extra)
    }

    /** Keep the existing banner stable. A page can advance even if it repeats every title. */
    fun append(next: CatalogPage, interests: ViewingInterests = ViewingInterests()): RecommendationFeed {
        val cursor = checkNotNull(page)
        val merged = FeedPagingPolicy.mergeInitialPage(cursor, next).copy(
            hasMore = next.hasMore && next.page > cursor.page && next.nextOffset > cursor.nextOffset,
        )
        return addBelow(merged, interests.order(next.items))
    }

    private fun addBelow(cursor: CatalogPage, items: List<Series>): RecommendationFeed {
        val additions = newItems(items)
        return if (picks.isEmpty()) copy(page = cursor, lead = lead + additions)
        else copy(page = cursor, tail = tail + additions)
    }

    /** Use the first response immediately, without waiting for page 2. */
    fun replace(
        first: CatalogPage,
        pool: List<Series>,
        keepPosition: Boolean,
        interests: ViewingInterests = ViewingInterests(),
    ): RecommendationFeed {
        val fresh = first.copy(items = first.items.distinctBy { it.id })
        if (fresh.items.isEmpty()) return this
        if (keepPosition && size > 0) return addBelow(fresh, interests.order(fresh.items))
        val top = if (fresh.items.size < USEFUL_PAGE && page != null) {
            (fresh.items + page.items).distinctBy { it.id }.take(FeedPagingPolicy.FIRST_SCREEN_TARGET)
        } else fresh.items
        // On a three-column screen a carousel must leave enough titles for the first row.
        val hasPicks = top.size <= HomeNavPolicy.BANNER_PAGE_COUNT && pool.any { row -> top.none { it.id == row.id } }
        val bannerSize = if (hasPicks) top.size else (top.size - 3).coerceIn(1, HomeNavPolicy.BANNER_PAGE_COUNT)
        return RecommendationFeed(page = fresh, lead = interests.order(top), bannerCount = bannerSize)
            .supplement(interests.order(pool))
    }

    fun ordered(interests: ViewingInterests, pool: List<Series>): RecommendationFeed {
        val positions = page?.items.orEmpty().mapIndexed { index, item -> item.id to index }.toMap()
        fun original(rows: List<Series>) = rows.sortedBy { positions[it.id] ?: Int.MAX_VALUE }
        val used = (lead + tail).mapTo(hashSetOf()) { it.id }
        val candidates = if (picks.isEmpty()) emptyList() else (pool + picks)
            .filter { it.id !in used }.distinctBy { it.id }
        return copy(
            lead = interests.order(original(lead)),
            picks = interests.order(candidates).take(PICK_COUNT),
            tail = interests.order(original(tail)),
        )
    }

    companion object {
        const val USEFUL_PAGE = 6
        const val PICK_COUNT = 12
        const val MAX_PAGES = 50
        const val MAX_AUTOMATIC_PAGES = 2
        const val SLOW_FIRST_MS = 3_000L
        const val FIRST_TIMEOUT_MS = 8_000L
        const val MORE_TIMEOUT_MS = 8_000L

        /** Await independently from the worker so a blocked transport cannot hold the UI
         * coroutine past the deadline. Cancellation still propagates to its network call. */
        suspend fun <T : Any> fetchWithin(
            owner: CoroutineScope,
            timeoutMs: Long,
            fetch: suspend () -> T,
        ): T {
            val request = owner.async { fetch() }
            return try {
                withTimeoutOrNull(timeoutMs) { request.await() }
                    ?: throw SocketTimeoutException("推荐加载超时")
            } finally {
                request.cancel()
            }
        }
    }
}
