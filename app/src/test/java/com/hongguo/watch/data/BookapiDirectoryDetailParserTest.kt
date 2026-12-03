package com.hongguo.watch.data

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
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
            com.hongguo.watch.data.model.Episode(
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
}
