package com.hongguo.watch.ui

import com.hongguo.watch.data.model.HomeCategory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HomeFeedRetainPolicyTest {
    @Test
    fun recommendKeyIsStable() {
        assertEquals(
            HomeCategory.ID_RECOMMEND,
            HomeFeedRetainPolicy.memoryKey(HomeNav.RECOMMEND, "anything"),
        )
    }

    @Test
    fun rankAndCategoryUseCategoryId() {
        assertEquals(
            "rank:hot",
            HomeFeedRetainPolicy.memoryKey(HomeNav.RANK, "rank:hot"),
        )
        assertEquals(
            "genre:都市",
            HomeFeedRetainPolicy.memoryKey(HomeNav.CATEGORY, "genre:都市"),
        )
    }

    @Test
    fun searchHasNoMemoryKey() {
        assertNull(HomeFeedRetainPolicy.memoryKey(HomeNav.SEARCH, "x"))
    }

    @Test
    fun crossNavCategoryIdDoesNotCollideWithMemoryKey() {
        // 首次从推荐/榜单切到分类时，题材列表尚未拉回，绝不能命中推荐或榜单的内存快照
        assertNull(HomeFeedRetainPolicy.memoryKey(HomeNav.CATEGORY, HomeCategory.ID_RECOMMEND))
        assertNull(HomeFeedRetainPolicy.memoryKey(HomeNav.CATEGORY, "rank:hot-drama"))
        assertNull(HomeFeedRetainPolicy.memoryKey(HomeNav.CATEGORY, ""))
        assertNull(HomeFeedRetainPolicy.memoryKey(HomeNav.RANK, HomeCategory.ID_RECOMMEND))
        assertNull(HomeFeedRetainPolicy.memoryKey(HomeNav.RANK, "genre:都市"))
    }

    @Test
    fun restoreWhenSnapshotExistsAndNotForced() {
        assertTrue(HomeFeedRetainPolicy.shouldRestore(forceReload = false, hasSnapshot = true))
        assertFalse(HomeFeedRetainPolicy.shouldRestore(forceReload = true, hasSnapshot = true))
        assertFalse(HomeFeedRetainPolicy.shouldRestore(forceReload = false, hasSnapshot = false))
    }

    @Test
    fun returningHomeWithRetainSkipsClear() {
        assertFalse(
            HomeFeedRetainPolicy.shouldClearHomeAdapter(
                switchingToHome = true,
                forceReload = false,
                hasRetainedFeed = true,
            ),
        )
        assertTrue(
            HomeFeedRetainPolicy.shouldClearHomeAdapter(
                switchingToHome = true,
                forceReload = false,
                hasRetainedFeed = false,
            ),
        )
        assertTrue(
            HomeFeedRetainPolicy.shouldClearHomeAdapter(
                switchingToHome = true,
                forceReload = true,
                hasRetainedFeed = true,
            ),
        )
    }

    @Test
    fun lateNetworkReplaceSkippedWhenUserScrolled() {
        assertFalse(
            HomeFeedRetainPolicy.shouldApplyLateNetworkReplace(
                hadVisibleContent = true,
                scrolledAwayFromTop = true,
            ),
        )
        assertTrue(
            HomeFeedRetainPolicy.shouldApplyLateNetworkReplace(
                hadVisibleContent = true,
                scrolledAwayFromTop = false,
            ),
        )
        assertTrue(
            HomeFeedRetainPolicy.shouldApplyLateNetworkReplace(
                hadVisibleContent = false,
                scrolledAwayFromTop = true,
            ),
        )
    }

    @Test
    fun resetScrollOnlyOnEmptyOrForced() {
        assertFalse(
            HomeFeedRetainPolicy.shouldResetScrollOnReplace(
                hadVisibleContent = true,
                forceScrollTop = false,
            ),
        )
        assertTrue(
            HomeFeedRetainPolicy.shouldResetScrollOnReplace(
                hadVisibleContent = false,
                forceScrollTop = false,
            ),
        )
        assertTrue(
            HomeFeedRetainPolicy.shouldResetScrollOnReplace(
                hadVisibleContent = true,
                forceScrollTop = true,
            ),
        )
    }
}
