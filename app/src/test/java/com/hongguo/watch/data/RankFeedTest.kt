package com.hongguo.watch.data

import com.hongguo.watch.data.model.RankCatalog
import com.hongguo.watch.data.model.RankQuery
import com.hongguo.watch.ui.FeedPagingPolicy
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class RankFeedTest {
    private fun item(id: String, name: String, selected: Boolean = false) = JSONObject()
        .put("selector_item_id", id).put("show_name", name).put("is_selected", selected)
    private fun outer(items: List<JSONObject>) = JSONObject()
        .put("outer_row", JSONObject().put("items", JSONArray(items)))
    private fun inner(group: String, title: String, items: List<JSONObject>) = JSONObject()
        .put("inner_rows", JSONArray().put(JSONObject().put("row_name", title)
            .put("type", group).put("items", JSONArray(items))))
    private fun data(q: RankQuery, type: Int = 1004, metric: String = "229万收藏"): JSONObject {
        val child = item(q.board, "今日榜", true).put("sub_title", "按当日的累计收藏数排序")
        if (q.period.isNotEmpty()) child.put("background_selector",
            inner("month", "2026年", listOf(item("date_202611", "11月", q.period == "date_202611"),
                item("date_202612", "12月", q.period == "date_202612"))))
        if (q.filter.isNotEmpty()) child.put("panel_selector",
            inner("painting_style", "画风", listOf(item(q.filter, "3D", true))))
        val group = item(q.group, "分区", true).put("sub_cell_selector", outer(listOf(child)))
        val entry = JSONObject().put("series_id", "7712345678901234567").put("title", "测试短剧")
            .put("content_type", type).put("score", "8.0").put("episode_cnt", if (q.isReservation) 0 else 32)
            .put("rec_text_item", JSONObject().put("RecommendText", metric))
            .put("secondary_info_list", JSONArray().put(
                JSONObject().put("content", if (q.isReservation) "预计1月上线" else "评分9.0")))
        if (q.isReservation) entry.put("subscribe_item", JSONObject().put("item_id", 0).put("item_type", 0))
        val view = JSONObject().put("cell_selector", outer(listOf(group)))
            .put("cell_data", JSONArray().put(JSONObject().put("video_data", JSONArray().put(entry))))
        return JSONObject().put("cell_view", view).put("has_more", true).put("next_offset", 10)
            .put("session_id", "sample-session").put("rank_version", "1234")
    }

    @Test fun everyKnownBoardUsesTheGroupAndIdentifierItBelongsTo() {
        val known = RankCatalog.initial
        assertEquals(listOf(8, 2, 6, 8, 8), known.groups.map { it.boards.size })
        val keys = mutableSetOf<String>()
        for (g in known.groups) for (b in g.boards) {
            val query = RankQuery(g.id, b.id)
            val args = RankFeed.arguments(query, 0, "", "")
            assertEquals(g.id, args["selected_items"])
            assertEquals(b.id, args["sub_selected_items"])
            assertTrue(keys.add(query.cacheKey))
            val type = when {
                query.isReservation && g.id == "human" -> 1002
                query.isReservation -> 1007
                g.id == "human" -> 1
                else -> 1004
            }
            val page = RankFeed.parse(data(query, type), query)
            assertEquals(query, page.rankPage?.query)
            assertEquals(query.isReservation, page.items.single().rankReservation != null)
        }
    }

    @Test fun liveCatalogAcceptsNewBoardsAndDoesNotInventHiddenEntries() {
        val q = RankQuery("new_channel", "fresh_board")
        val page = RankFeed.parse(data(q), q)
        val board = requireNotNull(page.rankPage?.catalog).groups.single().boards.single()
        assertEquals(q.board, board.id)
        assertEquals("今日榜", board.label)
        assertEquals("229万收藏", page.items.single().rankMetric)
        assertEquals("9.0", page.items.single().ratingText)
        assertEquals(2_290_000L, page.items.single().collectCount)
    }

    @Test fun firstPageAndNextPageKeepSameMonthFilterSessionAndVersion() {
        val q = RankQuery("all", "ranklist_followed", "date_202611", "style_1685")
        val first = RankFeed.parse(data(q), q.copy(period = ""))
        val ctx = requireNotNull(first.rankPage)
        assertEquals(q, ctx.query)
        assertEquals("2026-11", ctx.catalog?.board(q)?.periodLabel(q.period))
        assertEquals("3D", ctx.catalog?.board(q)?.filterLabel(q.filter))
        val args = RankFeed.arguments(ctx.query, first.nextOffset, first.sessionId, ctx.version)
        assertEquals("26", args["tab_type"])
        assertEquals("date_202611", args["background_selected_items"])
        assertEquals(q.filter, args["panel_selected_items"])
        assertEquals("1234", args["rank_version"])
        assertEquals("sample-session", args["session_id"])
        assertEquals("10", args["offset"])
        val response = data(q).put("has_more", false).put("next_offset", 20)
        response.getJSONObject("cell_view").remove("cell_selector")
        val next = RankFeed.parse(response, q, page = 2, offset = 10)
        val merged = FeedPagingPolicy.mergeInitialPage(first, next)
        assertFalse(merged.hasMore)
        assertEquals(1, merged.items.size)
        assertEquals(ctx.catalog, merged.rankPage?.catalog)
        assertNotEquals(q.cacheKey, q.copy(period = "date_202612").cacheKey)
        assertNotEquals(q.cacheKey, q.copy(filter = "").cacheKey)
    }

    @Test fun wrongGroupBoardMonthOrFilterIsNotShownUnderRequestedTitle() {
        val q = RankQuery("all", "ranklist_followed", "date_202612", "style_1685")
        val reply = data(q)
        for (wrong in listOf(q.copy(group = "human"), q.copy(board = "other"),
            q.copy(period = "date_202611"), q.copy(filter = "gender_male"), q.copy(filter = ""))) {
            assertThrows(RankUnavailable::class.java) { RankFeed.parse(reply, wrong) }
        }
        assertThrows(IllegalArgumentException::class.java) { RankQuery(filter = "x&extra=1") }
    }

    @Test fun previewOpensReservationAndEmptyPageDoesNotSpin() {
        val q = RankQuery("human", "human_subscribe")
        val reply = data(q, 1002, "11万期待")
        val entry = RankFeed.parse(reply, q).items.single()
        assertEquals("11万期待", entry.rankMetric)
        assertEquals(entry.id, entry.rankReservation?.itemId)
        assertEquals("预计1月上线", entry.rankReservation?.hint)
        reply.getJSONObject("cell_view").remove("cell_data")
        val empty = RankFeed.parse(reply, q)
        assertTrue(empty.items.isEmpty())
        assertFalse(empty.hasMore)
    }

    @Test fun switchingSectionKeepsLabelOnlyWhenSupportedAndClearsOldFilters() {
        val root = RankCatalog.initial
        val selected = requireNotNull(root.board(RankQuery(board = "ranklist_followed")))
        assertEquals(RankQuery("human", "human_followed"), root.group("human")!!.choose(selected))
        assertEquals(RankQuery("series_album", "series_album_hot_sc"), root.group("series_album")!!.choose(selected))
    }

    @Test fun switchingBackToAllTimeRestoresItsOwnOptions() {
        val query = RankQuery("all", "ranklist_followed", filter = "style_1685")
        val all = requireNotNull(RankFeed.parse(data(query), query).rankPage?.catalog?.board(query))
        val monthly = RankCatalog.initial
        assertNull(monthly.board(query)?.filterLabel(query.filter))
        assertEquals("3D", monthly.restoreBoard(query, all).board(query)?.filterLabel(query.filter))
        assertEquals(monthly, monthly.restoreBoard(RankQuery(), all))
    }
}
