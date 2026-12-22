package com.hongguo.watch.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SearchHistoryPolicyTest {
    @Test
    fun rememberTrimsDeduplicatesAndMovesToFront() {
        val first = SearchHistoryPolicy.remember(emptyList(), "  重生   高考  ")
        assertEquals(listOf("重生 高考"), first)
        val second = SearchHistoryPolicy.remember(first, "古装复仇")
        assertEquals(listOf("古装复仇", "重生 高考"), second)
        val again = SearchHistoryPolicy.remember(second, "重生 高考")
        assertEquals(listOf("重生 高考", "古装复仇"), again)
        assertEquals(first, SearchHistoryPolicy.remember(first, "   "))
    }

    @Test
    fun capsAtTenItemsAndKeepsNewest() {
        var items = emptyList<String>()
        repeat(12) { items = SearchHistoryPolicy.remember(items, "关键词$it") }
        assertEquals(10, items.size)
        assertEquals("关键词11", items.first())
        assertEquals("关键词2", items.last())
        assertTrue(items.none { it == "关键词0" || it == "关键词1" })
    }

    @Test
    fun removeIsCaseInsensitiveAndClearDropsAll() {
        val items = listOf("AI 搜剧", "Book", "重生 高考")
        assertEquals(listOf("AI 搜剧", "重生 高考"), SearchHistoryPolicy.remove(items, "book"))
        assertEquals(items, SearchHistoryPolicy.remove(items, " "))
        assertEquals(listOf("Book", "重生 高考"), SearchHistoryPolicy.remove(items, "AI 搜剧"))
    }

    @Test
    fun queryLengthIsBounded() {
        val long = "长".repeat(500)
        val stored = SearchHistoryPolicy.remember(emptyList(), long).single()
        assertEquals(SearchHistoryPolicy.MAX_QUERY_LENGTH, stored.length)
    }

    @Test
    fun encodeDecodeRoundTripAndBrokenDataIsEmpty() {
        val items = listOf("重生 高考", "古装 复仇", "Book")
        assertEquals(items, SearchHistoryPolicy.decode(SearchHistoryPolicy.encode(items)))
        assertEquals(emptyList<String>(), SearchHistoryPolicy.decode("not-json"))
        assertEquals(emptyList<String>(), SearchHistoryPolicy.decode(null))
        assertEquals(emptyList<String>(), SearchHistoryPolicy.decode("[]"))
    }
}
