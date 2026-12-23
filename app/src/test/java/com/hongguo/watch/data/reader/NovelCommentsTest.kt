package com.hongguo.watch.data.reader

import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class NovelCommentsTest {
    private fun comment(
        text: String,
        user: String = "书友甲",
        digg: Long = 12,
        reply: Long = 3,
    ) = JSONObject()
        .put("text", text)
        .put("user_info", JSONObject().put("user_name", user))
        .put("digg_count", digg)
        .put("reply_count", reply)

    private fun root(
        comments: List<JSONObject>,
        total: Long = 10,
        hasMore: Boolean = true,
    ) = JSONObject().put("code", 0).put(
        "data",
        JSONObject()
            .put("comment", JSONArray(comments))
            .put("comment_cnt", total)
            .put("has_more", hasMore),
    )

    @Test
    fun parsesSummaryTextUserCountsAndCapsItems() {
        val parsed = NovelCommentParser.parse(
            root(
                listOf(
                    comment("  第一段\n换行  "),
                    comment("   "),
                    comment("无昵称", user = "", digg = 5, reply = 1),
                    comment("第四条"),
                ),
                total = 10,
                hasMore = true,
            ),
            maxItems = 2,
        )
        assertEquals(2, parsed.comments.size)
        assertEquals("第一段 换行", parsed.comments[0].text)
        assertEquals("书友甲", parsed.comments[0].userName)
        assertEquals(12L, parsed.comments[0].diggCount)
        assertEquals(1L, parsed.comments[1].replyCount)
        assertEquals("书友", parsed.comments[1].userName)
        assertEquals(10L, parsed.totalCount)
        assertTrue(parsed.hasMore)
    }

    @Test
    fun longTextIsTruncatedAndMissingCountsAreSafe() {
        val parsed = NovelCommentParser.parse(
            root(listOf(comment("长".repeat(200))), total = 0, hasMore = false),
            maxItems = 3,
        )
        assertEquals(141, parsed.comments.single().text.length)
        assertTrue(parsed.comments.single().text.endsWith("…"))
        assertEquals(1L, parsed.totalCount)
        assertFalse(parsed.hasMore)
        assertTrue(NovelCommentParser.parse(JSONObject().put("code", 0)).comments.isEmpty())
    }

    @Test
    fun bookRequestUsesExpectedEndpointAndParams() = runBlocking {
        val calls = mutableListOf<Pair<String, Map<String, String>>>()
        val api = NovelCommentsApi { path, args ->
            calls += path to args
            root(listOf(comment("书评一")), total = 2, hasMore = false)
        }
        val result = api.book("1000000", count = 3)
        assertEquals("书评一", result.comments.single().text)
        val (path, args) = calls.single()
        assertEquals("novel_comment/book/v1/", path)
        assertEquals("1000000", args["book_id"])
        assertEquals("0", args["offset"])
        assertEquals("3", args["count"])
        assertEquals("smart_hot", args["sort"])
    }

    @Test
    fun itemRequestIncludesChapterAndFallsBackToNextPath() = runBlocking {
        val calls = mutableListOf<Pair<String, Map<String, String>>>()
        val api = NovelCommentsApi { path, args ->
            calls += path to args
            if (calls.size == 1) throw IllegalStateException("404")
            root(listOf(comment("章评一")), total = 1, hasMore = false)
        }
        val result = api.item("1000000", "2000000", count = 2)
        assertEquals("章评一", result.comments.single().text)
        assertEquals(
            listOf("novel_comment/item/v1/", "novel_comment/item/v"),
            calls.map { it.first },
        )
        assertEquals("2000000", calls.last().second["item_id"])
        assertEquals("1000000", calls.last().second["book_id"])
        assertEquals("2", calls.last().second["count"])
        assertEquals("false", calls.last().second["need_reply"])
        assertEquals("smart_hot", calls.last().second["sort"])
    }

    @Test
    fun invalidIdsAreRejected() {
        val api = NovelCommentsApi { _, _ -> JSONObject() }
        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { api.book("not-an-id") }
        }
    }
}
