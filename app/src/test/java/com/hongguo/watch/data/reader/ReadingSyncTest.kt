package com.hongguo.watch.data.reader

import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ReadingSyncTest {
    private val novel = Novel("76543210", "测试小说")
    private val dir = NovelDirectory(novel, (1..1500).map { NovelChapter((11111111 + it).toString(), "第$it 章") })
    private val cursor = ReadingCursor(novel,dir.chapters[50].id,"第51章",.42,.03,1500L)

    @Test fun resumeByIdAndIntentNotArrayOrder() {
        val local = dir.chapters[49].id
        assertEquals(cursor.itemId, ReadingSync.restore(dir, null, local, 1000L,cursor))
        assertEquals(local, ReadingSync.restore(dir,null,local,2000L,cursor))
        assertEquals(dir.chapters.last().id, ReadingSync.restore(dir,dir.chapters.last().id,local,500,cursor))
        assertEquals(local, ReadingSync.restore(dir,null,local,200,cursor.copy(itemId = "9999999999")))
        assertEquals(local, ReadingSync.restore(dir,null,local,200,cursor.copy(book = Novel("6666666","另一本"))))
        assertEquals(420,cursor.offset(1000))
    }

    @Test fun excludesOtherContentAndChecksRequiredIds() {
        val data = JSONObject("""{"data":{"book_shelf_info_update":{"book_shelf_info":[
           {"book_type":0,"book_id":"6023104","last_operate_time":1},
           {"book_type":"0","book_id":"6023105","last_operate_time":2},
           {"book_type":2,"book_id":"6023106"},{"book_type":1,"book_id":"6023107"},
           {"book_type":0,"book_id":"6023108","is_delete":1},
           {"book_type":0,"book_id":"6023109","is_delete":"1"},
           {"book_type":0,"book_id":"6023110","is_delete":true},
           {"book_type":0,"book_id":"..."}]}}}""")
        assertEquals(listOf("6023105","6023104"),ReadingSync.textIds(data))
        assertThrows(IllegalArgumentException::class.java) { cursor.copy(itemRate=Double.NaN).payload() }
        assertThrows(IllegalArgumentException::class.java) { cursor.copy(itemId="bad-id").payload() }
    }

    @Test fun catalogFiltersMixedResultsAndUsesTextDirectory() = runBlocking {
        val fake = NovelCatalog({ path, params ->
            when(path) {
                "search/tab/v" -> {
                    assertEquals("1",params["tab_type"])
                    JSONObject("""{"code":0,"search_tabs":[{"tab_type":1,"data":[{"book_data":[
                      {"genre":0,"book_id":"76543210","book_name":"测试小说","book_type":"0"},
                      {"genre":0,"book_id":"76543210","book_name":"重复"},
                      {"genre":3,"book_id":"76543211","book_name":"视频"},
                      {"genre":4,"book_id":"76543212","book_name":"音频"}]}]}]}""")
                }
                else -> {
                    assertEquals("directory/all_items/v",path)
                    assertEquals("0",params["book_type"])
                    JSONObject("""{"code":0,"data":{"book_info":{"book_id":"76543210","book_type":0,"genre":"0"},
                      "item_data_list":[{"item_id":"11111112","title":"第一章"},{"item_id":"11111112"},{"item_id":"11111113","title":"第二章"}]}}""")
                }
            }
        }, { it })
        val result = fake.list("测试",0,"")
        assertEquals("测试小说",result.books.single().title)
        val directory = fake.directory(result.books.single())
        assertEquals(listOf("11111112","11111113"),directory.chapters.map { it.id })
    }

    @Test fun publicPageDisplaysOnlyOfferedParagraphsAndOwnFont() {
        val html = """<style>@font-face{font-family:A;src:url(https://lf6-awef.bytetos.com/obj/awesome-font/c/abcd.otf);font-weight:400;}</style>
           <p>导航</p><div class="muye-reader-content noselect"><div><p>一枚 &amp; 月亮</p><p>第二段&#x3002;</p></div></div><p>下一章</p>"""
        assertEquals("一枚 & 月亮\n第二段。",PublicNovelReader.visibleParagraphs(html))
        assertEquals(1,PublicNovelReader.webFonts(html).size)
        assertTrue(PublicNovelReader.webFonts(html.replace("lf6-awef.bytetos.com","example.net")).isEmpty())
        assertThrows(InvalidBook::class.java) { PublicNovelReader.visibleParagraphs("<html><p>需要使用官方 App</p></html>") }
        assertThrows(IllegalArgumentException::class.java) { PublicNovelReader.page("example.org") }
        assertFalse(PublicNovelReader.isPreview(html))
        assertTrue(PublicNovelReader.isPreview(html + """<div class="muye-to-vip"></div>"""))
    }

    @Test fun serverRoundsPageRateToFourDecimalPlaces() {
        val sample = JSONObject("""{"code":0, "data":[{"book_id":"76543210","book_type":"0","title":"测试",
            "item_id":"11111162","page_progress_rate":"0.0677","read_timestamp_ms":1782222222222}]}""")
        val position = ReadingSync.progress(sample).single()
        assertEquals(171, position.offset(2527))
        assertEquals(.0677, JSONObject(String(position.payload())).getJSONArray("books")
            .getJSONObject(0).getDouble("page_progress_rate"), 0.000001)
    }
}
