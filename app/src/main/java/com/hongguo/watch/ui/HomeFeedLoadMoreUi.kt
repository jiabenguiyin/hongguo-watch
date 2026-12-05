package com.hongguo.watch.ui

/**
 * 首页触底续页页脚状态：禁止静默结束（失败清 hasMore / 藏 footer）。
 */
object HomeFeedLoadMoreUi {
    /** 仍在请求但过久：提示「加载缓慢」 */
    const val SLOW_HINT_MS: Long = 4_000L

    enum class State {
        HIDDEN,
        LOADING,
        SLOW,
        FAILED,
    }

    fun afterDurationMs(elapsedMs: Long, stillLoading: Boolean): State = when {
        !stillLoading -> State.HIDDEN
        elapsedMs >= SLOW_HINT_MS -> State.SLOW
        else -> State.LOADING
    }

    /** 自动触底预取：失败待点重试时禁止再扫。 */
    fun allowAutoPrefetch(state: State, hasMore: Boolean, loading: Boolean): Boolean =
        hasMore && !loading && state != State.FAILED
}
