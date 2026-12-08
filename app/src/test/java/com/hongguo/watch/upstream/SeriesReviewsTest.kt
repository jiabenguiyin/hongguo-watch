// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.upstream

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SeriesReviewsTest {
    private fun cursor(offset: Int) =
        JSONObject().put("session_id", "series-test").put("offset", offset).toString()

    private fun row(
        id: String = "1",
        series: String = "1234567890123456789",
        status: Int = 1,
        text: String = "好看",
        name: String = "作者",
        rating: Double = 0.0,
    ) =
        JSONObject()
            .put(
                "comment",
                JSONObject()
                    .put("comment_id", id)
                    .put(
                        "common",
                        JSONObject()
                            .put("group_id", series)
                            .put("status", status)
                            .put("create_timestamp", 1_700_000_000L)
                            .put("content", JSONObject().put("text", text))
                            .put(
                                "user_info",
                                JSONObject().put(
                                    "base_info",
                                    JSONObject().put("user_name", name),
                                ),
                            ),
                    )
                    .put(
                        "expand",
                        JSONObject()
                            .put("book_id", series)
                            .put("score", rating),
                    ),
            )

    @Test
    fun parseSeriesReviewsWithRating() {
        val series = "1234567890123456789"
        val root = JSONObject()
            .put("code", 0)
            .put(
                "data",
                JSONObject()
                    .put(
                        "common_list_info",
                        JSONObject()
                            .put("has_more", false)
                            .put("cursor", "")
                            .put("total", 1),
                    )
                    .put("data_list", JSONArray().put(row(series = series, rating = 9.5))),
            )
        val page = SeriesReviews.parse(root, series, "")
        assertEquals(1, page.items.size)
        assertEquals(9.5, page.items[0].rating, 0.001)
        assertEquals("好看", page.items[0].content)
        assertFalse(page.hasMore)
    }

    @Test
    fun payloadUsesSeriesAsGroup() {
        val payload = SeriesReviews.buildPayload("7703596559572667454")
        assertEquals(4, payload.getInt("comment_source"))
        assertEquals(18, payload.getInt("server_channel"))
        assertEquals(30, payload.getInt("group_type"))
        assertEquals(4, payload.getInt("comment_type"))
        assertEquals("7703596559572667454", payload.getString("group_id"))
    }

    @Test
    fun fakePageHasItems() {
        val page = SeriesReviews.fakePage()
        assertTrue(page.items.isNotEmpty())
        assertEquals(SeriesReviews.PAGE_SIZE, page.items.size)
    }

    @Test
    fun validateCursorViaEpisodeHelper() {
        assertEquals(20L, EpisodeComments.validateCursor(cursor(20)))
    }
}
