// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.data

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * 本机搜索历史：只保存用户主动提交过的关键词，最多 10 条。
 * 不联网、不上传、不进入红果账号同步；写入只在关键词变化时发生。
 */
class SearchHistoryStore(context: Context) {
    private val prefs = context.applicationContext
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun recent(): List<String> = SearchHistoryPolicy.decode(prefs.getString(KEY_ITEMS, null))

    fun remember(raw: String) {
        val old = recent()
        val next = SearchHistoryPolicy.remember(old, raw)
        if (next != old) {
            if (next.isEmpty()) prefs.edit().remove(KEY_ITEMS).apply()
            else prefs.edit().putString(KEY_ITEMS, SearchHistoryPolicy.encode(next)).apply()
        }
    }

    fun remove(raw: String) {
        val old = recent()
        val next = SearchHistoryPolicy.remove(old, raw)
        if (next != old) prefs.edit().putString(KEY_ITEMS, SearchHistoryPolicy.encode(next)).apply()
    }

    fun clear() {
        if (prefs.contains(KEY_ITEMS)) prefs.edit().remove(KEY_ITEMS).apply()
    }

    private companion object {
        const val PREFS_NAME = "search_history"
        const val KEY_ITEMS = "queries_v1"
    }
}

/** 搜索历史的纯逻辑部分（可直接单测）。 */
internal object SearchHistoryPolicy {
    const val MAX_ITEMS = 10
    const val MAX_QUERY_LENGTH = 80
    private val SPACES = Regex("\\s+")

    fun normalize(raw: String): String =
        raw.trim().replace(SPACES, " ").take(MAX_QUERY_LENGTH).trim()

    fun remember(existing: List<String>, raw: String, max: Int = MAX_ITEMS): List<String> {
        val query = normalize(raw)
        if (query.isEmpty()) return existing.map(::normalize).filter(String::isNotEmpty).distinct().take(max)
        val lower = query.lowercase()
        val kept = existing.asSequence()
            .map(::normalize)
            .filter { it.isNotEmpty() && it.lowercase() != lower }
            .distinct()
            .take(max)
            .toList()
        return (listOf(query) + kept).take(max)
    }

    fun remove(existing: List<String>, raw: String): List<String> {
        val query = normalize(raw)
        if (query.isEmpty()) return existing
        return existing.filterNot { normalize(it).equals(query, ignoreCase = true) }
    }

    fun encode(items: List<String>): String = JSONArray().apply {
        items.forEach { put(JSONObject().put("q", it)) }
    }.toString()

    fun decode(raw: String?): List<String> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching {
            val array = JSONArray(raw)
            val out = ArrayList<String>(array.length())
            for (i in 0 until array.length()) {
                val item = array.opt(i)
                val text = when (item) {
                    is JSONObject -> item.optString("q")
                    is String -> item
                    else -> ""
                }
                val query = normalize(text)
                if (query.isNotEmpty() && out.none { it.equals(query, ignoreCase = true) }) out += query
            }
            out.take(MAX_ITEMS)
        }.getOrDefault(emptyList())
    }
}
