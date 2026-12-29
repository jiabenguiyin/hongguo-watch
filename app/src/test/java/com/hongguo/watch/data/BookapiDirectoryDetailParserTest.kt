package com.hongguo.watch.data

import com.hongguo.watch.data.model.Episode
import com.hongguo.watch.data.model.Series
import com.hongguo.watch.data.model.SeriesDetail
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BookapiDirectoryDetailParserTest {
    private val seriesId = "7702682740923042841"

    @Test
    fun parsesMetaFromMultiDetail() {
        val root = JSONObject()
            .put("code", 0)
            .put(
                "data",
                JSONArray().put(
                    JSONObject()
                        .put("book_id", seriesId)
                        .put("book_name", "乱世边军：儒骨人屠")
                        .put("thumb_url", "https://p3-novel.byteimg.com/cover~tplv-shrink:640:0.image")
                        .put("abstract", "乱世边军故事")
                        .put("drama_chapter_number", 20)
                        .put("serial_count", 1000)
                        .put("all_bookshelf_count", "188000"),
                ),
            )
        val meta = BookapiDirectoryDetailParser.parseMeta(root, seriesId)!!
        assertEquals("乱世边军：儒骨人屠", meta.title)
        assertTrue(meta.cover.contains("byteimg.com") || meta.cover.contains("tplv"))
        assertEquals("乱世边军故事", meta.description)
        assertEquals(20, meta.declaredEpisodeCount)
        assertEquals(188_000L, meta.collectCount)
    }

    @Test
    fun parsesEpisodesFromItemDataList() {
        val root = JSONObject()
            .put("code", 0)
            .put(
                "data",
                JSONObject()
                    .put("item_list", JSONArray())
                    .put(
                        "item_data_list",
                        JSONArray()
                            .put(
                                JSONObject()
                                    .put("item_id", "7702684318870555672")
                                    .put("title", "第1集"),
                            )
                            .put(
                                JSONObject()
                                    .put("item_id", "7702684318870555673")
                                    .put("title", "第2集"),
                            )
                            .put(
                                JSONObject()
                                    .put("item_id", "7706314100745194521")
                                    .put("title", "第1000集"),
                            ),
                    ),
            )
        val episodes = BookapiDirectoryDetailParser.parseEpisodes(
            root = root,
            seriesId = seriesId,
            seriesTitle = "乱世边军：儒骨人屠",
            cover = "https://example.com/c.jpg",
        )
        assertEquals(3, episodes.size)
        assertEquals("7702684318870555672", episodes[0].id)
        assertEquals(1, episodes[0].number)
        assertEquals("第1集", episodes[0].title)
        assertEquals(2, episodes[1].number)
        assertEquals(1000, episodes[2].number)
        assertEquals(seriesId, episodes[0].seriesId)
    }

    @Test
    fun buildsSeriesDetailPreferringMetaTitle() {
        val episodes = listOf(
            Episode(
                id = "7702684318870555672",
                number = 1,
                title = "第1集",
                seriesId = seriesId,
                seriesTitle = "占位",
            ),
        )
        val meta = BookapiDirectoryDetailParser.Meta(
            title = "乱世边军：儒骨人屠",
            cover = "https://example.com/a.jpg",
            description = "简介",
            declaredEpisodeCount = 1000,
            collectCount = 12L,
        )
        val detail = BookapiDirectoryDetailParser.toSeriesDetail(seriesId, meta, episodes)
        assertEquals("乱世边军：儒骨人屠", detail.series.title)
        assertEquals(1000, detail.series.episodeCount)
        assertEquals(12L, detail.series.collectCount)
        assertEquals("乱世边军：儒骨人屠", detail.episodes.first().seriesTitle)
    }

    @Test
    fun fallsBackOnEmptyUpstreamMessage() {
        assertTrue(
            BookapiDirectoryDetailParser.shouldUseDirectoryFallback(
                IllegalStateException("上游返回空响应"),
            ),
        )
        assertTrue(
            BookapiDirectoryDetailParser.shouldUseDirectoryFallback(
                org.json.JSONException("A JSONObject text must begin with '{'"),
            ),
        )
        assertTrue(
            !BookapiDirectoryDetailParser.shouldUseDirectoryFallback(
                IllegalStateException("HTTP 403"),
            ),
        )
    }

    @Test
    fun offsetListUsesCompleteDirectoryForTheSameSeries() {
        val primary = detail(13..154, offset = 130)
        val directory = detail(1..154).let {
            it.copy(series = it.series.copy(title = "目录标题", description = "目录简介"))
        }
        assertEquals(142, primary.episodes.size)
        assertEquals(143, primary.episodes.first().number)
        assertTrue(BookapiDirectoryDetailParser.needsFullDirectory(primary))

        val preferred = BookapiDirectoryDetailParser.preferFullDirectory(primary, directory)

        assertEquals(primary.series.copy(episodeCount = 154), preferred.series)
        assertEquals(directory.episodes.map { it.id }, preferred.episodes.map { it.id })
        assertEquals((1..154).toList(), preferred.episodes.map { it.number })
    }

    @Test
    fun onlySuspectsListsWithAnOffsetOrFewerEntriesThanDeclared() {
        assertFalse(BookapiDirectoryDetailParser.needsFullDirectory(detail(1..154)))
        assertTrue(BookapiDirectoryDetailParser.needsFullDirectory(detail(1..142, episodeCount = 154)))
        assertTrue(BookapiDirectoryDetailParser.needsFullDirectory(detail(13..154, 0, offset = 130)))
    }

    @Test
    fun keepsPrimaryWhenDirectoryIsPartialMismatchedOrNotInPrimaryIdOrder() {
        val primary = detail(13..154, episodeCount = 154, offset = 130)
        val directory = detail(1..154)
        val alternatives = listOf(
            detail(2..154, episodeCount = 154, offset = -1),
            directory.copy(series = directory.series.copy(episodeCount = 155)),
            directory.copy(episodes = listOf(directory.episodes.first().copy(number = 0)) + directory.episodes.drop(1)),
            directory.copy(episodes = listOf(directory.episodes.first().copy(id = directory.episodes[1].id)) +
                directory.episodes.drop(1)),
            directory.copy(series = directory.series.copy(id = "7702682740923042842")),
            directory.copy(episodes = directory.episodes.map { it.copy(id = "9${it.id}") }),
            directory.copy(episodes = directory.episodes.mapIndexed { index, episode ->
                episode.copy(id = directory.episodes[directory.episodes.lastIndex - index].id)
            }),
        )
        alternatives.forEach { candidate ->
            assertEquals(primary, BookapiDirectoryDetailParser.preferFullDirectory(primary, candidate))
        }
    }

    @Test
    fun rejectsForeignMetadataAndEpisodesEvenInsideOneValidContainer() {
        val foreign = JSONObject().put("book_id", "123456").put("book_name", "别的剧")
        assertEquals(null, BookapiDirectoryDetailParser.parseMeta(
            JSONObject().put("data", JSONArray().put(foreign)), seriesId))
        val rows = JSONArray().put(JSONObject().put("item_id", "123456").put("series_id", seriesId))
            .put(JSONObject().put("item_id", "123457").put("series_id_str", "999999"))
        val container = JSONObject().put("series_id", seriesId).put("item_data_list", rows)
        assertTrue(BookapiDirectoryDetailParser.parseEpisodes(
            JSONObject().put("data", container), seriesId, "title", "").isEmpty())
    }

    @Test
    fun rejectsDirectoryWithExplicitDifferentSeriesOrBookId() {
        for (field in listOf("series_id", "book_id")) {
            val data = JSONObject()
                .put(field, "7702682740923042842")
                .put("item_data_list", JSONArray().put(JSONObject().put("item_id", "7702684318870555672")))
            val root = JSONObject().put("code", 0).put("data", data)

            val episodes = BookapiDirectoryDetailParser.parseEpisodes(root, seriesId, "标题", "")

            assertTrue(field, episodes.isEmpty())
        }
    }

    private fun detail(
        numbers: IntRange,
        episodeCount: Int = numbers.count(),
        offset: Int = 0,
    ): SeriesDetail {
        val series = Series(id = seriesId, title = "原剧标题", description = "原剧简介", episodeCount = episodeCount)
        return SeriesDetail(
            series = series,
            episodes = numbers.map { number ->
                Episode(
                    id = "77026843188705${number.toString().padStart(4, '0')}",
                    number = number + offset,
                    seriesId = series.id,
                    seriesTitle = series.title,
                )
            },
        )
    }
}
