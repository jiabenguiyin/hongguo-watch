package com.hongguo.watch.data

import com.hongguo.watch.data.reader.OriginalNovel
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class OriginalNovelTest {
    private val id = "7715787143934643262"
    private val originalId = "7629730131036081176"
    private fun source() = JSONObject("""{"code":0,"data":{
      "video_data":{"series_id":"$id","series_title":"漫剧名","episode_cnt":1,
        "related_novel_book_id":$originalId,"video_list":[{"vid":"7777777777777777777","vid_index":1}]},
      "video_relate_book":{"book_info":{"book_type":0,"book_id":"$originalId","book_name":"标题不同的原著","thumb_url":"https://example.org/cover.jpg"}}
    }}""")

    @Test fun differentNamesSameOfficialBookId() {
        val result = VideoDetailParser.parseSingle(source(),id)
        assertEquals(originalId,result.originalNovel?.id)
        assertEquals("标题不同的原著",result.originalNovel?.title)
        assertEquals("漫剧名",result.series.title)
        assertEquals(1,result.episodes.size)
    }

    @Test fun conflictingCrossTitleIdsAndNonTextItemsNeverBecomeBooks() {
        for ((field,value) in listOf("book_id" to id,"book_id" to "88888888","genre" to 4,"book_type" to 2)) {
            val json = source()
            json.getJSONObject("data").getJSONObject("video_relate_book").getJSONObject("book_info").put(field,value)
            assertNull(VideoDetailParser.parseSingle(json,id).originalNovel)
        }
    }

    @Test fun rightSeriesInKeyedResponseAndNoGuessFromTitle() {
        val json = source()
        val values = json.getJSONObject("data")
        val keyed = JSONObject().put("code",0).put("data",JSONObject().put(id,values))
        assertEquals(originalId,VideoDetailParser.parseKeyed(keyed,id).originalNovel?.id)
        assertNull(OriginalNovel.resolve(id,listOf(JSONObject("""{"book_id":"$id","raw_book_name":"漫剧名","book_exist":true,"ip_book_show":1}"""))))
    }

    @Test fun noReferenceWhenMainAndRelatedRowsOnlyContainDrama() {
        val json = source()
        val data = json.getJSONObject("data")
        data.remove("video_relate_book")
        data.getJSONObject("video_data").remove("related_novel_book_id")
        assertNull(VideoDetailParser.parseSingle(json,id).originalNovel)
    }

    @Test fun parsesOfficialBookPackFieldsVideoOriginBook() {
        val root = JSONObject(
            """{
                "code":0,
                "data":{
                    "$id":{
                        "related_info":{
                            "video_origin_book":{
                                "base_info":{
                                    "book_id":"$originalId",
                                    "book_name":"那妖魔是姜大人！",
                                    "book_type":0,
                                    "genre_type":"0",
                                    "thumb_url":"https://example.org/orig.jpg"
                                }
                            }
                        }
                    }
                }
            }""",
        )
        val novel = OriginalNovel.resolveFromBookPackFields(id, root)
        assertEquals(originalId, novel?.id)
        assertEquals("那妖魔是姜大人！", novel?.title)
        assertEquals("https://example.org/orig.jpg", novel?.cover)

        // Non-text book_type or self-id must still be rejected
        root.getJSONObject("data").getJSONObject(id)
            .getJSONObject("related_info").getJSONObject("video_origin_book")
            .getJSONObject("base_info").put("book_type", 2)
        assertNull(OriginalNovel.resolveFromBookPackFields(id, root))

        val empty = JSONObject("""{"code":0,"data":{"$id":{"related_info":{}}}}""")
        assertNull(OriginalNovel.resolveFromBookPackFields(id, empty))
    }

    @Test fun extractsSingleOfficialRelatedBookIdFromMultiDetailFallback() {
        val multiDetailRow = JSONObject(
            """{
                "book_id":"$id",
                "related_bookids":{"8662":{"0":[$originalId]},"0":{"267":[7663735487294622744]}}
            }""",
        )
        val novel = OriginalNovel.resolve(id, listOf(multiDetailRow))
        assertEquals(originalId, novel?.id)
        assertEquals("查看原著", novel?.title)

        // Non-8662 or non-0 buckets (like 267/262) must NOT be treated as original novels
        val onlyDramaBucket = JSONObject(
            """{"book_id":"$id","related_bookids":{"0":{"267":[7663735487294622744]}}}""",
        )
        assertNull(OriginalNovel.resolve(id, listOf(onlyDramaBucket)))

        // Multiple novel IDs are ambiguous -> rejected
        val multiple = JSONObject(
            """{"book_id":"$id","related_bookids":{"8662":{"0":[$originalId,7544766518324644889]}}}""",
        )
        assertNull(OriginalNovel.resolve(id, listOf(multiple)))
    }
}
