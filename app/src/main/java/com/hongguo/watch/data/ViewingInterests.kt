// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.data

import com.hongguo.watch.data.model.Series
import org.json.JSONArray
import org.json.JSONObject

internal enum class Audience(val label: String) {
    BOYS("男生"), GIRLS("女生"), ALL("我都爱看"),
}

internal enum class InterestGroup(val title: String, val short: String, val filters: List<String>) {
    THEME("主题情节", "主题", listOf(
        "悬疑", "脑洞", "青春", "动作", "喜剧", "古言", "抗战", "仙侠", "玄幻", "奇幻", "现言", "年代爱情",
        "民国爱情", "志怪", "常胜", "谋略", "女性成长", "科幻", "法制", "刑侦", "求生", "武侠", "种田", "恐怖",
        "商战", "家国", "民国传奇",
    )),
    ROLE("角色设定", "角色", listOf(
        "系统", "医术", "星光", "甜蜜", "先婚后爱", "马甲", "特种兵", "青梅竹马", "萌宠", "破镜重圆",
        "一见钟情", "医生", "异能", "白月光", "大女主", "江湖", "身份互换", "家长里短", "玄学",
        "传承觉醒", "催泪", "小人物", "反套路主角", "强强联合", "致富", "双向救赎", "大男主", "方言",
        "另辟蹊径", "福宝", "业界精英",
    )),
    ERA("时代背景", "时代", listOf(
        "都市", "校园", "乡村", "年代", "职场", "民国", "架空", "现代", "古代", "宫廷", "荒岛",
    ));

    companion object {
        fun of(label: String, type: String = ""): InterestGroup = when {
            type.contains("role") || type.contains("角色") -> ROLE
            type.contains("epoch") || type.contains("时代") || type.contains("背景") -> ERA
            type.contains("theme") || type.contains("情节") || type.contains("题材") -> THEME
            else -> entries.firstOrNull { label in it.filters } ?: THEME
        }
    }
}

internal data class ViewingInterests(
    val audience: Audience? = null,
    val labels: Map<String, InterestGroup> = emptyMap(),
    val avoided: Set<String> = emptySet(),
) {
    val empty get() = audience == null && labels.isEmpty() && avoided.isEmpty()
    fun toggle(label: String, group: InterestGroup): ViewingInterests = when {
        label in labels -> copy(labels = labels - label)
        labels.size >= MAX_LABELS || !validLabel(label) -> this
        else -> copy(labels = labels + (label to group), avoided = avoided - label)
    }

    /** Replay only the edits made on this screen over a later read of the same account.
     * A slow initial read must neither wipe a draft nor erase unseen phone selections. */
    fun withEdits(base: ViewingInterests, draft: ViewingInterests): ViewingInterests {
        val added = draft.labels - base.labels.keys
        val removed = base.labels.keys - draft.labels.keys
        return copy(
            audience = if (draft.audience == base.audience) audience else draft.audience,
            labels = (labels - removed) + added,
            avoided = avoided - added.keys,
        )
    }

    fun encode(): String = JSONObject().apply {
        put("audience", audience?.name.orEmpty())
        put("labels", JSONArray().also { list ->
            labels.forEach { (name, group) -> list.put(JSONArray().put(name).put(group.name)) }
        })
        put("avoid", JSONArray(avoided.toList()))
    }.toString()

    /** Only rank already available shows on the device. No profile is added to a URL. */
    fun order(items: List<Series>): List<Series> {
        if (items.size < 2 || labels.isEmpty() && avoided.isEmpty() &&
            (audience == null || audience == Audience.ALL)
        ) return items
        return items.map { row ->
            val tags = row.tags.toSet()
            val text = row.title + " " + row.description.take(500) + " " + tags.joinToString(" ")
            fun matches(tag: String): Boolean = text.contains(tag) ||
                related[tag]?.any(text::contains) == true
            var score = when (audience) {
                Audience.BOYS -> if ("男频" in text || "男生向" in text || "大男主" in text) 2 else 0
                Audience.GIRLS -> if ("女频" in text || "女生向" in text || "大女主" in text) 2 else 0
                else -> 0
            }
            for (tag in labels.keys) score += when {
                tag in tags -> 8
                tag in row.title -> 6
                matches(tag) -> 3
                else -> 0
            }
            if (avoided.any(::matches)) score -= 1000
            row to score
        }.sortedByDescending { it.second }.map { it.first }
    }

    companion object {
        const val MAX_LABELS = 30
        private val related = mapOf(
            "悬疑" to listOf("谜案", "疑案", "破案", "探案", "悬案", "凶手", "真凶"),
            "刑侦" to listOf("刑警", "破案", "凶案", "侦探"),
            "喜剧" to listOf("搞笑", "爆笑", "欢喜冤家", "喜人"),
            "动作" to listOf("武打", "搏斗", "拳王"),
            "古装" to listOf("古代", "王爷", "皇后", "王妃", "陛下", "太子"),
            "古代" to listOf("古装", "皇帝", "丞相", "皇宫", "太后", "太子"),
            "青春" to listOf("高考", "同桌", "大学", "校园"),
            "校园" to listOf("高考", "同学", "学霸", "同桌"),
            "年代" to listOf("七零", "八零", "九零", "重生19", "回到19"),
            "乡村" to listOf("农村", "山村", "村长", "种田"),
            "仙侠" to listOf("修仙", "修真", "仙尊", "渡劫", "灵根"),
            "武侠" to listOf("江湖", "武林", "剑客"),
            "总裁" to listOf("霸总", "总裁", "董事长"),
            "现代" to listOf("都市", "职场", "公司", "现代言情"),
            "医术" to listOf("神医", "医学", "医仙", "中医"),
            "致富" to listOf("发财", "发家", "首富", "创业", "富豪"),
            "商战" to listOf("商业", "商界", "商场", "集团"),
            "甜蜜" to listOf("甜宠", "蜜恋", "热恋", "宠爱"),
            "家长里短" to listOf("家庭", "婆媳", "婆婆", "亲情"),
            "现言" to listOf("现代言情", "闪婚", "契约婚姻"),
            "古言" to listOf("古代言情", "王妃", "嫡女"),
            "萌宝" to listOf("奶宝", "萌娃", "崽崽", "奶团"),
            "逆袭" to listOf("翻身", "翻盘", "崛起"),
            "末世" to listOf("末日", "丧尸", "天灾"),
            "科幻" to listOf("星际", "星球", "外星", "太空"),
        )

        internal fun validLabel(value: String) = value.length in 1..16 &&
            value !in setOf("全部", "不限", "推荐", "null") &&
            value.all { it.isLetterOrDigit() || it in "·、+" }

        fun decode(raw: String?): ViewingInterests? = runCatching {
            val stored = JSONObject(raw ?: return null)
            val selected = linkedMapOf<String, InterestGroup>()
            val data = stored.getJSONArray("labels")
            for (i in 0 until minOf(data.length(), MAX_LABELS)) {
                val pair = data.getJSONArray(i)
                val label = pair.getString(0)
                if (validLabel(label)) selected[label] = InterestGroup.valueOf(pair.getString(1))
            }
            val avoid = stored.optJSONArray("avoid") ?: JSONArray()
            ViewingInterests(
                Audience.entries.firstOrNull { it.name == stored.optString("audience") },
                selected,
                (0 until minOf(avoid.length(), MAX_LABELS)).map { avoid.optString(it) }
                    .filter(::validLabel).toSet() - selected.keys,
            )
        }.getOrNull()
    }
}
