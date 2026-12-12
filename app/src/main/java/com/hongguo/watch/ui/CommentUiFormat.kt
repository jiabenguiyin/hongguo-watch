package com.hongguo.watch.ui

import com.hongguo.watch.data.ChaseUpdatePolicy
import com.hongguo.watch.upstream.EpisodeComment
import kotlin.math.roundToInt

/** 剧评 / 分集评论 UI 纯逻辑：计数紧凑格式、面板自适应高度、赞/踩乐观状态转移。 */
object CommentUiFormat {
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
