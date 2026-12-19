package com.hongguo.watch.data

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CategoryFilterPolicyTest {
    private fun sampleComicPayload(): JSONObject = JSONObject().put(
        "selector_rows",
        JSONArray()
            .put(
                JSONObject()
                    .put("type", "genre")
                    .put("row_name", "")
                    .put(
                        "items",
                        JSONArray()
                            .put(JSONObject().put("selector_item_id", "short_play").put("show_name", "真人剧"))
                            .put(JSONObject().put("selector_item_id", "comic_series").put("show_name", "漫剧"))
                            .put(JSONObject().put("selector_item_id", "ai_series").put("show_name", "AI剧")),
                    ),
            )
            .put(
                JSONObject()
                    .put("type", "category_dim_art_style")
                    .put("row_name", "全部画风")
                    .put(
                        "items",
                        JSONArray()
                            .put(JSONObject().put("selector_item_id", "cate_5415").put("show_name", "3D漫"))
                            .put(JSONObject().put("selector_item_id", "cate_5416").put("show_name", "2D漫"))
                            .put(JSONObject().put("selector_item_id", "cate_5417").put("show_name", "表情包")),
                    ),
            )
            .put(
                JSONObject()
                    .put("type", "category_dim_theme")
                    .put("row_name", "全部题材")
                    .put(
                        "items",
                        JSONArray()
                            .put(JSONObject().put("selector_item_id", "cate_9281").put("show_name", "动作"))
                            .put(JSONObject().put("selector_item_id", "cate_5876").put("show_name", "爱情"))
                            .put(JSONObject().put("selector_item_id", "cate_5876").put("show_name", "重复爱情")),
                    ),
            )
            .put(
                JSONObject()
                    .put("type", "sort")
                    .put("row_name", "全部推荐")
                    .put(
                        "items",
                        JSONArray()
                            .put(JSONObject().put("selector_item_id", "online_time").put("show_name", "最新上架"))
                            .put(JSONObject().put("selector_item_id", "hot_score").put("show_name", "最高热度")),
                    ),
            )
            .put(
                JSONObject()
                    .put("type", "update_status")
                    .put("row_name", "")
                    .put(
                        "items",
                        JSONArray()
                            .put(JSONObject().put("selector_item_id", "update_status_1").put("show_name", "系列完结"))
                            .put(JSONObject().put("selector_item_id", "update_status_3").put("show_name", "连载中")),
                    ),
            ),
    )

    @Test
    fun reqSceneRoutesComicAndAiCorrectly() {
        assertEquals("comic_series", CategoryFilterPolicy.reqSceneFor(mapOf("genre" to "comic_series")))
        assertEquals("ai_series", CategoryFilterPolicy.reqSceneFor(mapOf("genre" to "ai_series")))
        assertEquals("default", CategoryFilterPolicy.reqSceneFor(mapOf("genre" to "short_play")))
        assertEquals("default", CategoryFilterPolicy.reqSceneFor(emptyMap()))
        assertTrue(CategoryFilterPolicy.isComicOrAiScene(mapOf("genre" to "comic_series")))
        assertFalse(CategoryFilterPolicy.isComicOrAiScene(mapOf("genre" to "short_play")))
    }

    @Test
    fun parseSelectorGroupsExtractsArtStyleAndOrdersGroups() {
        val groups = CategoryFilterPolicy.parseSelectorGroups(sampleComicPayload())
        assertEquals(
            listOf("genre", "category_dim_art_style", "sort", "update_status", "category_dim_theme"),
            groups.map { it.key },
        )
        val artStyle = groups.first { it.key == "category_dim_art_style" }
        assertEquals("画风", artStyle.label)
        assertEquals(listOf("3D漫", "2D漫", "表情包"), artStyle.options.map { it.label })
        assertEquals("排序", groups.first { it.key == "sort" }.label)
        assertEquals("题材", groups.first { it.key == "category_dim_theme" }.label)

        // Deduplicates identical selector_item_id
        val theme = groups.first { it.key == "category_dim_theme" }
        assertEquals(2, theme.options.size)
    }

    @Test
    fun visibleGroupsHidesLockedBaseDimensions() {
        val groups = CategoryFilterPolicy.parseSelectorGroups(sampleComicPayload())
        val forComicGenre = CategoryFilterPolicy.visibleGroupsForSheet(
            baseFilters = mapOf("genre" to "comic_series"),
            groups = groups,
        )
        assertFalse(forComicGenre.any { it.key == "genre" })
        assertTrue(forComicGenre.any { it.key == "category_dim_art_style" })
        assertTrue(forComicGenre.any { it.key == "category_dim_theme" })

        val forThemeChip = CategoryFilterPolicy.visibleGroupsForSheet(
            baseFilters = mapOf("category_dim_theme" to "cate_5876"),
            groups = groups,
        )
        assertFalse(forThemeChip.any { it.key == "genre" })
        assertFalse(forThemeChip.any { it.key == "category_dim_theme" })
        assertTrue(forThemeChip.any { it.key == "sort" })
    }

    @Test
    fun sanitizeDropsCrossSceneInvalidIdsAndBuildsSummary() {
        val groups = CategoryFilterPolicy.parseSelectorGroups(sampleComicPayload())
        val base = mapOf("genre" to "comic_series")
        val sanitized = CategoryFilterPolicy.sanitizeExtraFilters(
            base = base,
            extra = mapOf(
                "category_dim_art_style" to "cate_5415",
                "sort" to "hot_score",
                "category_dim_theme" to "cate_99999_stale",
                "genre" to "ai_series",
            ),
            groups = groups,
        )
        assertEquals(
            mapOf("category_dim_art_style" to "cate_5415", "sort" to "hot_score"),
            sanitized,
        )
        assertEquals(2, CategoryFilterPolicy.activeCount(sanitized))
        assertEquals("3D漫 · 最高热度", CategoryFilterPolicy.summaryLabel(sanitized, groups))

        val merged = CategoryFilterPolicy.mergeFilters(base, sanitized)
        assertEquals(
            mapOf(
                "genre" to "comic_series",
                "category_dim_art_style" to "cate_5415",
                "sort" to "hot_score",
            ),
            merged,
        )
        assertEquals(
            "genre:comic_series|category_dim_art_style=cate_5415&sort=hot_score",
            CategoryFilterPolicy.memoryCategoryKey("genre:comic_series", sanitized),
        )
        assertEquals(
            "genre:comic_series",
            CategoryFilterPolicy.memoryCategoryKey("genre:comic_series", emptyMap()),
        )
    }
}
