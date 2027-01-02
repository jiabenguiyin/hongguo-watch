// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.data.reader

import com.hongguo.watch.data.requireAppSuccess
import com.hongguo.watch.data.CoverUrls
import com.hongguo.watch.upstream.RequestScope
import com.hongguo.watch.upstream.objects
import com.hongguo.watch.upstream.str
import kotlinx.coroutines.CancellationException
import org.json.JSONObject

data class Novel(
    val id: String,
    val title: String,
    val author: String = "",
    val cover: String = "",
    val summary: String = "",
    val count: Int = 0,
) {
    fun json() = JSONObject().put("id", id).put("title", title).put("author", author)
        .put("cover", cover).put("textCover", true).put("summary", summary.take(1200)).put("count", count).toString()
    companion object {
        val ID = Regex("[1-9][0-9]{5,29}")
        fun restore(raw: String): Novel? = runCatching {
            val o = JSONObject(raw)
            // Older records preferred audio_thumb_uri, which can even name another book.
            // Preserve progress and metadata, but resolve unverified artwork by book ID again.
            val art = if (o.optBoolean("textCover")) o.str("cover") else ""
            Novel(o.getString("id"), o.getString("title"), o.optString("author"), art,
                o.optString("summary"), o.optInt("count")).takeIf { ID.matches(it.id) && it.title.isNotBlank() }
        }.getOrNull()
    }
}

internal data class NovelChapter(val id: String, val title: String, val wordCount: Int = 0)
internal data class NovelDirectory(val book: Novel, val chapters: List<NovelChapter>)
internal data class NovelList(val books: List<Novel>, val next: Int, val session: String, val more: Boolean)
internal enum class NovelRelatedSource { OFFICIAL, AUTHOR, STORE }

/** Mixed catalogue rows can contain separate artwork for the text and audio editions. */
internal fun novelCover(row: JSONObject?, normalize: (String) -> String): String {
    if (row == null) return ""
    var original = ""
    for (field in listOf("thumb_url", "reputation_thumb_url", "detail_page_thumb_url", "expand_thumb_url", "cover_url")) {
        val value = (row.opt(field) as? String)?.trim()?.takeIf { it.isNotEmpty() } ?: continue
        normalize(value).takeIf { it.isNotBlank() }?.let { return it }
        // Some titles only have signed HEIC artwork. Keep the original URL unchanged
        // for devices with a decoder, after checking all compatible text thumbnails.
        if (original.isEmpty()) original = CoverUrls.candidates(value).firstOrNull().orEmpty()
    }
    return original
}

internal data class NovelRelated(
    val title: String,
    val books: List<Novel>,
    val source: NovelRelatedSource = NovelRelatedSource.OFFICIAL,
)

/** Hongguo returns comic, video, audiobook and text cards together. Only index text editions. */
internal class NovelCatalog(
    private val get: suspend (String, Map<String, String>) -> JSONObject,
    private val cover: (String) -> String,
) {
    private data class Recent(val value: NovelDirectory, val knownSize: Int, val nanos: Long)
    private val recent = object : LinkedHashMap<String, Recent>(4, .75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Recent>) = size > 3
    }

    suspend fun list(keyword: String, offset: Int, session: String): NovelList {
        require(offset in 0..100_000)
        val search = keyword.isNotBlank()
        val root = if (search) {
            // Current Hongguo returns Common (1), ShortPlay (11), Voice (2). The Book (3)
            // enum exists but isn't offered for this product. Use Common and reject non-text cards.
            get("search/tab/v", mapOf("query" to keyword.trim().take(80), "count" to "12",
                "offset" to offset.toString(), "tab_type" to "1", "bookshelf_search_plan" to "4",
                "use_correct" to "true", "user_is_login" to "0"))
        } else {
            get("bookmall/tab/v1/", buildMap {
                put("tab_type", "2")
                put("bottom_tab_type", "0")
                put("landing_bottom_tab_type", "0")
                put("offset", offset.toString())
                put("client_req_type", if (offset == 0) "1" else "2")
                if (session.isNotBlank()) put("session_id", session)
            })
        }
        root.requireAppSuccess("小说暂时无法加载")
        val data = root.optJSONObject("data") ?: root
        val tabs = data.optJSONArray(if (search) "search_tabs" else "tab_item")?.objects().orEmpty()
        val tab = if (search) tabs.firstOrNull { it.optInt("tab_type", -1) == 3 && it.has("data") }
            ?: tabs.firstOrNull { it.optInt("tab_type", -1) == 1 }
        else tabs.firstOrNull { it.optInt("tab_type", -1) == 2 }
        val cells = tab?.optJSONArray(if (search) "data" else "cell_data")?.objects().orEmpty()
        val seen = HashSet<String>()
        val result = cells.flatMap { cell -> cell.optJSONArray("book_data")?.objects().orEmpty() }
            .mapNotNull(::parse).filter { seen.add(it.id) }
        val next = tab?.optInt("next_offset")?.takeIf { it > offset }
            ?: offset + (if (search) cells.size else result.size).coerceAtLeast(1)
        val more = result.isNotEmpty() && (tab?.optBoolean("has_more", !search) == true) && next <= 100_000
        return NovelList(result, next, tab?.optString("session_id").orEmpty(), more)
    }

    private fun parse(row: JSONObject): Novel? {
        if (row.optInt("genre", -1) !in listOf(0, 6) || row.optInt("book_type", 0) != 0) return null
        return textBook(row)
    }

    private fun textBook(row: JSONObject): Novel? {
        val id = row.str("book_id")
        val title = row.str("book_name").ifBlank { row.str("original_book_name") }.ifBlank { row.str("title") }
        if (!Novel.ID.matches(id) || title.isBlank()) return null
        return Novel(
            id, title, row.str("author"), novelCover(row, cover),
            row.str("book_abstract_v2").ifBlank { row.str("abstract") },
            row.optInt("serial_count").takeIf { it > 0 } ?: row.optInt("chapter_number").coerceAtLeast(0),
        )
    }

    suspend fun directory(novel: Novel, refresh: Boolean = false): NovelDirectory {
        require(Novel.ID.matches(novel.id))
        synchronized(recent) { recent[novel.id] }?.let {
            if (!refresh && novel.count <= it.knownSize && System.nanoTime() - it.nanos in 0L..600_000_000_000L) {
                return it.value
            }
        }
        val root = get("directory/all_items/v", mapOf("book_id" to novel.id, "need_version" to "true", "book_type" to "0"))
        root.requireAppSuccess("目录暂时无法加载")
        val data = root.optJSONObject("data") ?: throw InvalidBook("这本书暂时没有文字目录")
        val info = data.optJSONObject("book_info")
        if (info != null && (info.optString("book_id", novel.id) != novel.id ||
                info.optInt("genre", 0) !in listOf(0, 6) || info.optInt("book_type", 0) != 0)) {
            throw InvalidBook("这本书暂时没有可用的文字版")
        }
        val seen = HashSet<String>()
        val chapters = data.optJSONArray("item_data_list")?.objects().orEmpty().mapNotNull { row ->
            val id = row.optString("item_id")
            if (!Novel.ID.matches(id) || !seen.add(id)) return@mapNotNull null
            NovelChapter(id, row.optString("title").trim().ifBlank { "第 " + seen.size + " 章" },
                row.optInt("chapter_word_number", 0).coerceAtLeast(0))
        }
        if (chapters.isEmpty()) throw InvalidBook("这本书暂时没有文字目录")
        val book = novel.copy(
            title = info?.optString("book_name")?.trim()?.takeIf { it.isNotEmpty() } ?: novel.title,
            author = info?.optString("author")?.trim()?.takeIf { it.isNotEmpty() } ?: novel.author,
            cover = novelCover(info, cover).ifBlank { novel.cover },
            summary = info?.optString("abstract")?.takeIf { it.isNotBlank() } ?: novel.summary,
            count = chapters.size,
        )
        val result = NovelDirectory(book, chapters)
        RequestScope.ensureActive()
        synchronized(recent) {
            recent[novel.id] = Recent(result, maxOf(chapters.size, novel.count), System.nanoTime())
        }
        return result
    }

    /**
     * 官方相关推荐：book_id → title/show/related_book_list；只取少量文字书。
     * 官方对部分书籍 / 游客返回 show=false 且不返回列表；此时用搜索接口按同作者兜底。
     */
    suspend fun related(novel: Novel): NovelRelated {
        require(Novel.ID.matches(novel.id))
        var official: NovelRelated? = null
        var lastError: Exception? = null
        try {
            official = relatedOfficial(novel)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            lastError = error
        }
        if (official != null && official.books.isNotEmpty()) return official

        val author = novel.author.trim()
        if (author.isNotEmpty()) {
            try {
                val byAuthor = list(author, 0, "")
                val books = byAuthor.books.filter { it.id != novel.id }
                    .distinctBy { it.id }
                    .sortedBy { if (it.author.contains(author, ignoreCase = true)) 0 else 1 }
                    .take(5)
                if (books.isNotEmpty()) {
                    return NovelRelated("相关推荐", books, NovelRelatedSource.AUTHOR)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                lastError = error
            }
        }
        // 游客兜底：官方相关推荐可能不返回书单，同作者也搜不到时，用公开书城推荐池补上。
        try {
            val feed = list("", 0, "")
            val books = feed.books.filter { it.id != novel.id }.distinctBy { it.id }.take(5)
            if (books.isNotEmpty()) return NovelRelated("相关推荐", books, NovelRelatedSource.STORE)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            lastError = error
        }
        official?.let { return it }
        throw lastError ?: IllegalStateException("相关推荐暂时不可用")
    }

    private suspend fun relatedOfficial(novel: Novel): NovelRelated {
        var lastError: Exception? = null
        for (path in RELATED_PATHS) {
            try {
                val root = get(path, mapOf("book_id" to novel.id))
                root.requireAppSuccess("相关推荐暂时不可用")
                val data = root.optJSONObject("data")
                    ?: return NovelRelated("相关推荐", emptyList())
                val title = data.optString("title").trim().ifBlank { "相关推荐" }
                val rawList = data.optJSONArray("related_book_list")
                val show = data.optBoolean("show", true)
                val books = rawList?.objects().orEmpty()
                    .mapNotNull(::textBook)
                    .distinctBy { it.id }
                    .take(5)
                if (!show) return NovelRelated(title, emptyList())
                return NovelRelated(title, books)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                lastError = error
            }
        }
        throw lastError ?: IllegalStateException("相关推荐暂时不可用")
    }

    private companion object {
        val RELATED_PATHS = listOf(
            "detail/related_book/v1/",
            "detail/related_book/v",
            "detail/related_book/v:version/",
        )
    }
}
