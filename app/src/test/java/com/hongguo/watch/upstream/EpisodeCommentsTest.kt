// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.upstream

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class EpisodeCommentsTest {
    private fun cursor(offset: Int) =
        JSONObject().put("session_id", "anonymous-test").put("offset", offset).toString()

    private fun row(
        id: String = "1",
        series: String = "123456",
        episode: String = "234567",
        status: Int = 1,
        text: String = "普通评论",
        name: String = "作者",
        avatar: String = "javascript:bad",
        created: Long = 1_700_000_000L,
    ) =
        JSONObject()
            .put(
                "comment",
                JSONObject()
                    .put("comment_id", id)
                    .put(
                        "common",
                        JSONObject()
                            .put("group_id", episode)
                            .put("status", status)
                            .put("create_timestamp", created)
                            .put("content", JSONObject().put("text", text))
                            .put(
                                "user_info",
                                JSONObject()
                                    .put(
                                        "base_info",
                                        JSONObject()
                                            .put("user_name", name)
                                            .put("user_avatar", avatar),
                                    ),
                            ),
                    )
                    .put("expand", JSONObject().put("book_id", series)),
            )

    private fun page(
        rows: JSONArray = JSONArray().put(row()),
        next: Int = 20,
        more: Boolean = true,
    ) =
        JSONObject()
            .put("code", 0)
            .put(
                "data",
                JSONObject()
                    .put(
                        "common_list_info",
                        JSONObject()
                            .put("cursor", if (more) cursor(next) else "")
                            .put("has_more", more)
                            .put("total", 120),
                    )
                    .put("data_list", rows),
            )

    @Test
    fun preservesTotalsCursorAndDropsBadAvatarStatusDupes() {
        val result =
            EpisodeComments.parse(
                page(
                    JSONArray()
                        .put(row())
                        .put(row())
                        .put(row("2", status = 0))
                        .put(
                            row(
                                id = "3",
                                avatar = "https://p3-novel.byteimg.com/a.webp",
                                name = "小红",
                            ),
                        ),
                ),
                "123456",
                "234567",
                "",
            )
        assertEquals(2, result.items.size)
        assertEquals(120L, result.total)
        assertEquals(cursor(20), result.nextCursor)
        assertTrue(result.hasMore)
        assertEquals("1", result.items[0].id)
        assertEquals("", result.items[0].avatarUrl)
        assertEquals("https://p3-novel.byteimg.com/a.webp", result.items[1].avatarUrl)
        assertEquals("小红", result.items[1].author)
        assertEquals(EpisodeComments.COMMENT_SOURCE, 4)
        assertEquals(EpisodeComments.SERVER_CHANNEL, 18)
        assertEquals(20, EpisodeComments.PAGE_SIZE)
    }

    @Test
    fun rejectsWrongEpisodeBookAndNonAdvancingCursors() {
        for (value in
            listOf(
                page(JSONArray().put(row(episode = "345678"))),
                page(JSONArray().put(row(series = "345678"))),
            )) {
            try {
                EpisodeComments.parse(value, "123456", "234567", "")
                fail("Accepted mismatched data")
            } catch (_: IllegalArgumentException) {
            }
        }
        try {
            EpisodeComments.parse(page(next = 20), "123456", "234567", cursor(20))
            fail("Repeated cursor accepted")
        } catch (_: IllegalArgumentException) {
        }
    }

    @Test
    fun permitsEmptyFinalPageWithoutContinuation() {
        val result =
            EpisodeComments.parse(page(JSONArray(), more = false), "123456", "234567", cursor(20))
        assertFalse(result.hasMore)
        assertEquals("", result.nextCursor)
        assertTrue(result.items.isEmpty())
    }

    @Test
    fun buildPayloadMatchesAppCommentPagesContour() {
        val payload = EpisodeComments.buildPayload("111111", "222222", "")
        assertEquals(4, payload.getInt("comment_source"))
        assertEquals(18, payload.getInt("server_channel"))
        assertEquals("222222", payload.getString("group_id"))
        assertEquals(30, payload.getInt("group_type"))
        assertEquals(4, payload.getInt("comment_type"))
        assertEquals(20, payload.getInt("count"))
        assertEquals("111111", payload.getJSONObject("business_param").getString("book_id"))
    }

    @Test
    fun readCachesShortLivedAndUsesTransport() {
        var posts = 0
        val client =
            EpisodeComments(
                identityProvider = {
                    RegisteredCommentIdentity("7397450988462912345", "7397450988462912346")
                },
                transport = { _, _, _ ->
                    posts++
                    page(more = false)
                },
                clock = { 1_000L },
            )
        val a = client.read("123456", "234567", "")
        val b = client.read("123456", "234567", "")
        assertEquals(1, posts)
        assertEquals(a.items.map { it.id }, b.items.map { it.id })
        client.clearCache()
        client.read("123456", "234567", "")
        assertEquals(2, posts)
    }

    @Test
    fun fakePageProvidesLayoutSmokeDensity() {
        val page0 = EpisodeComments.fakePage(page = 0)
        assertEquals(20, page0.items.size)
        assertTrue(page0.hasMore)
        val page2 = EpisodeComments.fakePage(page = 2)
        assertFalse(page2.hasMore)
    }

    @Test
    fun relativeTimeBuckets() {
        val now = 1_700_000_000_000L
        assertEquals("刚刚", RelativeCommentTime.format(now / 1000, now))
        assertEquals("5分钟前", RelativeCommentTime.format(now / 1000 - 300, now))
        assertEquals("2小时前", RelativeCommentTime.format(now / 1000 - 7_200, now))
        assertEquals("3天前", RelativeCommentTime.format(now / 1000 - 3 * 86_400, now))
        assertEquals("", RelativeCommentTime.format(0, now))
    }
}
