package com.hongguo.watch.data

import com.hongguo.watch.data.model.CatalogPage
import com.hongguo.watch.data.model.CategorySelectorGroup
import com.hongguo.watch.data.model.CategorySelectorOption
import com.hongguo.watch.data.model.RankBoard
import com.hongguo.watch.data.model.RankCatalog
import com.hongguo.watch.data.model.RankGroup
import com.hongguo.watch.data.model.RankPage
import com.hongguo.watch.data.model.RankQuery
import com.hongguo.watch.data.model.RankReservation
import com.hongguo.watch.data.model.Series
import com.hongguo.watch.upstream.objects
import com.hongguo.watch.upstream.str
import org.json.JSONArray
import org.json.JSONObject

/** The landing page and its continuations share the same tab, selectors and rank version. */
internal object RankFeed {
    const val PATH = "/reading/bookapi/bookmall/cell/change/v1/"
    const val ALTERNATE_PATH = "/reading/bookapi/bookmall/cell/change/v"
    private val seriesId = Regex("[1-9][0-9]{5,29}")
    private val month = Regex("date_([0-9]{4})(0[1-9]|1[0-2])")

    fun arguments(
        query: RankQuery,
        offset: Int,
        sessionId: String,
        version: String,
    ): Map<String, String> {
        require(offset in 0..1_000_000)
        return linkedMapOf(
            "tab_type" to "26",
            "client_req_type" to "2",
            "client_template" to "2",
            "cell_id" to "7470092475068071998",
            "selected_items" to query.group,
            "sub_selected_items" to query.board,
            "background_selected_items" to query.period,
            "panel_selected_items" to query.filter,
            "offset" to offset.toString(),
            "unlimited_selector_change_type" to if (offset == 0) "2" else "1",
        ).apply {
            if (offset > 0 && sessionId.isNotBlank()) put("session_id", sessionId)
            if (offset > 0 && version.isNotBlank()) put("rank_version", version)
        }
    }

    private fun JSONObject.children() = optJSONObject("outer_row")?.optJSONArray("items")?.objects().orEmpty()
    private fun JSONObject.id() = str("selector_item_id")
    private fun JSONObject.label() = str("show_name").take(40)
    private fun JSONObject.selected() = optBoolean("is_selected", false)
    private fun JSONObject.innerRows() = optJSONArray("inner_rows")?.objects().orEmpty()
    private fun JSONObject.selectedOption() = innerRows().firstNotNullOfOrNull { row ->
        row.optJSONArray("items")?.objects()?.firstOrNull { it.selected() }?.id()
    }

    private fun options(selector: JSONObject?, dates: Boolean): List<CategorySelectorGroup> =
        selector?.innerRows().orEmpty().mapNotNull { row ->
            val items = row.optJSONArray("items")?.objects().orEmpty().mapNotNull item@{ item ->
                val id = item.id()
                if (!(id.isEmpty() && !dates) && !RankQuery.validId(id)) return@item null
                val label = if (dates) {
                    month.matchEntire(id)?.let { it.groupValues[1] + "-" + it.groupValues[2] }
                        ?: item.label().ifEmpty { item.str("outer_text").take(40) }
                } else item.label()
                if (label.isBlank()) return@item null
                CategorySelectorOption(id, label)
            }.distinctBy { it.id }
            if (items.isEmpty()) return@mapNotNull null
            CategorySelectorGroup(row.str("type"), row.str("row_name").take(24), items)
        }

    private fun directory(groups: List<JSONObject>): RankCatalog {
        val parsed = groups.mapNotNull { group ->
            if (!RankQuery.validId(group.id()) || group.label().isEmpty()) return@mapNotNull null
            val boards = group.optJSONObject("sub_cell_selector")?.children().orEmpty().mapNotNull board@{ board ->
                if (!RankQuery.validId(board.id()) || board.label().isEmpty()) return@board null
                RankBoard(
                    board.id(), board.label(), board.str("sub_title").take(160),
                    options(board.optJSONObject("background_selector"), dates = true),
                    options(board.optJSONObject("panel_selector"), dates = false),
                )
            }.distinctBy { it.id }
            if (boards.isEmpty()) return@mapNotNull null
            RankGroup(group.id(), group.label(), boards)
        }.distinctBy { it.id }
        return RankCatalog(parsed)
    }

    fun parse(
        data: JSONObject,
        query: RankQuery,
        page: Int = 1,
        offset: Int = 0,
        sessionId: String = "",
        version: String = "",
    ): CatalogPage {
        val view = checkNotNull(data.optJSONObject("cell_view")) { "榜单结构异常" }
        val groups = view.optJSONObject("cell_selector")?.children().orEmpty()
        val current = groups.firstOrNull { it.selected() }
        val board = current?.optJSONObject("sub_cell_selector")?.children()?.firstOrNull { it.selected() }
        val period = board?.optJSONObject("background_selector")?.selectedOption()
        val filter = board?.optJSONObject("panel_selector")?.selectedOption()
        // A removed selector can silently return the default feed. Never put it under another name.
        if (offset == 0 || groups.isNotEmpty()) {
            if (current?.id() != query.group || board?.id() != query.board ||
                (query.period.isNotEmpty() && query.period != period) || query.filter != filter.orEmpty()
            ) throw RankUnavailable()
        }
        val resolved = query.copy(period = period ?: query.period)
        val catalog = if (page == 1 && groups.isNotEmpty()) directory(groups) else null
        val cells = view.optJSONArray("cell_data")?.objects().orEmpty()
        val rows = cells.flatMap { cell ->
            when (val videos = cell.opt("video_data")) {
                is JSONArray -> videos.objects()
                is JSONObject -> listOf(videos)
                else -> emptyList()
            }
        }
        val items = rows.mapNotNull { parseRow(it.optJSONObject("video_detail") ?: it, query) }.distinctBy { it.id }
        check(items.isNotEmpty() || cells.isEmpty()) { "榜单没有可识别的剧集" }
        val next = data.optInt("next_offset", view.optInt("next_offset", offset + rows.size))
        val more = data.optBoolean("has_more", view.optBoolean("has_more", next > offset))
        val rankVersion = data.str("rank_version").ifEmpty { view.str("rank_version") }.ifEmpty { version }
        return CatalogPage(
            items, page = page,
            hasMore = page < 50 && more && next > offset && items.isNotEmpty(),
            nextOffset = next.coerceAtLeast(offset),
            sessionId = data.str("session_id").ifEmpty { view.str("session_id") }.ifEmpty { sessionId },
            rankPage = RankPage(resolved, rankVersion, catalog),
        )
    }

    private fun parseRow(row: JSONObject, query: RankQuery): Series? {
        val id = row.str("series_id").ifEmpty { row.str("book_id") }
        val title = row.str("series_title").ifEmpty { row.str("title") }.ifEmpty { row.str("book_name") }
        if (!seriesId.matches(id) || title.isBlank()) return null
        val type = row.optInt("content_type", -1)
        val subscriber = row.optJSONObject("subscribe_item")
        val isPreview = type == 1002 || type == 1007 || (subscriber != null && row.optInt("episode_cnt") == 0)
        if (isPreview && !query.isReservation) return null
        if (!isPreview) {
            when (query.group) {
                "human" -> if (type != 1) return null
                "comic_series_rank", "ai_playlet" -> if (type != 1004) return null
                else -> if (type != 1 && type != 1004) return null
            }
        }
        val secondary = row.optJSONArray("secondary_info_list")?.objects().orEmpty()
            .map { it.str("content") }.filter { it.isNotBlank() && it.length <= 48 }
        val genres = row.optJSONArray("sub_title_list")?.objects().orEmpty()
            .filter { it.optInt("data_type") == 3 || it.optInt("data_type") == 32 }
            .map { it.str("content") }.filter { it.isNotEmpty() && it.length <= 12 }
        val metric = row.optJSONObject("rec_text_item")?.let {
            it.str("RecommendText").ifEmpty { it.str("recommend_text") }
        }.orEmpty().take(32)
        val collect = (listOf(metric) + secondary).firstOrNull { it.contains("收藏") }
        val rating = secondary.firstOrNull { it.startsWith("评分") }?.removePrefix("评分")
            ?: metric.takeIf { it.endsWith("分") }?.removeSuffix("分").orEmpty()
        val reservation = if (isPreview) {
            val itemId = subscriber?.str("item_id")?.takeIf { seriesId.matches(it) } ?: id
            val hint = secondary.filter { it.contains("上线") || it.contains("期待") || it.contains("预约") }
                .joinToString(" · ")
            RankReservation(itemId, subscriber?.optInt("item_type")?.takeIf { it > 0 }, hint)
        } else null
        return Series(
            id = id, title = title,
            cover = CoverUrls.normalize(row.str("cover").ifEmpty { row.str("series_cover") }
                .ifEmpty { row.str("cover_url") }.ifEmpty { row.str("thumb_url") }),
            description = row.str("series_intro").ifEmpty { row.str("video_desc") }.ifEmpty { row.str("sub_title") },
            episodeCount = row.optInt("episode_cnt").coerceAtLeast(0),
            tags = (listOfNotNull(collect) + genres).distinct().take(3),
            collectCount = CollectCountParser.parse(row).takeIf { it > 0 }
                ?: collect?.let { ChaseUpdatePolicy.parseCollectCountLabel(it) } ?: 0L,
            ratingText = rating,
            rankMetric = metric.ifEmpty { secondary.firstOrNull().orEmpty() },
            rankReservation = reservation,
        )
    }
}

internal class RankUnavailable : IllegalStateException("红果暂未提供所选榜单或筛选条件")
