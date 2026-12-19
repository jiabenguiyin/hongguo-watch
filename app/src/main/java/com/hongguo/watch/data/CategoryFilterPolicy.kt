package com.hongguo.watch.data

import com.hongguo.watch.data.model.CategorySelectorGroup
import com.hongguo.watch.data.model.CategorySelectorOption
import com.hongguo.watch.upstream.objects
import com.hongguo.watch.upstream.str
import org.json.JSONObject

/**
 * 分类落地页多维筛选策略（支持真人剧 / 漫剧 / AI剧各场景独立维度，如漫剧专属画风：3D漫 / 2D漫 / 表情包）。
 * 纯 JVM 实现，便于单测验证协议映射、场景隔离与筛选摘要。
 */
object CategoryFilterPolicy {
    const val KEY_GENRE = "genre"
    const val KEY_ART_STYLE = "category_dim_art_style"
    const val KEY_THEME = "category_dim_theme"
    const val KEY_ROLE = "category_dim_role"
    const val KEY_EPOCH = "category_dim_epoch"
    const val KEY_SORT = "sort"
    const val KEY_CONTENT_TYPE = "content_type"
    const val KEY_UPDATE_STATUS = "update_status"
    const val KEY_GENDER = "gender"
    const val KEY_ONLINE_TIME = "online_time"

    const val SCENE_DEFAULT = "default"
    const val SCENE_COMIC = "comic_series"
    const val SCENE_AI = "ai_series"

    /** 上游 `category/landpage/v` `select_items` 全量键集合。 */
    val SELECTOR_KEYS: List<String> = listOf(
        KEY_GENRE,
        KEY_ART_STYLE,
        KEY_THEME,
        KEY_ROLE,
        KEY_EPOCH,
        KEY_SORT,
        KEY_CONTENT_TYPE,
        KEY_UPDATE_STATUS,
        KEY_GENDER,
        KEY_ONLINE_TIME,
    )

    private val SELECTOR_ID = Regex("^[a-zA-Z0-9_-]{1,80}$")

    /** 手表筛选面板内的分组显示顺序：高区分度、少选项维度放前，长维度放后。 */
    private val SHEET_ORDER: List<String> = listOf(
        KEY_ART_STYLE,
        KEY_SORT,
        KEY_GENDER,
        KEY_UPDATE_STATUS,
        KEY_ONLINE_TIME,
        KEY_THEME,
        KEY_EPOCH,
        KEY_ROLE,
        KEY_CONTENT_TYPE,
    )

    private val FALLBACK_LABELS: Map<String, String> = mapOf(
        KEY_GENRE to "类型",
        KEY_ART_STYLE to "画风",
        KEY_THEME to "题材",
        KEY_ROLE to "角色",
        KEY_EPOCH to "年代",
        KEY_SORT to "排序",
        KEY_CONTENT_TYPE to "形式",
        KEY_UPDATE_STATUS to "状态",
        KEY_GENDER to "频道",
        KEY_ONLINE_TIME to "上新",
    )

    private val MAX_OPTIONS_PER_GROUP: Map<String, Int> = mapOf(
        KEY_THEME to 24,
        KEY_EPOCH to 15,
        KEY_ROLE to 15,
    )

    fun reqSceneFor(filters: Map<String, String>): String = when (filters[KEY_GENRE]) {
        SCENE_COMIC -> SCENE_COMIC
        SCENE_AI -> SCENE_AI
        else -> SCENE_DEFAULT
    }

    fun isComicOrAiScene(filters: Map<String, String>): Boolean =
        reqSceneFor(filters) != SCENE_DEFAULT

    /** 解析服务端 `selector_rows` 为结构化筛选组。 */
    fun parseSelectorGroups(data: JSONObject): List<CategorySelectorGroup> {
        val rows = data.optJSONArray("selector_rows")?.objects().orEmpty()
        val parsed = LinkedHashMap<String, CategorySelectorGroup>()
        for (row in rows) {
            val key = row.str("type")
            if (key !in SELECTOR_KEYS) continue
            val rawLabel = row.str("row_name").trim().removePrefix("全部").trim()
            val label = when {
                key == KEY_SORT -> FALLBACK_LABELS.getValue(KEY_SORT)
                rawLabel.isNotBlank() && rawLabel != "推荐" -> rawLabel
                else -> FALLBACK_LABELS[key] ?: key
            }
            val limit = MAX_OPTIONS_PER_GROUP[key] ?: 24
            val seen = HashSet<String>()
            val options = mutableListOf<CategorySelectorOption>()
            for (opt in row.optJSONArray("items")?.objects().orEmpty()) {
                val sid = opt.str("selector_item_id")
                val name = opt.str("show_name").trim()
                if (!SELECTOR_ID.matches(sid) || name.isBlank() || name.length > 40) continue
                if (!seen.add(sid)) continue
                options += CategorySelectorOption(id = sid, label = name)
                if (options.size >= limit) break
            }
            if (options.isNotEmpty() && !parsed.containsKey(key)) {
                parsed[key] = CategorySelectorGroup(key = key, label = label, options = options)
            }
        }
        val ordered = mutableListOf<CategorySelectorGroup>()
        for (key in SHEET_ORDER) {
            parsed[key]?.let { ordered += it }
        }
        parsed.values.forEach { group ->
            if (group.key !in SHEET_ORDER && group.key != KEY_GENRE) {
                ordered += group
            }
        }
        parsed[KEY_GENRE]?.let { ordered.add(0, it) }
        return ordered
    }

    /** 筛选弹窗可见维度：排除顶部分类芯片已锁定的 `genre` 或具体题材维度。 */
    fun visibleGroupsForSheet(
        baseFilters: Map<String, String>,
        groups: List<CategorySelectorGroup>,
    ): List<CategorySelectorGroup> {
        val lockedKeys = buildSet {
            add(KEY_GENRE)
            baseFilters.forEach { (k, v) ->
                if (v.isNotBlank()) add(k)
            }
        }
        return groups.filter { group ->
            group.key !in lockedKeys && group.options.isNotEmpty()
        }
    }

    /** 合并顶部基础分类过滤条件与用户在筛选面板选择的附加维度。 */
    fun mergeFilters(
        base: Map<String, String>,
        extra: Map<String, String>,
    ): Map<String, String> = linkedMapOf<String, String>().apply {
        base.forEach { (k, v) ->
            val clean = v.trim()
            if (k in SELECTOR_KEYS && clean.isNotEmpty()) put(k, clean)
        }
        extra.forEach { (k, v) ->
            val clean = v.trim()
            if (k in SELECTOR_KEYS && k != KEY_GENRE && k !in base && clean.isNotEmpty()) {
                put(k, clean)
            }
        }
    }

    /** 校验并清理当前场景不再合法的附加筛选项（不同场景下 cate_* 编号独立）。 */
    fun sanitizeExtraFilters(
        base: Map<String, String>,
        extra: Map<String, String>,
        groups: List<CategorySelectorGroup>,
    ): Map<String, String> {
        if (extra.isEmpty()) return emptyMap()
        val allowed = visibleGroupsForSheet(base, groups).associateBy { it.key }
        if (allowed.isEmpty()) {
            return extra.filter { (k, v) ->
                k in SELECTOR_KEYS && k != KEY_GENRE && k !in base && v.isNotBlank()
            }
        }
        return linkedMapOf<String, String>().apply {
            extra.forEach { (k, v) ->
                val group = allowed[k] ?: return@forEach
                if (group.options.any { it.id == v }) {
                    put(k, v)
                }
            }
        }
    }

    fun activeCount(extra: Map<String, String>): Int =
        extra.values.count { it.isNotBlank() }

    /** 把已选附加条件翻译为简短中文摘要，如「3D漫 · 最高热度」。 */
    fun summaryLabel(
        extra: Map<String, String>,
        groups: List<CategorySelectorGroup>,
    ): String {
        if (extra.isEmpty()) return ""
        val groupMap = groups.associateBy { it.key }
        val labels = mutableListOf<String>()
        for (key in SHEET_ORDER) {
            val value = extra[key]?.takeIf { it.isNotBlank() } ?: continue
            val optionLabel = groupMap[key]?.options?.firstOrNull { it.id == value }?.label
            if (!optionLabel.isNullOrBlank()) labels += optionLabel
        }
        return labels.joinToString(" · ")
    }

    /** 生成带附加筛选状态的缓存键，避免覆盖默认未筛选缓存。 */
    fun memoryCategoryKey(categoryId: String, extra: Map<String, String>): String {
        val clean = extra.entries
            .filter { it.key.isNotBlank() && it.value.isNotBlank() }
            .sortedBy { it.key }
        if (clean.isEmpty()) return categoryId
        val suffix = clean.joinToString("&") { "${it.key}=${it.value}" }
        return "$categoryId|$suffix"
    }
}
