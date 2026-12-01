// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.upstream

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class TimedCommentsTest {
    @Test
    fun filtersPromptsOtherEpisodesDuplicatesAndInvalidTimes() {
        fun row(id: String, time: Long, status: Int = 1, episode: String = "234567") =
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
                                .put("content", JSONObject().put("text", "文本")),
                        )
                        .put("expand", JSONObject().put("offset_time", time)),
                )
        val data =
            JSONObject()
                .put("extra", JSONObject().put("next_query_danmaku_list_time", 30000))
                .put(
                    "data_list",
                    JSONArray(
                        listOf(
                            row("valid", 1000),
                            row("valid", 1000),
                            row("prompt", 0, 0),
                            row("other", 2000, episode = "345678"),
                            row("late", 30000),
                            row("negative", -1),
                            JSONObject().put(
                                "comment",
                                JSONObject()
                                    .put("comment_id", "blank")
                                    .put(
                                        "common",
                                        JSONObject()
                                            .put("group_id", "234567")
                                            .put("status", 1)
                                            .put("content", JSONObject().put("text", "   ")),
                                    )
                                    .put("expand", JSONObject().put("offset_time", 1500)),
                            ),
                        ),
                    ),
                )
        val parsed = TimedComments.parse(
            JSONObject().put("code", 0).put("data", data),
            "123456",
            "234567",
            0,
            90000,
        )
        assertEquals(1, parsed.items.size)
        assertEquals("valid", parsed.items[0].id)
        assertEquals(1000L, parsed.items[0].timeMs)
        assertEquals(30000L, parsed.nextMs)
        assertEquals(TimedComments.COMMENT_SOURCE, 601)
        data.getJSONObject("extra").put("next_query_danmaku_list_time", 0)
        try {
            TimedComments.parse(
                JSONObject().put("code", 0).put("data", data),
                "123456",
                "234567",
                0,
                90000,
            )
            fail("non-advancing window accepted")
        } catch (_: IllegalArgumentException) {
        }
    }

    @Test
    fun windowPastEpisodeEndStopsPagingAndDropsOutOfRangeComments() {
        fun row(id: String, time: Long) =
            JSONObject()
                .put(
                    "comment",
                    JSONObject()
                        .put("comment_id", id)
                        .put(
                            "common",
                            JSONObject()
                                .put("group_id", "234567")
                                .put("status", 1)
                                .put("content", JSONObject().put("text", "文本")),
                        )
                        .put("expand", JSONObject().put("offset_time", time)),
                )
        val data =
            JSONObject()
                .put("extra", JSONObject().put("next_query_danmaku_list_time", 60000))
                .put("common_list_info", JSONObject().put("cursor", "past-end").put("has_more", true))
                .put("data_list", JSONArray(listOf(row("inside", 1000), row("outside", 50000))))
        val parsed = TimedComments.parse(
            JSONObject().put("code", 0).put("data", data),
            "123456",
            "234567",
            0,
            45000,
        )
        assertEquals(45000L, parsed.nextMs)
        assertFalse(parsed.hasMore)
        assertEquals("", parsed.nextCursor)
        assertEquals(1, parsed.items.size)
        assertEquals("inside", parsed.items[0].id)
    }

    @Test
    fun payloadUsesCommentSource601() {
        val payload = TimedComments.buildPayload("123456", "234567", 0, 90000)
        assertEquals(601, payload.getInt("comment_source"))
        assertEquals(1000, payload.getInt("server_channel"))
        assertEquals("234567", payload.getString("group_id"))
        assertEquals(30, payload.getInt("group_type"))
        assertEquals(20, payload.getInt("comment_type"))
        val business = payload.getJSONObject("business_param")
        assertEquals("123456", business.getString("book_id"))
        assertEquals(0L, business.getLong("start_offset_time"))
        assertEquals(90000L, business.getLong("playlet_item_duration"))
    }

    @Test
    fun registrationFailureDoesNotSendRequest() {
        var posts = 0
        val timed = TimedComments(
            identityProvider = { throw DanmakuIdentityException("设备登记失败") },
            transport = { _, _, _ ->
                posts++
                error("不应发出请求")
            },
        )
        assertThrows(DanmakuIdentityException::class.java) {
            timed.read("123456", "234567", 0, 90000)
        }
        assertEquals(0, posts)
    }

    @Test
    fun registeredIdentityAndCursorAreReusedWithShortCache() {
        var identityCalls = 0
        var posts = 0
        val cursors = mutableListOf<String>()
        val timed = TimedComments(
            identityProvider = {
                identityCalls++
                RegisteredCommentIdentity("333", "444", cookies = mapOf("ttreq" to "anon"))
            },
            transport = { episode, payload, identity ->
                posts++
                assertEquals("234567", episode)
                assertEquals("333", identity.deviceId)
                assertEquals("444", identity.installId)
                assertEquals("anon", identity.cookies["ttreq"])
                assertEquals(601, payload.getInt("comment_source"))
                cursors += payload.getString("cursor")
                val start = payload.getJSONObject("business_param").getLong("start_offset_time")
                JSONObject()
                    .put("code", 0)
                    .put(
                        "data",
                        JSONObject()
                            .put("extra", JSONObject().put("next_query_danmaku_list_time", start + 30000))
                            .put(
                                "common_list_info",
                                JSONObject().put("cursor", "next-window").put("has_more", true),
                            )
                            .put("data_list", JSONArray()),
                    )
            },
        )
        val first = timed.read("123456", "234567", 0, 90000)
        assertEquals("next-window", first.nextCursor)
        assertTrue(first.hasMore)
        timed.read("123456", "234567", 30000, 90000, first.nextCursor)
        // 同 key 短缓存命中，不重复 POST
        timed.read("123456", "234567", 30000, 90000, first.nextCursor)
        assertEquals(listOf("", "next-window"), cursors)
        assertEquals(2, posts)
        timed.clearCache()
        timed.read("123456", "234567", 30000, 90000, "next-window")
        assertEquals(listOf("", "next-window", "next-window"), cursors)
        assertEquals(3, posts)
        assertTrue(identityCalls >= 1)
    }

    @Test
    fun timedCommentWindowsFillsGapsWithoutAssumingFixed30s() {
        val pages = listOf(
            DanmakuWindow("1", "2", 0, 25000, emptyList(), "", false),
            DanmakuWindow("1", "2", 25000, 52000, emptyList(), "", false),
        )
        assertEquals(null, TimedCommentWindows.next(pages, position = 10_000, duration = 90_000))
        assertEquals(52_000L, TimedCommentWindows.next(pages, position = 50_000, duration = 90_000))
        assertEquals(0L, TimedCommentWindows.next(emptyList(), position = 5_000, duration = 90_000))
    }
}
