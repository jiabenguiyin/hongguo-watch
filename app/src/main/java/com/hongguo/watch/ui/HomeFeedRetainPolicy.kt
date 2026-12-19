package com.hongguo.watch.ui

import com.hongguo.watch.data.model.HomeCategory

/**
 * 首页推荐/榜单/题材：切走再回来应保留列表与滚动，禁止整页清空重刷。
 * 对标手表端常见做法：内存保留实例态，返回时 restore；仅下拉/强制刷新才 blank。
 */
object HomeFeedRetainPolicy {
    fun memoryKey(nav: HomeNav, categoryId: String): String? {
        val id = categoryId.trim()
        return when (nav) {
            HomeNav.RECOMMEND -> HomeCategory.ID_RECOMMEND
            HomeNav.RANK -> id.takeIf { it.startsWith("rank:") }
            HomeNav.CATEGORY -> id.takeIf {
                it.isNotEmpty() && it != HomeCategory.ID_RECOMMEND && !it.startsWith("rank:")
            }
            HomeNav.AUDIO, HomeNav.SEARCH -> null
        }
    }

    /** 有内存快照且非强制刷新 → 恢复，不 clear adapter。 */
    fun shouldRestore(forceReload: Boolean, hasSnapshot: Boolean): Boolean =
        !forceReload && hasSnapshot

    /** 从库/我的回首页：有快照则不必为了「防串台」而清空。 */
    fun shouldClearHomeAdapter(
        switchingToHome: Boolean,
        forceReload: Boolean,
        hasRetainedFeed: Boolean,
    ): Boolean = when {
        forceReload -> true
        switchingToHome && hasRetainedFeed -> false
        switchingToHome -> true
        else -> false
    }

    /**
     * 缓存/旧内容已上屏且用户已滚离顶部时：迟到的网络整块替换会跳顶「重刷」，应放弃 UI 替换。
     */
    fun shouldApplyLateNetworkReplace(
        hadVisibleContent: Boolean,
        scrolledAwayFromTop: Boolean,
    ): Boolean = !hadVisibleContent || !scrolledAwayFromTop

    /** 仅空列表→首屏，或用户主动下拉/强制刷新时才滚回顶部。 */
    fun shouldResetScrollOnReplace(
        hadVisibleContent: Boolean,
        forceScrollTop: Boolean,
    ): Boolean = forceScrollTop || !hadVisibleContent
}
