package com.hongguo.watch.data

import org.json.JSONObject

/**
 * 详情次级信息：评分 / 热度。只读真实字段，无值则空串（勿造假）。
 *
 * 热度优先 `hot_score_text` / `hot_score` / `exposed_hot_value`；
 * 评分优先 secondary「评分x」文案，其次 `score` / `final_score_v2` 数值。
 */
object DetailSecondaryMeta {
    private val SCORE_KEYS = listOf(
        "score",
        "final_score_v2",
        "final_score",
        "rate_score",
        "series_score",
        "rating_score",
        "grade",
    )

    /** 返回可塞进 [R.string.detail_rating] 的数字文案（不含「分」）。 */
    fun ratingText(vararg nodes: JSONObject?): String {
        for (node in nodes) {
            if (node == null) continue
            secondaryContents(node).firstNotNullOfOrNull(::parseRatingFromLabel)?.let { return it }
        }
        for (node in nodes) {
            if (node == null) continue
            for (key in SCORE_KEYS) {
                formatScoreNumber(readNumber(node, key))?.let { return it }
            }
            val nested = listOfNotNull(
                node.optJSONObject("series_data"),
                node.optJSONObject("book_data"),
                node.optJSONObject("stat_info"),
                node.optJSONObject("key_metrics"),
            )
            for (child in nested) {
                for (key in SCORE_KEYS) {
                    formatScoreNumber(readNumber(child, key))?.let { return it }
                }
            }
        }
        return ""
    }

    /** 返回可塞进 [R.string.detail_heat] 的热度主体（不含「热度」后缀）。 */
    fun heatText(vararg nodes: JSONObject?): String {
        for (node in nodes) {
            if (node == null) continue
            val direct = node.firstText("hot_score_text", "hot_text")
            if (direct.isNotBlank()) {
                return stripHeatSuffix(direct)
            }
            secondaryContents(node).firstOrNull(::looksHeat)?.let { return stripHeatSuffix(it) }
            val value = listOf("hot_score", "exposed_hot_value", "hot_value", "hot_val")
                .map { readNumber(node, it) }
                .firstOrNull { it > 0.0 }
                ?: 0.0
            if (value > 0.0) {
                val label = ChaseUpdatePolicy.formatHeatLabel(value.toLong())
                if (label.isNotBlank()) return stripHeatSuffix(label)
            }
        }
        return ""
    }

    fun parseRatingFromLabel(raw: String): String? {
        val text = raw.trim()
        if (text.isEmpty()) return null
        if (text.contains("收藏") || text.contains("播放") || text.contains("点赞")) return null
        val scored = Regex("""评分\s*([0-9]+(?:\.[0-9]+)?)""").find(text)
        if (scored != null) return formatScoreNumber(scored.groupValues[1].toDoubleOrNull() ?: return null)
        if (text.contains("分") && text.any(Char::isDigit) && !text.contains("集")) {
            val n = Regex("""([0-9]+(?:\.[0-9]+)?)\s*分""").find(text)?.groupValues?.getOrNull(1)
            return formatScoreNumber(n?.toDoubleOrNull() ?: return null)
        }
        return null
    }

    fun looksHeat(raw: String): Boolean {
        val text = raw.trim()
        if (text.isEmpty() || text.contains("收藏")) return false
        return text.contains("热度") ||
            text.contains("热") ||
            (text.contains("万") && (text.contains("播") || text.contains("热")))
    }

    private fun secondaryContents(node: JSONObject): List<String> {
        val out = ArrayList<String>()
        for (key in listOf("secondary_infos", "secondary_info_list")) {
            val rows = node.optJSONArray(key) ?: continue
            for (i in 0 until rows.length()) {
                val content = rows.optJSONObject(i)?.optString("content").orEmpty().trim()
                if (content.isNotBlank()) out += content
            }
        }
        return out
    }

    private fun stripHeatSuffix(raw: String): String =
        raw.trim().removeSuffix("热度").trim()

    private fun formatScoreNumber(value: Double?): String? {
        if (value == null || value <= 0.0 || value > 10.0) return null
        val rounded = (kotlin.math.round(value * 10.0) / 10.0)
        return if (rounded == kotlin.math.floor(rounded)) {
            rounded.toInt().toString()
        } else {
            String.format("%.1f", rounded)
        }
    }

    private fun readNumber(node: JSONObject, key: String): Double {
        if (!node.has(key) || node.isNull(key)) return -1.0
        return when (val raw = node.opt(key)) {
            is Number -> raw.toDouble()
            is String -> raw.trim().toDoubleOrNull() ?: -1.0
            else -> node.optDouble(key, -1.0)
        }
    }

    private fun JSONObject.firstText(vararg keys: String): String {
        for (key in keys) {
            val value = optString(key).trim()
            if (value.isNotBlank()) return value
        }
        return ""
    }
}
