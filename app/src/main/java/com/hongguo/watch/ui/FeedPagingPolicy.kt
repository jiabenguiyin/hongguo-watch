package com.hongguo.watch.ui

import com.hongguo.watch.data.model.CatalogPage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withTimeoutOrNull

/**
 * 手表首页推荐/榜单分页策略：服务端常一次只给几条。
 *
 * 首屏必须整块出画（缓存占位 → 网络凑满后一次 submit），禁止逐页
 * `appendRows` 造成「几个几个出来」。
 */
object FeedPagingPolicy {
    const val INITIAL_BATCH_TARGET = 8

    /**
     * 首屏一次出画目标条数（三列约 2～3 行海报）。
     * 内存里连拉合并，达到后整块 submit。
     */
    const val FIRST_SCREEN_TARGET = 12

    /** 为首屏额外连拉的最多页数（不含已拿到的第一页）。 */
    const val FIRST_SCREEN_MAX_EXTRA_PAGES = 4
    // Extra pages are optional. A slow continuation must never hide usable first-page items.
    const val EXTRA_PAINT_BUDGET_MS = 900L

    fun mergeInitialPage(previous: CatalogPage, next: CatalogPage): CatalogPage =
        next.copy(
            items = (previous.items + next.items).distinctBy { it.id },
            nextOffset = next.nextOffset.coerceAtLeast(previous.nextOffset),
            sessionId = next.sessionId.ifBlank { previous.sessionId },
            hasMore = next.hasMore,
            page = next.page.coerceAtLeast(previous.page),
            rankPage = next.rankPage?.copy(catalog = previous.rankPage?.catalog ?: next.rankPage.catalog)
                ?: previous.rankPage,
        )

    /**
     * 在内存中把后续页合并进 [first]，直到够 [FIRST_SCREEN_TARGET] 或没有更多。
     * **不**回调 UI——调用方整块 submit。
     */
    suspend fun accumulateForFirstPaint(
        first: CatalogPage,
        targetItems: Int = FIRST_SCREEN_TARGET,
        maxExtraPages: Int = FIRST_SCREEN_MAX_EXTRA_PAGES,
        extraBudgetMs: Long = EXTRA_PAINT_BUDGET_MS,
        fetchNext: suspend (CatalogPage) -> CatalogPage,
    ): CatalogPage {
        var merged = first
        if (!first.hasMore || first.items.size >= targetItems || maxExtraPages <= 0) return first
        withTimeoutOrNull(extraBudgetMs) {
            var pages = 0
            while (merged.hasMore && merged.items.size < targetItems && pages < maxExtraPages) {
                pages++
                val previous = merged
                val next = try {
                    fetchNext(previous)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    break
                }
                if (next.nextOffset <= previous.nextOffset && next.items.isEmpty()) break
                merged = mergeInitialPage(previous, next)
                if (merged.items.size <= previous.items.size) break
            }
        }
        return merged
    }

    /**
     * 立刻展示 [first]，再在后台拉下一页并 append。
     * 生产首屏已改为 [accumulateForFirstPaint] 整块出画；本方法仅单测保留。
     */
    internal suspend fun showRecommendationStart(
        first: CatalogPage,
        waitMs: Long = 0L,
        fetchNext: suspend (CatalogPage) -> CatalogPage,
        show: (page: CatalogPage, append: Boolean) -> Unit,
    ): Boolean = supervisorScope {
        show(first, false)
        if (!first.hasMore || first.items.size >= INITIAL_BATCH_TARGET || waitMs <= 0L) {
            return@supervisorScope first.hasMore
        }
        val previous = first
        val request = async {
            try {
                fetchNext(previous)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
        }
        val received = withTimeoutOrNull(waitMs) { request.await() }
        if (received == null) {
            val late = request.await() ?: return@supervisorScope false
            show(late, true)
            return@supervisorScope late.hasMore && late.nextOffset > previous.nextOffset
        }
        if (received.nextOffset <= previous.nextOffset) {
            return@supervisorScope false
        }
        show(received, true)
        received.hasMore
    }

    /** 首屏自动连拉目标条数（不含 Header）；仅历史 fill 路径参考。 */
    const val INITIAL_FILL_TARGET = 24

    /** 首屏最多连拉页数，防止弱网卡死。 */
    const val INITIAL_FILL_MAX_PAGES = 8

    /**
     * 距列表末尾还剩多少项时触发续页。
     * 越大越早预取；手表可视约 3～5 行，8 可提前约 1～2 屏。
     */
    const val PREFETCH_REMAINING = 8

    fun shouldPrefetch(lastVisiblePosition: Int, itemCount: Int): Boolean {
        if (itemCount <= 0 || lastVisiblePosition < 0) return false
        return lastVisiblePosition >= itemCount - PREFETCH_REMAINING
    }

    fun shouldContinueInitialFill(currentItems: Int, hasMore: Boolean, pagesFetched: Int): Boolean {
        return hasMore && currentItems < INITIAL_FILL_TARGET && pagesFetched < INITIAL_FILL_MAX_PAGES
    }
}
