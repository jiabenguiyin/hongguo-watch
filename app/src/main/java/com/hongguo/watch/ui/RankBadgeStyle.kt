package com.hongguo.watch.ui

import com.hongguo.watch.R

/**
 * 榜单名次样式：前三金/银/铜，其余中性色。
 * 列表用文字色；三列海报用封面角标底色。
 */
object RankBadgeStyle {
    fun isPodium(rank: Int): Boolean = rank in 1..3

    /** 列表序号文字色。 */
    fun listTextColorRes(rank: Int): Int = when (rank) {
        1 -> R.color.rank_gold
        2 -> R.color.rank_silver
        3 -> R.color.rank_bronze
        else -> R.color.text_secondary
    }

    /** 三列封面角标背景。 */
    fun posterBackgroundRes(rank: Int): Int = when (rank) {
        1 -> R.drawable.bg_rank_badge_gold
        2 -> R.drawable.bg_rank_badge_silver
        3 -> R.drawable.bg_rank_badge_bronze
        else -> R.drawable.bg_rank_badge
    }

    /**
     * 三列角标文字色：前三深色压在亮底上；其余白字压在半透明黑底上。
     */
    fun posterTextColorRes(rank: Int): Int =
        if (isPodium(rank)) R.color.bg else R.color.text_primary
}
