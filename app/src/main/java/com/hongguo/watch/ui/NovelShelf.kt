// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.ui

import android.content.Context
import com.hongguo.watch.data.reader.Novel

/** No online text, app account data or preview URLs are persisted here. */
internal class NovelShelf(context: Context, owner: String) {
    val scope = if (owner == "guest") "guest" else "account." + owner
    private val index = scope + ".books"
    private val prefs = context.getSharedPreferences("local_books", Context.MODE_PRIVATE)
    private var lastCoverBook: Novel? = null
    data class Entry(
        val book: Novel,
        val chapterId: String,
        val chapterName: String,
        val offset: Int,
        val updated: Long,
        val pinned: Boolean,
    )

    fun entry(book: Novel): Entry {
        val key = scope + ".net_" + book.id
        return Entry(
            book, prefs.getString(key + "_chapter", null).orEmpty(),
            prefs.getString(key + "_label", null).orEmpty(),
            prefs.getInt(key + "_offset", 0).coerceAtLeast(0), prefs.getLong(key + "_at", 0),
            prefs.getBoolean(key + "_pin", false),
        )
    }

    fun list(): List<Entry> = prefs.getStringSet(index, null).orEmpty().mapNotNull {
        Novel.restore(prefs.getString(scope + ".net_" + it, null).orEmpty())?.let(::entry)
    }.sortedByDescending { it.updated }

    /** Cover repair must never create a shelf entry or touch its reading position or timestamp. */
    fun rememberCover(book: Novel) {
        if (book.cover.isBlank() || lastCoverBook === book) return
        val key = scope + ".net_" + book.id
        val stored = Novel.restore(prefs.getString(key, null).orEmpty()) ?: return
        if (stored.id != book.id) return
        if (stored.cover != book.cover) {
            prefs.edit().putString(key, stored.copy(cover = book.cover).json()).apply()
        }
        lastCoverBook = book
    }

    fun save(entry: Entry) {
        val key = scope + ".net_" + entry.book.id
        val ids = prefs.getStringSet(index, null).orEmpty()
        val edit = prefs.edit()
        if (entry.book.id !in ids) {
            edit.putString(key, entry.book.json())
            lastCoverBook = entry.book
            val recent = list().filterNot { it.pinned }
            val expire = if (entry.pinned) emptyList() else recent.drop(29)
            edit.putStringSet(index, (ids + entry.book.id) - expire.map { it.book.id }.toSet())
            expire.forEach { old -> removeKeys(edit, old.book.id) }
        } else rememberCover(entry.book)
        edit.putString(key + "_chapter", entry.chapterId).putString(key + "_label", entry.chapterName)
            .putInt(key + "_offset", entry.offset).putBoolean(key + "_pin", entry.pinned)
            .putLong(key + "_at", entry.updated).apply()
    }

    fun hideRecent(book: Novel) {
        prefs.edit().putLong("$scope.hiddenRecent." + book.id, entry(book).updated).apply()
    }

    fun inRecent(entry: Entry): Boolean = entry.chapterId.isNotEmpty() &&
        entry.updated > prefs.getLong("$scope.hiddenRecent." + entry.book.id, 0)

    fun remove(book: Novel) {
        val edit = prefs.edit()
        edit.remove("$scope.hiddenRecent." + book.id)
        removeKeys(edit, book.id)
        edit.putStringSet(index, prefs.getStringSet(index, null).orEmpty() - book.id).apply()
    }

    private fun removeKeys(edit: android.content.SharedPreferences.Editor, id: String) {
        val key = scope + ".net_" + id
        for (suffix in listOf("", "_chapter", "_label", "_offset", "_at", "_pin")) edit.remove(key + suffix)
        prefs.all.keys.filter { it.startsWith("web.$scope.$id.") }.forEach { edit.remove(it) }
    }
}
