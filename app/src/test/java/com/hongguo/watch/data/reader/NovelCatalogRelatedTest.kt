package com.hongguo.watch.data.reader

import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NovelCatalogRelatedTest {
    private fun row(n: Int) = JSONObject()
        .put("book_id", "100000$n")
        .put("book_name", "相关书$n")
        .put("author", "作者$n")
        .put("thumb_url", "img$n.jpg")
        .put("abstract", "简介$n")
        .put("serial_count", "12")

    @Test
    fun relatedParsesTitleCapsAtFiveAndUsesFirstPath() = runBlocking {
        val paths = mutableListOf<String>()
        val catalog = NovelCatalog({ path, args ->
            paths += path
            assertEquals("1000000", args["book_id"])
            JSONObject().put("code", 0).put(
                "data",
                JSONObject().put("title", "猜你喜欢").put("show", true)
                    .put("related_book_list", org.json.JSONArray((1..7).map(::row))),
            )
        }, { "cover:$it" })

        val related = catalog.related(Novel("1000000", "原书"))

        assertEquals(listOf("detail/related_book/v1/"), paths)
        assertEquals("猜你喜欢", related.title)
        assertEquals(5, related.books.size)
        assertEquals("相关书1", related.books[0].title)
        assertEquals("作者1", related.books[0].author)
        assertEquals("cover:img1.jpg", related.books[0].cover)
        assertEquals("简介1", related.books[0].summary)
        assertEquals(12, related.books[0].count)
    }

    @Test
    fun relatedFallsBackToNextPathWhenFirstFails() = runBlocking {
        val paths = mutableListOf<String>()
        val catalog = NovelCatalog({ path, _ ->
            paths += path
            if (paths.size == 1) throw IllegalStateException("404")
            JSONObject().put("code", 0).put(
                "data",
                JSONObject().put("show", true).put("related_book_list", org.json.JSONArray(listOf(row(8)))),
            )
        }, { it })

        val related = catalog.related(Novel("1000000", "原书"))

        assertEquals(listOf("detail/related_book/v1/", "detail/related_book/v"), paths)
        assertEquals("相关推荐", related.title)
        assertEquals("相关书8", related.books.single().title)
    }

    @Test
    fun hiddenRelatedDataReturnsNoBooks() = runBlocking {
        val catalog = NovelCatalog({ _, _ ->
            JSONObject().put("code", 0).put(
                "data",
                JSONObject().put("show", false).put("related_book_list", org.json.JSONArray(listOf(row(1)))),
            )
        }, { it })

        val related = catalog.related(Novel("1000000", "原书"))

        assertTrue(related.books.isEmpty())
    }

    @Test
    fun guestFallsBackToAuthorSearchAndPutsSameAuthorFirst() = runBlocking {
        val paths = mutableListOf<String>()
        val catalog = NovelCatalog({ path, _ ->
            paths += path
            when (path) {
                "detail/related_book/v1/" -> JSONObject().put("code", 0)
                    .put("data", JSONObject().put("show", false))
                "search/tab/v" -> searchRoot(
                    listOf(
                        searchRow("1000000", "原书", "作者甲"),
                        searchRow("3000001", "同作者新书", "作者甲"),
                        searchRow("3000002", "别的书", "作者乙"),
                    ),
                )
                else -> error("unexpected path: $path")
            }
        }, { it })

        val related = catalog.related(Novel("1000000", "原书", "作者甲"))

        assertEquals(listOf("detail/related_book/v1/", "search/tab/v"), paths)
        assertEquals("相关推荐", related.title)
        assertEquals(listOf("3000001", "3000002"), related.books.map { it.id })
        assertEquals("同作者新书", related.books.first().title)
        assertEquals(NovelRelatedSource.AUTHOR, related.source)
    }

    @Test
    fun guestWithoutAuthorResultsFallsBackToPublicStoreFeed() = runBlocking {
        val paths = mutableListOf<String>()
        val catalog = NovelCatalog({ path, _ ->
            paths += path
            when (path) {
                "detail/related_book/v1/" -> JSONObject().put("code", 0)
                    .put("data", JSONObject().put("show", false))
                "search/tab/v" -> searchRoot(listOf(searchRow("1000000", "原书", "作者甲")))
                "bookmall/tab/v1/" -> feedRoot(
                    listOf(
                        searchRow("1000000", "原书", "作者甲"),
                        searchRow("4000001", "书城推荐一", "作者丙"),
                        searchRow("4000002", "书城推荐二", "作者丁"),
                    ),
                )
                else -> error("unexpected path: $path")
            }
        }, { it })

        val related = catalog.related(Novel("1000000", "原书", "作者甲"))

        assertEquals(listOf("detail/related_book/v1/", "search/tab/v", "bookmall/tab/v1/"), paths)
        assertEquals(listOf("4000001", "4000002"), related.books.map { it.id })
        assertEquals(NovelRelatedSource.STORE, related.source)
    }

    private fun searchRow(id: String, title: String, author: String) = JSONObject()
        .put("genre", 0)
        .put("book_type", "0")
        .put("book_id", id)
        .put("book_name", title)
        .put("author", author)

    private fun searchRoot(rows: List<JSONObject>): JSONObject = JSONObject().put("code", 0).put(
        "search_tabs",
        JSONArray().put(
            JSONObject().put("tab_type", 1).put(
                "data",
                JSONArray().put(
                    JSONObject().put("book_data", JSONArray(rows)),
                ),
            ),
        ),
    )

    private fun feedRoot(rows: List<JSONObject>): JSONObject = JSONObject().put("code", 0).put(
        "data",
        JSONObject().put(
            "tab_item",
            JSONArray().put(
                JSONObject().put("tab_type", 2).put(
                    "cell_data",
                    JSONArray().put(
                        JSONObject().put("book_data", JSONArray(rows)),
                    ),
                ),
            ),
        ),
    )
}
