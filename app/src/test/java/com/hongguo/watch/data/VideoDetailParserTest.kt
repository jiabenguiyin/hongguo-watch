package com.hongguo.watch.data

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Test

class VideoDetailParserTest {
    private val seriesId = "7702682740923042841"

    @Test
    fun bothDetailEndpointsDistinguishMissingInvalidAndRejectedCodes() {
        val cases = listOf(
            JSONObject() to "missing",
            JSONObject().put("code", JSONObject.NULL) to "missing",
            JSONObject().put("code", "unexpected") to "invalid",
            JSONObject().put("code", false) to "invalid",
            JSONObject().put("code", 0.1) to "invalid",
            JSONObject().put("code", 4294967296L) to "invalid",
            JSONObject().put("code", "-42") to "-42",
            JSONObject().put("code", 101) to "101",
        )
        for ((root, expected) in cases) {
            for (parse in listOf(VideoDetailParser::parseSingle, VideoDetailParser::parseKeyed)) {
                val e = assertThrows(IllegalStateException::class.java) { parse(root, seriesId) }
                assertTrue(e.message.orEmpty().contains("code=$expected"))
                assertTrue(BookapiDirectoryDetailParser.shouldUseDirectoryFallback(e))
            }
        }
        JSONObject().put("code", "0").requireAppSuccess("test")
    }

    @Test
    fun parsesSingleVideoDetailShape() {
        val root = JSONObject()
            .put("code", 0)
            .put(
                "data",
                JSONObject().put(
                    "video_data",
                    JSONObject()
                        .put("series_id", seriesId)
                        .put("series_title", "乱世边军：儒骨人屠")
                        .put("series_cover", "https://p3-novel.byteimg.com/cover.jpg")
                        .put("series_intro", "乱世边军故事")
                        .put("followed_cnt", 188000)
                        .put("hot_score", 66_165_440)
                        .put("episode_cnt", 1000)
                        .put(
                            "secondary_infos",
                            JSONArray()
                                .put(
                                    JSONObject()
                                        .put("data_type", 3)
                                        .put("content", "玄幻"),
                                )
                                .put(
                                    JSONObject()
                                        .put("data_type", 3)
                                        .put("content", "评分9.6"),
                                ),
                        )
                        .put(
                            "video_list",
                            JSONArray()
                                .put(
                                    JSONObject()
                                        .put("vid", "7702684318870555672")
                                        .put("vid_index", 1)
                                        .put("title", "第1集"),
                                )
                                .put(
                                    JSONObject()
                                        .put("vid", "7702684318870555673")
                                        .put("vid_index", 2)
                                        .put("title", "第2集"),
                                ),
                        ),
                ),
            )
        val detail = VideoDetailParser.parseSingle(root, seriesId)
        assertEquals("乱世边军：儒骨人屠", detail.series.title)
        assertEquals(1000, detail.series.episodeCount)
        assertEquals(188_000L, detail.series.collectCount)
        assertEquals("9.6", detail.series.ratingText)
        assertEquals("6616.5万", detail.series.heatText)
        assertTrue(detail.series.tags.contains("玄幻"))
        assertEquals(2, detail.episodes.size)
        assertEquals("7702684318870555672", detail.episodes[0].id)
        assertEquals(1, detail.episodes[0].number)
    }

    @Test
    fun parsesKeyedMultiVideoDetailShape() {
        val root = JSONObject()
            .put("code", 0)
            .put(
                "data",
                JSONObject().put(
                    seriesId,
                    JSONObject().put(
                        "video_data",
                        JSONObject()
                            .put("series_title", "灵葫仙缘")
                            .put(
                                "video_list",
                                JSONArray().put(
                                    JSONObject()
                                        .put("vid", "7669722675098438681")
                                        .put("vid_index", 1)
                                        .put("title", "第1集"),
                                ),
                            ),
                    ),
                ),
            )
        val detail = VideoDetailParser.parseKeyed(root, seriesId)
        assertEquals("灵葫仙缘", detail.series.title)
        assertEquals(1, detail.episodes.size)
    }

    @Test
    fun emptyVideoListThrows() {
        val root = JSONObject()
            .put("code", 0)
            .put(
                "data",
                JSONObject().put(
                    "video_data",
                    JSONObject()
                        .put("series_id", seriesId)
                        .put("series_title", "壳")
                        .put("video_list", JSONArray()),
                ),
            )
        try {
            VideoDetailParser.parseSingle(root, seriesId)
            throw AssertionError("expected empty list failure")
        } catch (e: IllegalStateException) {
            assertEquals("分集列表为空", e.message)
            assertTrue(BookapiDirectoryDetailParser.shouldUseDirectoryFallback(e))
        }
    }
}
