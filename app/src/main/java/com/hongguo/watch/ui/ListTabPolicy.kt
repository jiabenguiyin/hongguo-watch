package com.hongguo.watch.ui

/**
 * 首页 / 库（收藏·历史）共用一个 RecyclerView adapter。
 * 切到底栏「库」时首页内容会被盖住，因此回首页默认要清；
 * 若已有 [HomeFeedRetainPolicy] 内存快照则不清，避免「重新刷了」。
 */
object ListTabPolicy {
    /** @deprecated 使用带 hasRetainedFeed 的重载；保留给旧调用兼容。 */
    fun shouldClearHomeAdapter(switchingToHome: Boolean, forceReload: Boolean): Boolean =
        shouldClearHomeAdapter(switchingToHome, forceReload, hasRetainedFeed = false)

    fun shouldClearHomeAdapter(
        switchingToHome: Boolean,
        forceReload: Boolean,
        hasRetainedFeed: Boolean,
    ): Boolean = HomeFeedRetainPolicy.shouldClearHomeAdapter(
        switchingToHome = switchingToHome,
        forceReload = forceReload,
        hasRetainedFeed = hasRetainedFeed,
    )
}
