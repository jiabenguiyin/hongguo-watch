// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.data

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class RecommendationPayloadTest {
    private fun root(video: String) = JSONObject("""{"code":0,"data":{"tab_item":[
        {"tab_type":5,"video_data":[{"book_id":"880001","title":"听书"}]},
        {"tab_type":"16","session_id":"fresh",$video}
    ]}}""")

    @Test fun acceptsBothNestedAndDirectVideoRowsAndCountsRawSlotsOnlyOnce() {
        val data = root(""""cell_data":[
            {"cell_data":[{"video_data":[
                {"video_detail":{"series_id_str":"7400012345678901234","series_title":"剧甲","episode_cnt":10}},
                {"video_detail":{"series_id":"7400012345678901234","series_title":"重复"}},
                {"video_detail":{"series_id":"invalid","series_title":"错误行"}}
            ]}]},
            {"video_data":[{"book_id":"750001","book_name":"剧乙"}]}
        ]""")
        val page = RecommendationPayload.parse(data, 2, 40, "old")
        assertEquals(listOf("剧甲", "剧乙"), page.items.map { it.title })
        assertEquals("7400012345678901234", page.items.first().id)
        assertEquals(10, page.items.first().episodeCount)
        assertEquals(44, page.nextOffset)
        assertEquals("fresh", page.sessionId)
        assertTrue(page.hasMore)
    }

    @Test fun aBannerCanBeTheOnlyResultAndStillHaveMore() {
        val data = root(""""has_more":false,"video_data":[{"series_id":"740002","title":"新剧"}]""")
        val tab = data.getJSONObject("data").getJSONArray("tab_item").getJSONObject(1)
        tab.remove("session_id")
        val page = RecommendationPayload.parse(data, 1, 0, "old")
        assertEquals(1, page.items.size)
        assertEquals(1, page.nextOffset)
        assertTrue(page.hasMore)
        assertEquals("old", page.sessionId)
    }

    @Test fun unrelatedTabsBlankSuccessBadRowsAndRateLimitsAreNotHealthyPages() {
        fun reason(body: JSONObject) = UpstreamTelemetryError.classify(
            runCatching { RecommendationPayload.parse(body, 1, 0, "") }.exceptionOrNull(),
        )
        assertEquals("schema_missing", reason(JSONObject("""{"code":0,"data":{"tab_item":[{"tab_type":5}]}}""")))
        assertEquals("empty", reason(root(""""cell_data":[]""")))
        assertEquals("empty", reason(root(""""video_data":[]""")))
        assertEquals("schema_invalid", reason(root(""""video_data":[{"title":"缺编号"}]""")))
        assertEquals("rate_limit", reason(JSONObject("""{"code":429}""")))
    }

    @Test fun tagLabelsEnrichLocalRankingWithoutImportingLinksOrRatings() {
        val record = JSONObject("""{"video_detail":{
           "series_id":"740003","series_title":"剧丙",
           "secondary_infos":[{"data_type":3,"content":"古装"},{"data_type":3,"content":"10万收藏"}],
           "category_schema":"[{\"name\":\"女频\"},{\"name\":\"https://invalid.example\"}]"
        },"tag_info":{"text":"喜剧"}}""")
        assertEquals(listOf("古装","女频","喜剧"), RecommendationPayload.series(record)?.tags)
    }
}
