package com.hongguo.watch.upstream

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AiSearchParserTest {
    private fun sseFrame(event: String, data: JSONObject): List<String> = listOf(
        "event: $event",
        "data: $data",
        "",
    )

    @Test
    fun parsesIncrementalStreamingSseWithSummaryAndCards() {
        val acc = AiSearchParser.SseAccumulator("重生回高考逆袭短剧")
        val emissions = mutableListOf<AiSearchSnapshot>()

        val ack = JSONObject()
            .put("code", 0)
            .put(
                "event_body",
                JSONObject().put("extra", JSONObject().put("answer_card_stage", "generating")),
            )

        val previewMsg = JSONObject()
            .put("message", "为你推荐重生回高考逆袭短剧，含校园逆袭与商战线。")
            .toString()
        val preview = JSONObject()
            .put("code", 0)
            .put(
                "event_body",
                JSONObject()
                    .put("msg_data", previewMsg)
                    .put("extra", JSONObject().put("answer_card_stage", "preview")),
            )

        val video1 = JSONObject()
            .put("series_id", "7689105687212739609")
            .put("title", "重生高考：准考证背后的阴谋")
            .put("cover", "https://example.com/c1.jpg")
            .put("episode_cnt", 51)
            .put("score", "8.3")
            .put("rec_text", "1906万热度")
            .put("recommend_info", "沈念重生回高考前夕，用备份准考证救全班并考入清北。")
            .put("video_desc", "完整简介1")
            .put(
                "sub_title_list",
                JSONArray()
                    .put(JSONObject().put("content", "漫剧"))
                    .put(JSONObject().put("content", "都市"))
                    .put(JSONObject().put("content", "全51集")),
            )
            .put("video_detail", JSONObject().put("followed_cnt", 15833))

        val video2 = JSONObject()
            .put("series_id", "7689105687212739610")
            .put("title", "高三学渣逆袭首富")
            .put("cover", "https://example.com/c2.jpg")
            .put("episode_cnt", 80)
            .put("score", "0.0")
            .put("rec_text", "820万热度")
            .put("recommend_info", "")
            .put("video_detail", JSONObject().put("series_intro", "完整简介2").put("followed_cnt", 4200))

        val finalMsg = JSONObject()
            .put(
                "message",
                "\n\n- 沈念重生逆袭。\n\n<data-block id=\"1001\"></data-block>\n\n- 何欢带着商业眼光重回高三逆袭高考。\n\n<data-block id=\"1002\"></data-block>",
            )
            .put(
                "text_tags",
                JSONArray()
                    .put(
                        JSONObject().put(
                            "TagInfo",
                            JSONObject()
                                .put("TagID", 1001L)
                                .put(
                                    "Data",
                                    JSONObject().put(
                                        "CellData",
                                        JSONArray().put(
                                            JSONObject().put("video_data", JSONArray().put(video1)),
                                        ),
                                    ),
                                ),
                        ),
                    )
                    .put(
                        JSONObject().put(
                            "TagInfo",
                            JSONObject()
                                .put("TagID", 1002L)
                                .put(
                                    "Data",
                                    JSONObject().put(
                                        "CellData",
                                        JSONArray().put(
                                            JSONObject().put("video_data", JSONArray().put(video2)),
                                        ),
                                    ),
                                ),
                        ),
                    ),
            )
            .toString()

        val finalFrame = JSONObject()
            .put("code", 0)
            .put(
                "event_body",
                JSONObject()
                    .put("msg_data", finalMsg)
                    .put("extra", JSONObject().put("answer_card_stage", "final")),
            )

        val doneFrame = JSONObject()
            .put("code", 0)
            .put(
                "event_body",
                JSONObject().put("extra", JSONObject().put("answer_card_stage", "finished")),
            )

        val lines = sseFrame("ack", ack) +
            sseFrame("message", preview) +
            sseFrame("message", finalFrame) +
            sseFrame("finished", doneFrame)

        for (line in lines) {
            acc.feedLine(line)?.let { emissions += it }
        }
        val ended = acc.finish()

        assertTrue(emissions.size >= 3)
        assertEquals(AiSearchPhase.STREAMING, emissions[0].phase)
        assertEquals("为你推荐重生回高考逆袭短剧，含校园逆袭与商战线。", emissions[0].summary)
        assertEquals(0, emissions[0].items.size)

        assertEquals(AiSearchPhase.COMPLETED, ended.phase)
        assertEquals("为你推荐重生回高考逆袭短剧，含校园逆袭与商战线。", ended.summary)
        assertEquals(2, ended.items.size)

        val first = ended.items[0]
        assertEquals("7689105687212739609", first.seriesId)
        assertEquals("重生高考：准考证背后的阴谋", first.title)
        assertEquals(51, first.episodeCount)
        assertEquals("8.3", first.ratingText)
        assertEquals("1906万", first.heatText)
        assertEquals(15833L, first.collectCount)
        assertEquals(listOf("漫剧", "都市", "1906万热度"), first.tags)
        assertEquals("沈念重生回高考前夕，用备份准考证救全班并考入清北。", first.reason)

        // Second item had blank recommend_info → falls back cleanly to <data-block id="1002"> bullet!
        val second = ended.items[1]
        assertEquals("7689105687212739610", second.seriesId)
        assertEquals("", second.ratingText)
        assertEquals("何欢带着商业眼光重回高三逆袭高考。", second.reason)
    }

    @Test
    fun handlesErrorCodeAndMalformedPayloadGracefully() {
        val acc = AiSearchParser.SseAccumulator("测试词")
        // Malformed JSON should not crash
        acc.feedLine("event: message")
        acc.feedLine("data: {bad json")
        acc.feedLine("")

        acc.feedLine("event: error")
        acc.feedLine("""data: {"code":100103,"err_msg":"invalid params"}""")
        val emitted = acc.feedLine("")
        assertNotNull(emitted)
        assertEquals(AiSearchPhase.FAILED, emitted?.phase)
        assertEquals("invalid params", emitted?.errorMessage)
    }

    @Test
    fun bulletOnlyStreamingFrameDoesNotPolluteSummary() {
        val acc = AiSearchParser.SseAccumulator("重生回高考逆袭短剧")
        val preview = JSONObject()
            .put("code", 0)
            .put(
                "event_body",
                JSONObject()
                    .put("msg_data", JSONObject().put("message", "为你推荐重生回高考逆袭短剧。").toString())
                    .put("extra", JSONObject().put("answer_card_stage", "preview")),
            )
        val bulletChunk = JSONObject()
            .put("code", 0)
            .put(
                "event_body",
                JSONObject()
                    .put(
                        "msg_data",
                        JSONObject().put("message", "- 程逸重生回高三逆袭。\n- 陈旭重生回2004年创业。").toString(),
                    )
                    .put("extra", JSONObject().put("answer_card_stage", "preview")),
            )
        for (line in sseFrame("message", preview) + sseFrame("message", bulletChunk)) {
            acc.feedLine(line)
        }
        val snapshot = acc.finish()
        assertEquals("为你推荐重生回高考逆袭短剧。", snapshot.summary)
    }

    @Test
    fun cleanSummaryStripsDataBlocksAndMarkdown() {
        val cleaned = AiSearchParser.cleanSummaryText(
            "**推荐**两部剧：<data-block id=\"123\"></data-block>  很精彩",
        )
        assertEquals("推荐两部剧： 很精彩", cleaned)
    }
}
