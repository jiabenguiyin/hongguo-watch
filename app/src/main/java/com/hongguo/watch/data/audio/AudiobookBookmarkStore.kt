// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.data.audio

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

data class AudiobookBookmark(
    val bookId: String,
    val chapterId: String,
    val chapterIndex: Int,
    val chapterTitle: String,
    val positionMs: Long,
    val createdAtMs: Long,
)

/** 听书书签只存本机：本书章节 + 毫秒位置，不参与账号同步。 */
class AudiobookBookmarkStore(context: Context) {
    private val prefs = context.applicationContext
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun forBook(bookId: String): List<AudiobookBookmark> =
        AudiobookBookmarkPolicy.decode(prefs.getString(key(bookId), null))

    fun add(bookmark: AudiobookBookmark): List<AudiobookBookmark> {
        if (bookmark.bookId.isBlank() || bookmark.chapterId.isBlank() || bookmark.positionMs < 0L) {
            return forBook(bookmark.bookId)
        }
        val current = forBook(bookmark.bookId)
        val next = AudiobookBookmarkPolicy.add(current, bookmark)
        prefs.edit().putString(key(bookmark.bookId), AudiobookBookmarkPolicy.encode(next)).apply()
        return next
    }

    fun clearBook(bookId: String) {
        if (prefs.contains(key(bookId))) prefs.edit().remove(key(bookId)).apply()
    }

    private fun key(bookId: String) = KEY_PREFIX + bookId

    private companion object {
        const val PREFS_NAME = "audiobook_bookmarks"
        const val KEY_PREFIX = "book_v1."
    }
}

/** 每个时间点允许 ±2 秒内重复点击覆盖，避免同一位置堆很多书签；每本书最多 20 个。 */
internal object AudiobookBookmarkPolicy {
    const val MAX_PER_BOOK = 20
    private const val SAME_POINT_MS = 2_000L

    fun add(current: List<AudiobookBookmark>, bookmark: AudiobookBookmark): List<AudiobookBookmark> {
        if (bookmark.bookId.isBlank() || bookmark.chapterId.isBlank() || bookmark.positionMs < 0L) {
            return current.sortedByDescending { it.createdAtMs }
        }
        val existing = current.filterNot {
            it.chapterId == bookmark.chapterId && kotlin.math.abs(it.positionMs - bookmark.positionMs) < SAME_POINT_MS
        }
        return (listOf(bookmark) + existing)
            .sortedByDescending { it.createdAtMs }
            .take(MAX_PER_BOOK)
    }

    fun encode(items: List<AudiobookBookmark>): String = JSONArray().apply {
        items.forEach { item ->
            put(JSONObject()
                .put("bookId", item.bookId)
                .put("chapterId", item.chapterId)
                .put("chapterIndex", item.chapterIndex)
                .put("chapterTitle", item.chapterTitle)
                .put("positionMs", item.positionMs)
                .put("createdAtMs", item.createdAtMs))
        }
    }.toString()

    fun decode(raw: String?): List<AudiobookBookmark> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            val out = ArrayList<AudiobookBookmark>(arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val bookId = o.optString("bookId").trim()
                val chapterId = o.optString("chapterId").trim()
                val position = o.optLong("positionMs", -1L)
                val createdAt = o.optLong("createdAtMs", 0L)
                if (bookId.isEmpty() || chapterId.isEmpty() || position < 0L || createdAt <= 0L) continue
                out += AudiobookBookmark(
                    bookId = bookId,
                    chapterId = chapterId,
                    chapterIndex = o.optInt("chapterIndex", 0).coerceAtLeast(0),
                    chapterTitle = o.optString("chapterTitle"),
                    positionMs = position,
                    createdAtMs = createdAt,
                )
            }
            out.sortedByDescending { it.createdAtMs }.take(MAX_PER_BOOK)
        }.getOrDefault(emptyList())
    }
}
