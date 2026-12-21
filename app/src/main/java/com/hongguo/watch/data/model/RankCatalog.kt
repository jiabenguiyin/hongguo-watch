package com.hongguo.watch.data.model

/** IDs are opaque. In particular, the same label in two groups can use different keys. */
data class RankQuery(
    val group: String = "all",
    val board: String = "ranklist_hot_play_sc",
    val period: String = "",
    val filter: String = "",
) {
    init {
        require(validId(group) && validId(board))
        require(period.isEmpty() || validId(period))
        require(filter.isEmpty() || validId(filter))
    }

    val cacheKey: String get() = listOf("rank", group, board, period, filter).joinToString(":")
    val isReservation: Boolean get() = board.endsWith("_subscribe")

    companion object {
        private val idPattern = Regex("[A-Za-z0-9_-]{1,80}")
        internal fun validId(value: String) = idPattern.matches(value)
    }
}

data class RankBoard(
    val id: String,
    val label: String,
    val description: String = "",
    val periods: List<CategorySelectorGroup> = emptyList(),
    val filters: List<CategorySelectorGroup> = emptyList(),
) {
    fun filterLabel(id: String): String? = filters.firstNotNullOfOrNull { group ->
        group.options.firstOrNull { it.id == id }?.label
    }

    fun periodLabel(id: String): String? = periods.firstNotNullOfOrNull { group ->
        group.options.firstOrNull { it.id == id }?.label
    }
}

data class RankGroup(val id: String, val label: String, val boards: List<RankBoard>) {
    fun choose(current: RankBoard): RankQuery {
        // Keep the type across sections when the new section actually offers it.
        val board = boards.firstOrNull { it.label == current.label } ?: boards.first()
        return RankQuery(id, board.id)
    }
}

data class RankCatalog(val groups: List<RankGroup>) {
    fun group(id: String): RankGroup? = groups.firstOrNull { it.id == id }
    fun board(query: RankQuery): RankBoard? = group(query.group)?.boards?.firstOrNull { it.id == query.board }

    /** Monthly and all-time boards may offer different filters even with the same board ID. */
    fun restoreBoard(query: RankQuery, board: RankBoard): RankCatalog {
        if (board.id != query.board) return this
        return copy(groups = groups.map { group ->
            if (group.id != query.group) group else group.copy(
                boards = group.boards.map { if (it.id == query.board) board else it },
            )
        })
    }



    companion object {
        /** Usable before the first request. Names, explanations, filters and new boards come from cell_selector. */
        val initial by lazy {
            fun group(id: String, title: String, vararg entries: Pair<String, String>) =
                RankGroup(id, title, entries.map { (key, label) -> RankBoard(key, label) })
            fun dramaGroup(id: String, title: String) = group(
                id, title,
                id + "_hot_sc" to "推荐榜", id + "_hot_play" to "热播榜",
                id + "_prestige" to "臻果榜", id + "_new_rank" to "新剧榜",
                id + "_subscribe" to "预约榜", id + "_hot_search" to "热搜榜",
                id + "_must_watch" to "必看榜", id + "_followed" to "收藏榜",
            )
            RankCatalog(
                listOf(
                    group(
                        "all", "全部",
                        "ranklist_hot_sc" to "推荐榜", "ranklist_hot_play_sc" to "热播榜",
                        "ranklist_prestige" to "臻果榜", "ranklist_new_rank_sc" to "新剧榜",
                        "ranklist_hot_search_sc" to "热搜榜", "ranklist_chase_update" to "追更榜",
                        "ranklist_must_watch" to "必看榜", "ranklist_followed" to "收藏榜",
                    ),
                    group(
                        "series_album", "系列剧",
                        "series_album_hot_sc" to "推荐榜", "series_album_new_rank" to "新季榜",
                    ),
                    group(
                        "comic_series_rank", "漫剧",
                        "comic_series_hot_rank" to "推荐榜", "comic_series_hot_play" to "热播榜",
                        "comic_series_prestige" to "臻果榜", "comic_series_new_rank" to "新剧榜",
                        "comic_series_subscribe" to "预约榜", "comic_series_hot_search" to "热搜榜",
                    ),
                    dramaGroup("human", "真人剧"),
                    dramaGroup("ai_playlet", "AI剧"),
                ),
            )
        }
    }
}

/** Keep a period and rank version fixed while paging. The large directory is needed only once. */
data class RankPage(
    val query: RankQuery,
    val version: String,
    val catalog: RankCatalog? = null,
)

data class RankReservation(
    val itemId: String,
    val itemType: Int?,
    val hint: String,
)
