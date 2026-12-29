package com.hongguo.watch.ui

import com.hongguo.watch.R
import com.hongguo.watch.data.ChaseUpdatePolicy
import com.hongguo.watch.data.redfruit.SyncIssue
import com.hongguo.watch.upstream.EpisodeComment
import kotlin.math.roundToInt

/** 剧评 / 分集评论 UI 纯逻辑：计数紧凑格式、面板自适应高度、赞/踩乐观状态转移。 */
object CommentUiFormat {
    /** Stable reason codes survive release obfuscation. No IDs, request text, or account data. */
    internal enum class WriteFailure(val message: Int) {
        SESSION(R.string.comment_digg_session_expired),
        LIMITED(R.string.comment_digg_limited),
        NETWORK(R.string.error_network),
        SERVICE(R.string.comment_digg_failed),
    }

    internal fun writeFailure(error: Exception): WriteFailure {
        if (error is kotlinx.coroutines.TimeoutCancellationException) return WriteFailure.NETWORK
        if (error is kotlinx.coroutines.CancellationException) throw error
        return when (SyncIssue.classify(error)) {
            SyncIssue.SESSION -> WriteFailure.SESSION
            SyncIssue.RATE_LIMIT -> WriteFailure.LIMITED
            SyncIssue.TIMEOUT, SyncIssue.DNS, SyncIssue.CONNECTION -> WriteFailure.NETWORK
            else -> WriteFailure.SERVICE
        }
    }

    /** 评论/剧评赞数与总数紧凑展示：1 万以下原样，1 万及以上复用「1.2万」口径。 */
    fun formatCount(count: Long): String = when {
        count <= 0L -> ""
        count < 10_000L -> count.toString()
        else -> ChaseUpdatePolicy.formatCollectCount(count)
    }

    /**
     * 按当前窗口高度与横竖屏计算评论/剧评列表容器高度，避免手表横屏 220dp 顶出屏幕。
     */
    fun sheetListHeightPx(
        viewportHeightPx: Int,
        isLandscape: Boolean,
        density: Float,
    ): Int {
        val safeDensity = density.coerceAtLeast(0.75f)
        if (viewportHeightPx <= 0) {
            return ((if (isLandscape) 150f else 220f) * safeDensity).roundToInt()
        }
        val ratio = if (isLandscape) 0.54f else 0.56f
        val minPx = ((if (isLandscape) 116f else 180f) * safeDensity).roundToInt()
        val maxPx = ((if (isLandscape) 204f else 280f) * safeDensity).roundToInt()
        val chromeReservePx = ((if (isLandscape) 72f else 88f) * safeDensity).roundToInt()
        val hardCapPx = (viewportHeightPx - chromeReservePx).coerceAtLeast((96f * safeDensity).roundToInt())
        val preferred = (viewportHeightPx * ratio).roundToInt().coerceIn(minPx, maxPx)
        return preferred.coerceAtMost(hardCapPx)
    }

    internal data class WatchSheet(val height: Int, val heading: Int, val side: Int, val end: Int)

    /** 方表的面板贴底，避让留给标题和列表末行。滚动中的内容可以一直画到屏幕边缘。 */
    internal fun watchSheet(
        width: Int,
        height: Int,
        density: Float,
        inset: WatchDisplayGeometry.PreferredInsets,
        topRadius: Int,
        bottomRadius: Int,
        systemBottom: Int,
        automaticEnds: Boolean,
        toolbarHeight: Int,
    ): WatchSheet {
        fun dp(n: Int) = (n * density).roundToInt()
        val edge = minOf(width, height)
        val upper = WatchDisplayGeometry.rectangularRadius(edge, topRadius)
        val lower = WatchDisplayGeometry.rectangularRadius(edge, bottomRadius)
        val clearance = dp(2)
        val side = maxOf(dp(6), inset.horizontal)
        val end = maxOf(dp(6), systemBottom, inset.vertical)
        // 从页面标题栏下方展开，底部系统栏出现或收起时标题不跳动。
        val top = WatchDisplayGeometry.rectangularBar(
            edge, topRadius, clearance, systemInset = 0,
            customInset = inset.top.takeUnless { automaticEnds },
        ).vertical + toolbarHeight
        val heading = maxOf(side, WatchDisplayGeometry.cornerSideInset(upper, top) + clearance)
        // 卡片本身有圆角，最后一行的外轮廓仅需要避开两者的半径差。
        val cardRadius = (lower - dp(15)).coerceAtLeast(0)
        val cardEnd = WatchDisplayGeometry.cornerSideInset(cardRadius, side) + clearance
        return WatchSheet((height - top).coerceAtLeast(1), heading, side, maxOf(end, cardEnd))
    }

    data class DiggTransition(
        val optimisticRow: EpisodeComment,
        /** 若非 null，需要向远端提交点赞(true)或取消点赞(false)；为 null 时仅本地切换踩态。 */
        val remoteAgree: Boolean?,
    )

    fun computeDiggTransition(
        row: EpisodeComment,
        like: Boolean,
    ): DiggTransition {
        return if (like) {
            val nextDigged = !row.userDigged
            val nextCount = when {
                nextDigged && !row.userDigged -> row.diggCount + 1
                !nextDigged && row.userDigged -> (row.diggCount - 1).coerceAtLeast(0)
                else -> row.diggCount
            }
            DiggTransition(
                optimisticRow = row.copy(
                    userDigged = nextDigged,
                    userDisliked = if (nextDigged) false else row.userDisliked,
                    diggCount = nextCount,
                ),
                remoteAgree = nextDigged,
            )
        } else {
            val needCancelLike = row.userDigged
            DiggTransition(
                optimisticRow = row.copy(
                    userDigged = false,
                    userDisliked = !row.userDisliked,
                    diggCount = if (needCancelLike) (row.diggCount - 1).coerceAtLeast(0) else row.diggCount,
                ),
                remoteAgree = if (needCancelLike) false else null,
            )
        }
    }
}
