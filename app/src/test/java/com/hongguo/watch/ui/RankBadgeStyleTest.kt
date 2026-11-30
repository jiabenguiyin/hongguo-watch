package com.hongguo.watch.ui

import com.hongguo.watch.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RankBadgeStyleTest {
    @Test
    fun podiumIsTopThreeOnly() {
        assertTrue(RankBadgeStyle.isPodium(1))
        assertTrue(RankBadgeStyle.isPodium(3))
        assertFalse(RankBadgeStyle.isPodium(4))
        assertFalse(RankBadgeStyle.isPodium(0))
    }

    @Test
    fun listTextUsesMetalColorsForTopThree() {
        assertEquals(R.color.rank_gold, RankBadgeStyle.listTextColorRes(1))
        assertEquals(R.color.rank_silver, RankBadgeStyle.listTextColorRes(2))
        assertEquals(R.color.rank_bronze, RankBadgeStyle.listTextColorRes(3))
        assertEquals(R.color.text_secondary, RankBadgeStyle.listTextColorRes(8))
    }

    @Test
    fun posterBadgeUsesDistinctBackgrounds() {
        assertEquals(R.drawable.bg_rank_badge_gold, RankBadgeStyle.posterBackgroundRes(1))
        assertEquals(R.drawable.bg_rank_badge_silver, RankBadgeStyle.posterBackgroundRes(2))
        assertEquals(R.drawable.bg_rank_badge_bronze, RankBadgeStyle.posterBackgroundRes(3))
        assertEquals(R.drawable.bg_rank_badge, RankBadgeStyle.posterBackgroundRes(12))
        assertEquals(R.color.bg, RankBadgeStyle.posterTextColorRes(1))
        assertEquals(R.color.text_primary, RankBadgeStyle.posterTextColorRes(9))
    }
}
