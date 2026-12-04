package com.hongguo.watch.ui

import com.hongguo.watch.data.model.CatalogPage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withTimeoutOrNull

/**
 * 手表首页推荐/榜单分页策略：服务端常一次只给几条，
 * 用首屏连拉 + 提前预取让小屏尽快可滑，又不过度囤页。
 *
 * 入口层（[MainActivity.loadSelectedCategory]）推荐与榜单已统一为：
 * `applyFeedPage(first)` 立刻出画 + `fillFeedUntilScrollable` 续拉。
 * 下方 [showRecommendationStart] 仅保留给单测 / 可选短等下一页路径，勿再把首屏卡在转圈后。
 */
object FeedPagingPolicy {
    const val INITIAL_BATCH_TARGET = 8

    fun mergeInitialPage(previous: CatalogPage, next: CatalogPage): CatalogPage =
        next.copy(
            items = (previous.items + next.items).distinctBy { it.id },
            nextOffset = next.nextOffset.coerceAtLeast(previous.nextOffset),
            sessionId = next.sessionId.ifBlank { previous.sessionId },
        )

    /**
     * 立刻展示 [first]，再在后台拉下一页并 append。
     * [waitMs] 仅限制「第一屏已画出之后」等多久等下一页；默认 0=不等待。
     * 生产路径已改为与榜单相同的 apply+fill；本方法供单测覆盖超时/迟到 append。
     */
    internal suspend fun showRecommendationStart(
        first: CatalogPage,
        waitMs: Long = 0L,
        fetchNext: suspend (CatalogPage) -> CatalogPage,
        show: (page: CatalogPage, append: Boolean) -> Unit,
    ): Boolean = supervisorScope {
        // 先画第一页，再决定是否短等下一页；禁止把首屏卡在转圈后面。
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

    /** 首屏自动连拉目标条数（不含 Header）。 */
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
