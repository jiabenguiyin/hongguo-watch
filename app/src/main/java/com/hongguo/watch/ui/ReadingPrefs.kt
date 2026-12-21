// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.ui

import android.content.Context
import com.hongguo.watch.data.reader.LocalBook

internal class ReadingPrefs(context: Context) {
    private val prefs = context.getSharedPreferences("local_books", Context.MODE_PRIVATE)

    var font: Int
        get() = prefs.getInt("font", 15).coerceIn(11, 24)
        set(value) { prefs.edit().putInt("font", value).apply() }
    var spacing: Int
        get() = prefs.getInt("spacing", 1).coerceIn(0, 2)
        set(value) { prefs.edit().putInt("spacing", value).apply() }
    var theme: Int
        get() = prefs.getInt("theme", 0).coerceIn(0, 2)
        set(value) { prefs.edit().putInt("theme", value).apply() }
    var simple: Boolean
        get() = prefs.getBoolean("simple", false)
        set(value) { prefs.edit().putBoolean("simple", value).apply() }
    /** 在线小说上下滚动阅读（不分页）。 */
    var scroll: Boolean
        get() = prefs.getBoolean("scroll_mode", false)
        set(value) { prefs.edit().putBoolean("scroll_mode", value).apply() }
    /** 自动阅读速度档位 0..4。 */
    var autoSpeed: Int
        get() = prefs.getInt("auto_speed", 2).coerceIn(0, 4)
        set(value) { prefs.edit().putInt("auto_speed", value.coerceIn(0, 4)).apply() }
    var scrollHintSeen: Boolean
        get() = prefs.getBoolean("scroll_hint_seen", false)
        set(value) { prefs.edit().putBoolean("scroll_hint_seen", value).apply() }
    var hintsSeen: Boolean
        get() = prefs.getBoolean("hints_seen", false)
        set(value) { prefs.edit().putBoolean("hints_seen", value).apply() }

    fun position(book: LocalBook) = prefs.getInt(book.id, 0).coerceIn(0, book.length - 1)
    fun lastRead(id: String) = prefs.getLong(id + "_at", 0L)
    fun chapterTitle(id: String) = prefs.getString(id + "_label", null).orEmpty().ifBlank { "继续阅读" }
    fun percent(id: String) = prefs.getInt(id + "_pct", 0).coerceIn(0, 100)
    fun save(book: LocalBook, offset: Int, percent: Int) {
        prefs.edit().putInt(book.id, offset).putInt(book.id + "_pct", percent)
            .putString(book.id + "_label", book.chapters[book.chapterAt(offset)].name)
            .putLong(book.id + "_at", System.currentTimeMillis()).apply()
    }
    fun marks(book: LocalBook): List<Int> = offsets(book.id).filter { it < book.length }

    private fun offsets(key: String): List<Int> =
        prefs.getStringSet(key + "_marks", emptySet()).orEmpty()
            .mapNotNull { it.toIntOrNull()?.takeIf { n -> n >= 0 } }.sorted()

    /** One menu per novel, even though chapter text is fetched separately and never stored. */
    fun novelMarks(prefix: String, chapters: List<com.hongguo.watch.data.reader.NovelChapter>): List<Pair<Int, Int>> {
        val ids = prefs.all.keys.filter { it.startsWith(prefix) && it.endsWith("_marks") }
            .map { it.removePrefix(prefix).removeSuffix("_marks") }.toSet()
        return buildList {
            chapters.forEachIndexed { index, chapter ->
                if (chapter.id in ids) offsets(prefix + chapter.id).forEach { add(index to it) }
            }
        }
    }
    fun toggleMark(book: LocalBook, offset: Int): Boolean {
        val key = book.id + "_marks"
        val marks = marks(book).mapTo(mutableSetOf()) { it.toString() }
        val added = marks.add(offset.toString())
        if (!added) marks.remove(offset.toString())
        prefs.edit().putStringSet(key, marks).apply()
        return added
    }

    fun removeMark(bookKey: String, offset: Int) {
        val key = bookKey + "_marks"
        val marks = offsets(bookKey).mapTo(mutableSetOf()) { it.toString() }
        if (marks.remove(offset.toString())) {
            prefs.edit().putStringSet(key, marks).apply()
        }
    }
    fun clear(id: String) {
        prefs.edit().remove(id).remove(id + "_pct").remove(id + "_at").remove(id + "_label").remove(id + "_marks").apply()
    }
}
