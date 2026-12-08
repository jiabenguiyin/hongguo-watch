package com.hongguo.watch.data

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DetailSecondaryMetaTest {
    @Test
    fun ratingFromSecondaryLabel() {
        val node = JSONObject().put(
            "secondary_infos",
            JSONArray().put(JSONObject().put("content", "评分9.6")),
        )
        assertEquals("9.6", DetailSecondaryMeta.ratingText(node))
    }

    @Test
    fun ratingFromScoreField() {
        val node = JSONObject().put("score", 8.5)
        assertEquals("8.5", DetailSecondaryMeta.ratingText(node))
    }

    @Test
    fun heatFromHotScore() {
        val node = JSONObject().put("hot_score", 43_115_352)
        val heat = DetailSecondaryMeta.heatText(node)
        assertTrue(heat.isNotBlank())
        assertTrue(!heat.contains("热度"))
    }

    @Test
    fun heatPrefersText() {
        val node = JSONObject()
            .put("hot_score", 100)
            .put("hot_score_text", "5350万热度")
        assertEquals("5350万", DetailSecondaryMeta.heatText(node))
    }

    @Test
    fun parseRatingLabelIgnoresCollect() {
        assertEquals(null, DetailSecondaryMeta.parseRatingFromLabel("199万收藏"))
        assertEquals("9.2", DetailSecondaryMeta.parseRatingFromLabel("评分9.2"))
    }
}
