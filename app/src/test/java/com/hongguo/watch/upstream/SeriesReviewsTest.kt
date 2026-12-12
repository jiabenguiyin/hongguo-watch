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
        avatar: String = "https://example.com/a.jpg",
        digg: Long = 0L,
        images: JSONArray? = null,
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
                            .put(
                                "content",
                                JSONObject()
                                    .put("text", text)
                                    .also { c ->
                                        if (images != null) c.put("image_data_list", images)
                                    },
                            )
                            .put(
                                "user_info",
                                JSONObject().put(
                                    "base_info",
                                    JSONObject()
                                        .put("user_name", name)
                                        .put("user_avatar", avatar),
                                ),
                            ),
                    )
                    .put("expand", JSONObject().put("book_id", series))
                    .put("stat", JSONObject().put("digg_count", digg)),
            )

    @Test
    fun parseSeriesReviewsWithAvatarDiggAndEmojiText() {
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
                    .put(
                        "data_list",
                        JSONArray().put(
                            row(
                                series = series,
                                text = "好看[笑哭]",
                                digg = 12L,
                            ),
                        ),
                    ),
            )
        val page = SeriesReviews.parse(root, series, "")
        assertEquals(1, page.items.size)
        assertEquals("好看[笑哭]", page.items[0].content)
        assertEquals("https://example.com/a.jpg", page.items[0].avatarUrl)
        assertEquals(12L, page.items[0].diggCount)
        assertFalse(page.hasMore)
    }

    @Test
    fun parseSeriesReviewsKeepsImages() {
        val series = "1234567890123456789"
        val images =
            JSONArray().put(
                JSONObject()
                    .put("thumb_url", "https://cdn.example/t.webp")
                    .put("origin_url", "https://cdn.example/o.webp"),
            )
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
                    .put(
                        "data_list",
                        JSONArray().put(row(series = series, text = "附图", images = images)),
                    ),
            )
        val page = SeriesReviews.parse(root, series, "")
        assertEquals(1, page.items.size)
        assertEquals(1, page.items[0].images.size)
        assertEquals("https://cdn.example/t.webp", page.items[0].images[0].thumbUrl)
        assertEquals("https://cdn.example/o.webp", page.items[0].images[0].fullUrl)
    }

    @Test
    fun payloadUsesSeriesAsGroup() {
        val payload = SeriesReviews.buildPayload("7703596559572667454")
        assertEquals(1, payload.getInt("comment_source"))
        assertEquals(34, payload.getInt("server_channel"))
        assertEquals(1, payload.getInt("group_type"))
        assertEquals(2, payload.getInt("comment_type"))
        assertEquals("7703596559572667454", payload.getString("group_id"))
    }

    @Test
    fun parseSeriesReviewsUpgradesHttpAvatar() {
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
                    .put(
                        "data_list",
                        JSONArray().put(
                            row(
                                series = series,
                                avatar = "http://p3-novel.byteimg.com/avatar.jpeg",
                            ),
                        ),
                    ),
            )
        val page = SeriesReviews.parse(root, series, "")
        assertEquals(1, page.items.size)
        assertEquals("https://p3-novel.byteimg.com/avatar.jpeg", page.items[0].avatarUrl)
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
