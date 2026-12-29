package com.hongguo.watch.data

import com.hongguo.watch.data.model.CatalogPage
import com.hongguo.watch.data.model.HomeCategory
import com.hongguo.watch.data.model.Series
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class HomeFeedCacheTest {
    @get:Rule
    val tmp: TemporaryFolder = TemporaryFolder()

    @Test
    fun roundTripPersistsItemsAndCursor() {
        val cache = HomeFeedCache(tmp.newFolder("home_feed"))
        val page = CatalogPage(
            items = listOf(
                Series(id = "a", title = "甲", cover = "https://example/a.jpg", episodeCount = 12),
                Series(id = "b", title = "乙", tags = listOf("古装")),
            ),
            page = 1,
            hasMore = true,
            nextOffset = 8,
            sessionId = "sess-1",
        )
        cache.write("recommend", page)
        val loaded = cache.read("recommend")
        requireNotNull(loaded)
        assertEquals(listOf("a", "b"), loaded.items.map { it.id })
        assertEquals("甲", loaded.items[0].title)
        assertEquals(12, loaded.items[0].episodeCount)
        assertEquals(listOf("古装"), loaded.items[1].tags)
        assertTrue(loaded.hasMore)
        assertEquals(8, loaded.nextOffset)
        assertEquals("sess-1", loaded.sessionId)
    }

    @Test fun picksAreIndependentOfTheRecommendationCursorAndSurviveShortRefreshes() {
        val folder = tmp.newFolder()
        val cache = HomeFeedCache(folder)
        val series = (1..20).map { Series("id$it", "剧 $it") }
        val main = CatalogPage(series.take(8), page = 2, nextOffset = 10, sessionId = "feed")
        cache.write(HomeCategory.ID_RECOMMEND, main)
        cache.writePicks(series.drop(8) + series.last())
        cache.writePicks(series.take(1))
        cache.write(HomeCategory.ID_RECOMMEND, CatalogPage(List(8) { series[0] }))
        val reopened = HomeFeedCache(folder)
        assertEquals(main, reopened.read(HomeCategory.ID_RECOMMEND))
        assertEquals(series.drop(8), reopened.readPicks())
        // A truncated cursor cannot safely be resumed from disk.
        cache.write(HomeCategory.ID_RECOMMEND, CatalogPage(List(50) { Series("$it","T$it") }, page = 3))
        assertEquals(main, reopened.read(HomeCategory.ID_RECOMMEND))
    }

    @Test
    fun emptyPageIsNotStored() {
        val cache = HomeFeedCache(tmp.newFolder("home_feed_empty"))
        cache.write("rank:hot-drama", CatalogPage(items = emptyList(), hasMore = true))
        assertNull(cache.read("rank:hot-drama"))
    }

    @Test
    fun roundTripPersistsGenresWithFilters() {
        val cache = HomeFeedCache(tmp.newFolder("home_genres"))
        assertTrue(cache.readGenres().isEmpty())
        val genres = listOf(
            HomeCategory(id = "cat:真人剧", label = "真人剧", filters = mapOf("category" to "1")),
            HomeCategory(id = "cat:漫剧", label = "漫剧", filters = mapOf("category" to "2", "tag" to "hot")),
        )
        cache.writeGenres(genres)
        assertEquals(genres, cache.readGenres())
    }
}
