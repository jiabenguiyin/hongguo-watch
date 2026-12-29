// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.data.redfruit

import com.hongguo.watch.data.Audience
import com.hongguo.watch.data.InterestGroup
import com.hongguo.watch.data.ViewingInterests
import org.json.JSONArray
import org.json.JSONObject

/** The API mixes selected tags with candidates. Never treat the whole catalogue as likes. */
internal object CloudViewingInterests {
    val query = mapOf("scene" to "1", "content_type" to "category", "enable_preference_v709" to "true")

    private const val CATEGORY_V2 = "category_v2"

    /** The read selector is always category. The three-section editor has a different write contract. */
    fun usesCategoryV2(data: JSONObject): Boolean {
        val groups = data.optJSONArray("common_data_list") ?: return false
        return (0 until groups.length()).any { groups.optJSONObject(it)?.optString("content_type") == CATEGORY_V2 }
    }

    fun options(data: JSONObject): Map<InterestGroup, List<String>> {
        if (!usesCategoryV2(data)) return emptyMap()
        val sections = data.optJSONArray("common_data_list") ?: return emptyMap()
        val out = linkedMapOf<InterestGroup, MutableList<String>>()
        val seen = mutableSetOf<String>()
        for (n in 0 until minOf(sections.length(), 12)) {
            val section = sections.optJSONObject(n) ?: continue
            if (section.optString("content_type") != CATEGORY_V2) continue
            val items = section.optJSONArray("content") ?: continue
            val title = section.optString("title")
            for (i in 0 until minOf(items.length(), 128)) {
                val text = (items.optJSONObject(i)?.opt("content") as? String)?.trim() ?: continue
                if (!ViewingInterests.validLabel(text) || !seen.add(text)) continue
                out.getOrPut(InterestGroup.of(text, title)) { mutableListOf() }.add(text)
            }
        }
        return out
    }

    /** Only use option IDs supplied by this account's most recent read. */
    fun contentBody(data: JSONObject, target: ViewingInterests): JSONObject {
        val v2 = usesCategoryV2(data)
        val options = linkedMapOf<String, JSONObject>()
        val selected = mutableSetOf<String>()
        val rejected = mutableSetOf<String>()
        fun collect(section: JSONObject?) {
            if (v2 && section?.optString("content_type") == "category") return
            val rows = section?.optJSONArray("content")
            if (v2 && (rows == null || section.optString("content_type") != CATEGORY_V2)) {
                throw RedfruitCloudException("云端偏好分组已变更，请重新读取")
            }
            if (rows == null) return
            for (i in 0 until rows.length()) {
                val option = rows.optJSONObject(i)
                if (option == null) {
                    if (v2) throw RedfruitCloudException("云端偏好选项不完整，请重新读取")
                    continue
                }
                val label = (option.opt("content") as? String)?.trim().orEmpty()
                val status = option.opt("status")?.takeUnless { option.isNull("status") }?.toString()
                val marked = when {
                    status == "2" || status == "dislike" -> { rejected.add(label); true }
                    status == "1" || status == "like" || option.optBoolean("is_selected") ||
                        option.optInt("is_selected") == 1 -> { selected.add(label); true }
                    v2 && status != null && status != "0" && status != "not_set" ->
                        throw RedfruitCloudException("云端偏好状态已变更，请先在手机端核对")
                    else -> false
                }
                if (marked && !ViewingInterests.validLabel(label)) {
                    throw RedfruitCloudException("云端有暂不支持的偏好，请先在手机端调整")
                }
                if (label.isNotEmpty() && label !in options) options[label] = option
            }
        }
        data.optJSONArray("common_data_list")?.let { rows ->
            for (i in 0 until rows.length()) collect(rows.optJSONObject(i))
        }
        if (!v2) {
            collect(data.optJSONObject("common_data"))
            if (target.audience == Audience.BOYS) collect(data.optJSONObject("male_data"))
            if (target.audience == Audience.GIRLS) collect(data.optJSONObject("female_data"))
        }
        if (options.isEmpty()) throw RedfruitCloudException("未取得云端偏好选项")
        // Parsing caps the watch display. Never replace a larger, partially visible selection.
        if (selected.size > ViewingInterests.MAX_LABELS || rejected.size > ViewingInterests.MAX_LABELS) {
            throw RedfruitCloudException("云端偏好过多，请先在手机端调整")
        }
        if (target.labels.size > ViewingInterests.MAX_LABELS || target.labels.keys.any { it in target.avoided }) {
            throw RedfruitCloudException("偏好选项有冲突，请重新读取")
        }
        fun selection(labels: Set<String>, status: Int): JSONArray = JSONArray().apply {
            for (label in labels) {
                val item = options[label] ?: throw RedfruitCloudException("部分选项已更新，请重新读取偏好")
                val row = JSONObject().put("content", label)
                if (v2) {
                    // The v2 list itself represents the selection. Keep the option metadata
                    // as returned by the server, including optional / absent status.
                    if (!item.isNull("status")) row.put("status", item.get("status"))
                } else row.put("status", status)
                for (key in listOf("id", "recommend_group_id", "recommend_info", "description")) {
                    if (!item.isNull(key)) row.put(key, item.get(key))
                }
                put(row)
            }
        }
        val body = JSONObject().put("scene", 1)
            .put("content_type", if (v2) CATEGORY_V2 else "category")
            .put("content", selection(target.labels.keys, 1))
        if (!v2) body.put("black_content", selection(target.avoided, 2))
        return body
    }

    fun channelBody(audience: Audience?): JSONObject = JSONObject().put("scene", 1)
        .put("enable_preference_v709", true)
        .put("is_double_gender", audience == Audience.ALL)
        .put("gender", when (audience) { Audience.BOYS -> 1; Audience.GIRLS -> 0; else -> 2 })

    fun sameSelection(actual: ViewingInterests, expected: ViewingInterests): Boolean =
        actual.audience == expected.audience && actual.labels.keys == expected.labels.keys &&
            actual.avoided == expected.avoided

    fun parse(data: JSONObject, accountGender: Int?): ViewingInterests? {
        val audience = when {
            data.optBoolean("is_double_gender") || data.optInt("is_double_gender", 0) == 1 -> Audience.ALL
            (data.opt("gender")?.toString()?.toIntOrNull() ?: accountGender) == 1 -> Audience.BOYS
            (data.opt("gender")?.toString()?.toIntOrNull() ?: accountGender) == 0 -> Audience.GIRLS
            else -> null
        }
        val likes = linkedMapOf<String, InterestGroup>()
        val avoid = linkedSetOf<String>()
        var recognized = false
        fun tag(row: JSONObject, group: String, key: String, selectedFlag: Boolean = false) {
            val label = (row.opt(key) as? String)?.trim() ?: return
            if (!ViewingInterests.validLabel(label)) return
            val status = row.opt("status")?.toString()
            val selected = selectedFlag && (row.optBoolean("is_selected") || row.optInt("is_selected") == 1)
            when {
                status == "2" || status == "dislike" -> if (avoid.size < ViewingInterests.MAX_LABELS) avoid.add(label)
                selected || status == "1" || status == "like" ->
                    if (likes.size < ViewingInterests.MAX_LABELS) likes[label] = InterestGroup.of(label, group)
            }
        }
        fun group(section: JSONObject) {
            val rows = section.optJSONArray("content") ?: return
            recognized = true
            val type = section.optString("title") + section.optString("content_type")
            for (i in 0 until rows.length()) rows.optJSONObject(i)?.let { tag(it, type, "content", true) }
        }
        val v2 = usesCategoryV2(data)
        data.optJSONArray("common_data_list")?.let { groups ->
            for (i in 0 until groups.length()) {
                val section = groups.optJSONObject(i) ?: continue
                if (!v2 || section.optString("content_type") == CATEGORY_V2) group(section)
            }
        }
        // The v2 editor and legacy feeds can coexist. Do not import legacy candidates
        // into the editable set or write back tags from a different channel.
        if (v2) return if (recognized) ViewingInterests(audience, likes - avoid, avoid) else null
        data.optJSONObject("common_data")?.let(::group)
        if (audience == Audience.BOYS) data.optJSONObject("male_data")?.let(::group)
        if (audience == Audience.GIRLS) data.optJSONObject("female_data")?.let(::group)
        data.optJSONObject("genre_preference")?.optJSONArray("genres")?.let { rows ->
            recognized = true
            for (i in 0 until rows.length()) rows.optJSONObject(i)?.let { tag(it, "", "text", true) }
        }
        data.optJSONArray("preference_list")?.let { groups ->
            for (i in 0 until groups.length()) {
                val section = groups.optJSONObject(i) ?: continue
                val type = section.optString("preference_name") + section.optString("preference_key")
                if (listOf("题材", "主题", "角色", "时代", "theme", "role", "epoch").none(type::contains)) continue
                val rows = section.optJSONArray("option_list") ?: continue
                recognized = true
                for (j in 0 until rows.length()) rows.optJSONObject(j)?.let { tag(it, type, "content", true) }
            }
        }
        if (!recognized) return null
        return ViewingInterests(audience, likes - avoid, avoid)
    }
}
