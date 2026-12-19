package com.hongguo.watch.upstream

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AudiobookParserTest {
    @Test
    fun parsesBookmallNestedAudioFeedAndDeduplicates() {
        val book1 = JSONObject()
            .put("book_id", "7197652975471299623")
            .put("book_name", "村里傻子！")
            .put("author", "作者甲")
            .put("serial_count", "1832")
            .put("score", "9.0")
            .put("read_cnt_text", "3.2万人在听")
            .put("audio_thumb_uri", "https://p3-novel.byteimg.com/origin/novel-static/abc")
            .put("tags", "都市修真,多女主")
            .put("genre", "0")
            .put("tts_status", "1")
            .put("book_type", "1")
        val book2 = JSONObject()
            .put("book_id", "7539783895919627289")
            .put("book_name", "凡人修仙传：逆袭成王")
            .put("author", "文总（主播：文总）")
            .put("serial_count", "328")
            .put("score", "7.4")
            .put("read_count", "22416")
            .put("thumb_url", "https://p3-reading-sign.fqnovelpic.com/novel-pic/xyz~tplv.heic")
            .put("genre", "4")
            .put("tts_status", "0")

        val root = JSONObject().put(
            "data",
            JSONObject().put(
                "tab_item",
                JSONArray().put(
                    JSONObject()
                        .put("tab_type", 5)
                        .put("session_id", "sess_123")
                        .put(
                            "cell_data",
                            JSONArray().put(
                                JSONObject().put(
                                    "cell_data",
                                    JSONArray().put(
                                        JSONObject().put(
                                            "book_data",
                                            JSONArray().put(book1).put(book2).put(book1),
                                        ),
                                    ),
                                ),
                            ),
                        ),
                ),
            ),
        )

        val page = AudiobookParser.parseBookmallFeed(root, offset = 0) { it }
        assertEquals(2, page.items.size)
        assertEquals("sess_123", page.sessionId)
        assertTrue(page.hasMore)

        assertEquals("村里傻子！", page.items[0].title)
        assertEquals(1832, page.items[0].chapterCount)
        assertEquals("9.0", page.items[0].score)
        assertEquals("3.2万人在听", page.items[0].listenCountText)
        assertFalse(page.items[0].isHumanNarrated)
        assertEquals(listOf("都市修真", "多女主"), page.items[0].tags)

        assertEquals("凡人修仙传：逆袭成王", page.items[1].title)
        assertTrue(page.items[1].isHumanNarrated)
        assertEquals("2.2万人在听", page.items[1].listenCountText)
    }

    @Test
    fun parsesHumanAndTtsTonesWithCorrectDefaults() {
        val humanJson = JSONObject()
            .put("recommend_tone", 1)
            .put(
                "audio_tones",
                JSONArray().put(
                    JSONObject().put("abook_id", 7539783895919627289L).put("title", "主播：文总"),
                ),
            )
        val (humanTones, humanDefault) = AudiobookParser.parseTones(humanJson)
        assertEquals(1, humanTones.size)
        assertTrue(humanTones[0].isHuman)
        assertEquals(0L, humanDefault)

        val ttsJson = JSONObject()
            .put("recommend_tone", 74)
            .put(
                "tts_tones",
                JSONArray()
                    .put(JSONObject().put("id", 1).put("title", "清澈男声").put("description", "经典"))
                    .put(JSONObject().put("id", 74).put("title", "成熟大叔音升级版").put("description", "超自然")),
            )
        val (ttsTones, ttsDefault) = AudiobookParser.parseTones(ttsJson)
        assertEquals(2, ttsTones.size)
        assertEquals(74L, ttsDefault)
    }

    @Test
    fun parsesDirectoryAndBothPlayStreamShapes() {
        val dirData = JSONObject().put(
            "item_data_list",
            JSONArray()
                .put(JSONObject().put("item_id", "7540278956713315352").put("title", "01山边小村"))
                .put(JSONObject().put("item_id", "7540326166549253144").put("title", "02青牛镇"))
                .put(JSONObject().put("item_id", "7540278956713315352").put("title", "重复项")),
        )
        val chapters = AudiobookParser.parseDirectory(dirData, "7539783895919627289")
        assertEquals(2, chapters.size)
        assertEquals(1, chapters[0].index)
        assertEquals("01山边小村", chapters[0].title)
        assertEquals(2, chapters[1].index)

        // GET playinfo array response with real encrypted spade key
        val validEncKey = "nbwT81u/I/JZhRD+QYYN1nKhC+9GoA3bXacg3l2gIOtepRaCgg=="
        val playInfoRoot = JSONObject()
            .put("code", 0)
            .put(
                "data",
                JSONArray().put(
                    JSONObject()
                        .put("main_url", "https://v3-reading.qznovelvod.com/a.m4a")
                        .put("backup_url", "https://v3-reading.qznovelvod.com/b.m4a")
                        .put("is_encrypt", true)
                        .put("encryption_key", validEncKey)
                        .put("quality", 128)
                        .put("video_model", JSONObject().put("video_duration", 480.232).toString()),
                ),
            )
        val stream = AudiobookParser.parsePlayStream(playInfoRoot, requestedToneId = 0L)
        assertNotNull(stream)
        assertEquals("https://v3-reading.qznovelvod.com/a.m4a", stream!!.url)
        assertEquals("https://v3-reading.qznovelvod.com/b.m4a", stream.backupUrl)
        assertEquals(16, stream.decryptionKey?.size)
        assertEquals(480.232, stream.durationSec, 0.01)

        // Error response -> null & NO_THIS_TONE detector
        val errRoot = JSONObject().put("code", 101019).put("message", "NO_THIS_TONE")
        assertNull(AudiobookParser.parsePlayStream(errRoot, 0L))
        assertTrue(AudiobookParser.isNoSuchToneError(101019, "NO_THIS_TONE"))
        assertTrue(AudiobookParser.isNoSuchToneError(101139, ""))
        assertFalse(AudiobookParser.isNoSuchToneError(0, "SUCCESS"))
    }
}
