package com.hongguo.watch.data.redfruit

import com.hongguo.watch.data.db.WatchHistoryEntity
import com.hongguo.watch.upstream.VendorConstants
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class RedfruitCloudLibraryTest {
    @Test
    fun textProgressStaysSeparateFromVideoAndListening() = runBlocking {
        val requests = mutableListOf<okhttp3.Request>()
        val cloud = cloud(requests, responseBody = """{"code":0,"data":{"data":[
          {"book_id":"7143038691944959011","item_id":"7173216089122439711","book_type":"0","book_name":"书名",
            "item_progress_rate":"0.4","read_timestamp_ms":"1780000000123"},
          {"book_id":"7143038691944959012","item_id":"7173216089122439712","book_type":1,"read_timestamp_ms":1780000000123},
          {"book_id":"7143038691944959013","item_id":"7173216089122439713","book_type":2,"read_timestamp_ms":1780000000123}
        ],"video_data":[{"vid":"123456789"}]}}""")
        val cursor = cloud.readingProgress(credentials).single()
        assertEquals(400, cursor.offset(1000))
        assertEquals("0", requests.single().url.queryParameter("book_types"))
        cloud.uploadReadingProgress(credentials, cursor)
        val payload = JSONObject(requests.last().bodyText())
        val row = payload.getJSONArray("books").getJSONObject(0)
        assertEquals("7173216089122439711", row.getString("item_id"))
        assertEquals(0, row.getInt("book_type"))
        assertFalse(row.has("vid_index"))
        assertEquals(0.4, row.getDouble("item_progress_rate"), 0.000001)
        assertTrue(row.getBoolean("check_timestamp"))
    }

    @Test
    fun loggedInCatalogIsRestrictedToFirstPartyPaths() = runBlocking {
        val requests = mutableListOf<okhttp3.Request>()
        val cloud = cloud(requests)
        cloud.novelCatalog(credentials, "search/tab/v", mapOf("tab_type" to "1"))
        assertEquals("1", requests.single().url.queryParameter("user_is_login"))
        assertTrue(requests.single().url.host.endsWith(".fqnovel.com"))
        assertTrue(runCatching { cloud.novelCatalog(credentials, "https://example.invalid/", emptyMap()) }.isFailure)
        assertEquals(1, requests.size)
    }

    @Test
    fun uploadProgressPostsOfficialBodyAndDoesNotRetry() = runBlocking {
        val requests = mutableListOf<okhttp3.Request>()
        val cloud = cloud(requests)
        cloud.uploadProgress(
            credentials,
            WatchHistoryEntity(
                seriesId = "9999999999999999999",
                seriesTitle = "测试",
                cover = "",
                episodeId = "9999999999999999997",
                episodeNumber = 3,
                positionMs = 43_210,
                durationMs = 90_000,
                updatedAt = 1_792_500_000_000,
                source = "APP",
            ),
            episodeCount = 80,
        )

        assertEquals(1, requests.size)
        val request = requests.single()
        assertEquals("POST", request.method)
        assertEquals("/reading/bookapi/read_progress/upload/v1/", request.url.encodedPath)
        assertEquals("application/json; charset=UTF-8", request.body?.contentType().toString())
        val body = JSONObject(request.bodyText())
        assertEquals(1, body.getInt("write_mode"))
        val entry = body.getJSONArray("books").getJSONObject(0)
        assertEquals("9999999999999999999", entry.getString("book_id"))
        assertEquals("9999999999999999997", entry.getString("item_id"))
        assertEquals(3, entry.getInt("vid_index"))
        assertEquals(43_210L, entry.getLong("current_play_time"))
        assertEquals(90_000L, entry.getLong("current_total_time"))
        assertEquals(80, entry.getInt("episode_count"))
        assertEquals(1_792_500_000_000L, entry.getLong("read_timestamp_ms"))
        assertEquals(43_210.0 / 90_000.0, entry.getString("progress_rate").toDouble(), 0.000001)
        assertTrue(request.header("x-ss-stub").orEmpty().isNotBlank())
    }

    @Test
    fun manualMergeUsesOneDecisionTimeForResumeAndHistory() = runBlocking {
        val requests = mutableListOf<okhttp3.Request>()
        val row = WatchHistoryEntity("12345", "测试", "", "23456", 3, 8000, 60000, 100, "APP")
        val phone = row.copy(episodeNumber = 2, updatedAt = 200)
        val writes = manualProgressWrites(listOf(SyncConflict(row.seriesId, row, phone)), 300)
        cloud(requests).uploadWatchRecords(credentials, writes, mapOf(phone.seriesId to phone))
        val resume = JSONObject(requests.first().bodyText()).getJSONArray("books").getJSONObject(0)
        val history = JSONObject(requests.last().bodyText()).getJSONArray("update_datas").getJSONObject(0)
        assertEquals(300L, resume.getLong("read_timestamp_ms"))
        assertEquals(300L, history.getLong("read_timestamp_ms"))
        assertEquals(300L, history.getLong("update_timestamp_ms"))
        assertEquals(8000L, history.getLong("current_play_position"))
        assertEquals(100L, row.updatedAt)
    }

    @Test
    fun missingNextOffsetUsesActualPageLength() = runBlocking {
        val requests = mutableListOf<okhttp3.Request>()
        val service = cloud(requests, responseBody = """{"code":0,"data":{"data_list":[
            {"book_id_str":"12345","vid_str":"23456","vid_index":3}],"has_more":true}}""")
        assertTrue(runCatching { service.history(credentials) }.isFailure)
        assertEquals(listOf("0", "1"), requests.map { it.url.queryParameter("offset") })
    }

    @Test
    fun sparseHistoryUsesServerOffsetsAndPreservesMissingLocalRows() = runBlocking {
        checkSparseHistory(1104, listOf(317, 326, 62), 705)
    }

    @Test
    fun sparseHistoryWithSmallGapStillProtectsLocalRows() = runBlocking {
        checkSparseHistory(1118, listOf(491, 496, 114), 1101)
    }

    private suspend fun checkSparseHistory(total: Int, counts: List<Int>, expected: Int) {
        val offsets = mutableListOf<Int>()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val offset = chain.request().url.queryParameter("offset")!!.toInt()
            offsets.add(offset)
            val count = counts[offset / 500]
            val rows = org.json.JSONArray()
            repeat(count) { n ->
                rows.put(JSONObject().put("book_id", 100000 + offset + n).put("vid_index", 2))
            }
            val data = JSONObject().put("data_list", rows).put("has_more", offset < 1000)
                .put("next_offset", minOf(total, offset + 500)).put("total", total)
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200)
                .message("fixture").body(JSONObject().put("code", 0).put("data", data).toString().toResponseBody()).build()
        }.build()
        val api = RedfruitCloudLibrary(client) {
            VendorConstants.device + mapOf("device_id" to "1905892595378490", "iid" to "1905892595382586")
        }
        val read = api.historyRead(credentials)
        assertEquals(listOf(0, 500, 1000), offsets)
        assertEquals(3, read.pages)
        assertEquals(total, read.reported)
        assertEquals(expected, read.received)
        assertEquals(expected, read.rows.size)
        assertTrue(read.partial)
        val missing = read.rows.first().copy(seriesId = "999999")
        val merged = RedfruitSyncPolicy.mergedHistory(listOf(missing), read.rows, replaceLocal = true,
            preserveLocalIds = if (read.partial) setOf(missing.seriesId) else emptySet())
        assertTrue(missing in merged)
    }

    @Test
    fun terminalCursorRoundingOnlyIgnoredWhenCountsMatch() = runBlocking {
        for (total in listOf(0, 1, 17)) {
            val api = cloud(mutableListOf(), responseBody = """{"code":0,"data":{"data_list":[
                {"book_id_str":"12345","vid_str":"23456","vid_index":3}],
                "has_more":false,"next_offset":500,"total":$total}}""")
            val read = api.historyRead(credentials)
            assertEquals(1, read.received)
            assertEquals(total != 1, read.partial)
        }
    }

    @Test
    fun duplicateSeriesDoNotImplyIncompletePages() {
        assertFalse(HistoryRead(emptyList(), 2, 2, 1, false).partial)
        assertTrue(HistoryRead(emptyList(), 0, 0, 1, true).partial)
        assertFalse(HistoryRead(emptyList(), 0, 0, 1, false).partial)
    }

    @Test
    fun olderButFurtherMergePreservesPlaybackTimeAndUsesCurrentUpdateTime() = runBlocking {
        val requests = mutableListOf<okhttp3.Request>()
        val row = WatchHistoryEntity("12345", "测试", "", "23456", 3, 8000, 60000, 100, "APP")
        val phone = row.copy(episodeNumber = 2, updatedAt = 200)
        val start = System.currentTimeMillis()
        cloud(requests).uploadWatchRecords(credentials, listOf(row), mapOf(phone.seriesId to phone))
        val history = JSONObject(requests.last().bodyText()).getJSONArray("update_datas").getJSONObject(0)
        assertEquals(3, history.getInt("vid_index"))
        assertEquals(row.updatedAt, history.getLong("read_timestamp_ms"))
        assertTrue(history.getLong("update_timestamp_ms") >= start)
    }

    @Test
    fun watchRecordWritesHistoryAndResumeSeparatelyWithoutLosingLargeIds() = runBlocking {
        val requests = mutableListOf<okhttp3.Request>()
        val row = WatchHistoryEntity(
            "7712345678901234567", "测试", "", "7712345678901234568", 4,
            43_210L, 90_000L, 1_792_500_123_456L, "APP", 80,
        )
        cloud(requests).uploadWatchRecords(credentials, listOf(row, row.copy(episodeNumber = 2)))
        assertEquals(
            listOf("/reading/bookapi/read_progress/upload/v1/", "/reading/bookapi/read_history/update/v1/"),
            requests.map { it.url.encodedPath },
        )
        val updates = JSONObject(requests.last().bodyText()).getJSONArray("update_datas")
        assertEquals(1, updates.length())
        val history = updates.getJSONObject(0)
        assertEquals(row.seriesId.toLong(), history.getLong("book_id"))
        assertEquals(row.episodeId.toLong(), history.getLong("vid"))
        assertEquals(row.episodeNumber, history.getInt("vid_index"))
        assertEquals(2, history.getInt("book_type"))
        assertEquals(row.updatedAt, history.getLong("read_timestamp_ms"))
        assertEquals(row.updatedAt, history.getLong("update_timestamp_ms"))
        assertEquals(row.positionMs, history.getLong("current_play_position"))
        assertFalse(history.getBoolean("is_delete"))
        val result = parseHistory(updates).single()
        assertEquals(row.episodeId, result.episodeId)
        assertEquals(row.episodeNumber, result.episodeNumber)
        assertEquals(row.positionMs, result.positionMs)
        assertEquals(row.episodeCount, result.episodeCount)
        assertEquals(row.durationMs, result.durationMs)
    }

    @Test
    fun watchHistoryRejectsPartialFailureAndNeverWritesInvalidIds() = runBlocking {
        val requests = mutableListOf<okhttp3.Request>()
        val row = WatchHistoryEntity("12345", "测试", "", "97531", 1, 9000, 85000, 1_792_500_000_000L, "APP")
        val api = cloud(requests, responseBody = """{"code":0,"data":{"update_fail_datas":[{"book_id_str":"12345"}]}}""")
        assertTrue(runCatching { api.uploadWatchRecords(credentials, listOf(row)) }.exceptionOrNull() is RedfruitCloudException)
        assertEquals(2, requests.size)
        requests.clear()
        val invalid = row.copy(episodeId = "999999999999999999999")
        assertTrue(runCatching { api.uploadWatchRecords(credentials, listOf(invalid)) }.isFailure)
        assertTrue(requests.isEmpty())
    }

    @Test
    fun recentProgressUsesHongguoTvReadBackEndpoint() = runBlocking {
        val requests = mutableListOf<okhttp3.Request>()
        val cloud = cloud(
            requests,
            responseBody = """{"code":0,"data":{"video_data":[{"book_id":"12345","vid":"67890","vid_index":4,"current_play_time":21000,"current_total_time":90000,"last_watch_time":1792500000000,"episode_cnt":80}]}}""",
        )

        val rows = cloud.recentProgress(credentials)

        assertEquals(1, requests.size)
        assertEquals("/reading/bookapi/read_progress/list/v1/", requests.single().url.encodedPath)
        assertEquals("2", requests.single().url.queryParameter("book_types"))
        assertEquals("50", requests.single().url.queryParameter("limit"))
        assertEquals("12345", rows.single().seriesId)
        assertEquals("67890", rows.single().episodeId)
        assertEquals(4, rows.single().episodeNumber)
        assertEquals(21_000L, rows.single().positionMs)
        assertEquals(80, rows.single().episodeCount)
    }

    @Test
    fun parseHistoryKeepsEpisodeCountFromCloudRow() = runBlocking {
        val requests = mutableListOf<okhttp3.Request>()
        val cloud = cloud(
            requests,
            responseBody = """{"code":0,"data":{"data_list":[
                {"book_id_str":"12345","book_name":"示例剧","vid_str":"130","vid_index":130,
                 "current_play_time":59000,"current_total_time":60000,"read_timestamp_ms":2000,
                 "episode_count":130}
            ],"has_more":false}}""",
        )

        val rows = cloud.history(credentials)

        assertEquals(1, rows.size)
        assertEquals(130, rows.single().episodeNumber)
        assertEquals(130, rows.single().episodeCount)
    }

    @Test
    fun multiEpisodeHistoryDoesNotUseWholeSeriesDuration() {
        val data = org.json.JSONArray("""[
            {"book_id":"12345","vid":"54321","vid_index":1,"episode_cnt":173,"duration":12060573,
             "current_total_time":72562,"current_play_position":17321},
            {"book_id":"22345","vid":"64321","vid_index":2,"episode_cnt":173,"duration":12060573},
            {"book_id":"32345","vid":"74321","vid_index":1,"episode_cnt":1,"duration":73562}
        ]""")
        assertEquals(listOf(72_562L, 0L, 73_562L), parseHistory(data).map { it.durationMs })
    }

    @Test
    fun fullHistoryKeepsFurthestEpisodeWhenCloudReturnsDuplicateSeriesRows() = runBlocking {
        val requests = mutableListOf<okhttp3.Request>()
        val cloud = cloud(
            requests,
            responseBody = """{"code":0,"data":{"data_list":[
                {"book_id_str":"12345","book_name":"示例剧","vid_str":"300","vid_index":300,"current_play_time":1000,"current_total_time":10000,"read_timestamp_ms":2000},
                {"book_id_str":"12345","book_name":"示例剧","vid_str":"350","vid_index":350,"current_play_time":500,"current_total_time":10000,"read_timestamp_ms":1000}
            ],"has_more":false}}""",
        )

        val rows = cloud.history(credentials)

        assertEquals(1, requests.size)
        assertEquals(1, rows.size)
        assertEquals(350, rows.single().episodeNumber)
        assertEquals("12345", rows.single().seriesId)
    }

    @Test
    fun historyKeepsFurthestEpisodeWhenCloudReturnsDuplicateSeriesRows() = runBlocking {
        val requests = mutableListOf<okhttp3.Request>()
        val cloud = cloud(
            requests,
            responseBody = """{"code":0,"data":{"data_list":[
                {"book_id_str":"12345","book_name":"示例剧","vid_str":"300","vid_index":300,"current_play_time":1000,"current_total_time":10000,"read_timestamp_ms":2000},
                {"book_id_str":"12345","book_name":"示例剧","vid_str":"350","vid_index":350,"current_play_time":500,"current_total_time":10000,"read_timestamp_ms":1000}
            ],"has_more":false}}""",
        )

        val rows = cloud.history(credentials)

        assertEquals(1, rows.size)
        assertEquals(350, rows.single().episodeNumber)
        assertEquals("12345", rows.single().seriesId)
    }

    @Test
    fun chaseBooksUsesOfficialChaseListPath() = runBlocking {
        val requests = mutableListOf<okhttp3.Request>()
        val cloud = cloud(
            requests,
            responseBody = """{"code":0,"data":{"chase_book_data_list":[
                {"series_id_str":"12345","series_title":"追更剧","episode_cnt":90,
                 "last_serial_count":80,"is_chased_updates":true,
                 "series_cover_url":"https://example.com/a.jpg"}
            ]}}""",
        )

        val rows = cloud.chaseBooks(credentials)

        assertEquals(1, requests.size)
        assertEquals("/reading/bookapi/chase_book/list/v1/", requests.single().url.encodedPath)
        assertEquals("12345", rows.single().seriesId)
        assertEquals(90, rows.single().episodeCount)
        assertEquals(80, rows.single().lastSerialCount)
        assertTrue(rows.single().isChasedUpdates)
    }

    @Test
    fun likedSeriesPostsUgcActionUserGetWithDiggType() = runBlocking {
        val requests = mutableListOf<okhttp3.Request>()
        val cloud = cloud(
            requests,
            responseBody = """{"code":0,"data":{"user_action_list":[
                {"book_id_str":"12345","book_name":"点赞剧","thumb_url":"https://example.com/a.jpg",
                 "episode_cnt":40,"action_time":1792500000000}
            ]}}""",
        )

        val rows = cloud.likedSeries(credentials)

        assertEquals(1, requests.size)
        assertEquals("POST", requests.single().method)
        assertEquals("/reading/ugc/action/user/get/v1/", requests.single().url.encodedPath)
        val body = JSONObject(requests.single().bodyText())
        assertEquals(3, body.getInt("action_type"))
        assertEquals("12345", rows.single().seriesId)
        assertEquals("点赞剧", rows.single().seriesTitle)
        assertEquals(40, rows.single().episodeCount)
    }

    @Test
    fun diggNovelCommentPostsOfficialDiggBody() = runBlocking {
        val requests = mutableListOf<okhttp3.Request>()
        val cloud = cloud(requests)

        cloud.diggNovelComment(
            credentials,
            commentId = "cmt-1001",
            bookId = "9999999999999999999",
            digg = true,
        )
        cloud.diggNovelComment(
            credentials,
            commentId = "cmt-1001",
            bookId = "9999999999999999999",
            digg = false,
        )

        assertEquals(2, requests.size)
        assertEquals("/reading/ugc/novel_comment/digg/v1/", requests[0].url.encodedPath)
        assertEquals("POST", requests[0].method)
        val digg = JSONObject(requests[0].bodyText())
        assertEquals("cmt-1001", digg.getString("comment_id"))
        assertEquals("9999999999999999999", digg.getString("book_id"))
        assertEquals(1, digg.getInt("target_type"))
        assertEquals(1, digg.getInt("digg_type"))
        assertFalse(digg.has("service_id"))
        val undigg = JSONObject(requests[1].bodyText())
        assertEquals(3, undigg.getInt("digg_type"))
        assertEquals(1, undigg.getInt("target_type"))
        assertFalse(undigg.has("service_id"))
    }

    @Test
    fun agreePlayletCommentPostsOfficialDoActionBody() = runBlocking {
        val requests = mutableListOf<okhttp3.Request>()
        val cloud = cloud(requests)

        cloud.agreePlayletComment(credentials, commentId = "7705455371081466649", agree = true)
        cloud.agreePlayletComment(credentials, commentId = "7705455371081466649", agree = false)

        assertEquals(2, requests.size)
        assertEquals("api5-normal-sinfonlineb.fqnovel.com", requests[0].url.host)
        assertEquals("/novel/commentapi/comment/do_action/v1/", requests[0].url.encodedPath)
        assertEquals("POST", requests[0].method)
        assertEquals("4", requests[0].header("Comment-Source"))
        assertEquals("18", requests[0].header("Server-Channel"))
        val agree = JSONObject(requests[0].bodyText())
        assertEquals("7705455371081466649", agree.getString("object_id"))
        assertEquals(2, agree.getInt("object_type"))
        assertEquals(8, agree.getInt("action_type"))
        assertEquals(2, agree.getInt("comment_type"))
        assertEquals(8662, agree.getInt("aid"))
        assertEquals(
            "playlet_comment",
            agree.getJSONObject("business_param")
                .getJSONObject("shark_param")
                .getString("comment_type"),
        )
        val cancel = JSONObject(requests[1].bodyText())
        assertEquals(9, cancel.getInt("action_type"))
    }

    @Test
    fun agreeVideoCommentPostsNewItemDoActionBody() = runBlocking {
        val requests = mutableListOf<okhttp3.Request>()
        val cloud = cloud(requests)

        cloud.agreeVideoComment(credentials, commentId = "7705366843033535257", agree = true)

        assertEquals(1, requests.size)
        assertEquals("/novel/commentapi/comment/do_action/v1/", requests[0].url.encodedPath)
        val body = JSONObject(requests[0].bodyText())
        assertEquals("7705366843033535257", body.getString("object_id"))
        assertEquals(2, body.getInt("object_type"))
        assertEquals(8, body.getInt("action_type"))
        assertEquals(4, body.getInt("comment_type"))
        assertEquals(
            "video_comment",
            body.getJSONObject("business_param")
                .getJSONObject("shark_param")
                .getString("comment_type"),
        )
    }

    @Test
    fun agreePlayletCommentTreatsRepeatDiggAsSuccess() = runBlocking {
        val requests = mutableListOf<okhttp3.Request>()
        val cloud = cloud(requests, responseBody = """{"code":103010,"message":"repeat"}""")
        cloud.agreePlayletComment(credentials, commentId = "7705455371081466649", agree = true)
        assertEquals(1, requests.size)
    }

    @Test
    fun reservationsUsesOfficialSubscribeListPathAndHeat() = runBlocking {
        val requests = mutableListOf<okhttp3.Request>()
        val cloud = cloud(
            requests,
            responseBody = """{"code":0,"data":{"subscribe_items":[
                {"series_id_str":"12345","series_title":"预约剧",
                 "series_cover_url":"https://example.com/a.jpg",
                 "hot_score_text":"5350万热度","is_online":true,
                 "subscribe_time":1792500000000}
            ]}}""",
        )

        val rows = cloud.reservations(credentials)

        assertEquals(1, requests.size)
        assertEquals("/reading/user/subscribe/list/v1/", requests.single().url.encodedPath)
        assertEquals("12345", rows.single().seriesId)
        assertEquals("5350万热度", rows.single().hotText)
        assertEquals(true, rows.single().online)
    }

    @Test
    fun bookshelfFoldersPostsOfficialListPath() = runBlocking {
        val requests = mutableListOf<okhttp3.Request>()
        val cloud = cloud(
            requests,
            responseBody = """{"code":0,"data":{"folders":[
                {"folder_id":1001,"folder_name":"测试夹","item_count":2,"is_publish":true,
                 "items":[{"video_detail":{"series_cover_url":"https://example.com/a.jpg"}}]}
            ],"has_more":false}}""",
        )

        val rows = cloud.bookshelfFolders(credentials)

        assertEquals(1, requests.size)
        assertEquals("POST", requests.single().method)
        assertEquals("/reading/distribution/bookshelf_folder/list/v1/", requests.single().url.encodedPath)
        val body = JSONObject(requests.single().bodyText())
        assertEquals(0, body.getInt("offset"))
        assertEquals(20, body.getInt("count"))
        assertEquals(4, body.getInt("preview_items_limit"))
        assertTrue(body.getBoolean("has_detail"))
        assertEquals(1, rows.size)
        assertEquals(1001L, rows.single().id)
        assertEquals("测试夹", rows.single().name)
        assertEquals(2, rows.single().itemCount)
        assertTrue(rows.single().published)
        assertEquals(1, rows.single().covers.size)
    }

    @Test
    fun createBookshelfFolderPostsOperateTypeCreate() = runBlocking {
        val requests = mutableListOf<okhttp3.Request>()
        val cloud = cloud(requests)

        cloud.createBookshelfFolder(credentials, "新夹", publish = true)

        assertEquals(1, requests.size)
        assertEquals("/reading/distribution/bookshelf_folder/update/v1/", requests.single().url.encodedPath)
        val op = JSONObject(requests.single().bodyText())
            .getJSONArray("operate_data").getJSONObject(0)
        assertEquals(1, op.getInt("operate_type"))
        assertEquals("新夹", op.getString("folder_name"))
        assertTrue(op.getBoolean("is_publish"))
    }

    @Test
    fun updateAndDeleteBookshelfFolderUseOfficialOperateTypes() = runBlocking {
        val requests = mutableListOf<okhttp3.Request>()
        val cloud = cloud(requests)

        cloud.updateBookshelfFolder(credentials, 1001L, "改名", publish = false)
        cloud.deleteBookshelfFolder(credentials, 1001L)

        assertEquals(2, requests.size)
        val update = JSONObject(requests[0].bodyText()).getJSONArray("operate_data").getJSONObject(0)
        assertEquals(3, update.getInt("operate_type"))
        assertEquals(1001L, update.getLong("folder_id"))
        assertEquals("改名", update.getString("folder_name"))
        assertFalse(update.getBoolean("is_publish"))
        val delete = JSONObject(requests[1].bodyText()).getJSONArray("operate_data").getJSONObject(0)
        assertEquals(2, delete.getInt("operate_type"))
        assertEquals(1001L, delete.getLong("folder_id"))
    }

    @Test
    fun addBookshelfFolderItemsPostsItemUpdateOperators() = runBlocking {
        val requests = mutableListOf<okhttp3.Request>()
        val cloud = cloud(requests)

        cloud.addBookshelfFolderItems(credentials, 1001L, listOf("9999999999999999999"))

        assertEquals(1, requests.size)
        assertEquals(
            "/reading/distribution/bookshelf_folder/item/update/v1/",
            requests.single().url.encodedPath,
        )
        val op = JSONObject(requests.single().bodyText()).getJSONArray("operators").getJSONObject(0)
        assertEquals(1, op.getInt("operate_type"))
        assertEquals("9999999999999999999", op.getString("item_id"))
        assertEquals(1001L, op.getLong("folder_id"))
        assertEquals(2, op.getInt("book_type"))
        assertEquals(1, op.getInt("content_type"))
    }

    @Test
    fun removeBookshelfFolderItemsPostsOperateType2() = runBlocking {
        val requests = mutableListOf<okhttp3.Request>()
        val cloud = cloud(requests)

        cloud.removeBookshelfFolderItems(
            credentials,
            1001L,
            listOf(
                RedfruitBookshelfFolderItem(
                    itemId = "9999999999999999999",
                    seriesId = "9999999999999999999",
                    title = "测",
                    cover = "",
                    episodeCount = 10,
                    contentType = 1,
                    bookType = 2,
                ),
            ),
        )

        val op = JSONObject(requests.single().bodyText()).getJSONArray("operators").getJSONObject(0)
        assertEquals(2, op.getInt("operate_type"))
        assertEquals("9999999999999999999", op.getString("item_id"))
        assertEquals(1001L, op.getLong("folder_id"))
        assertEquals(2, op.getInt("book_type"))
        assertEquals(1, op.getInt("content_type"))
    }

    @Test
    fun moveBookshelfFolderItemsPostsOperateType3WithOrigin() = runBlocking {
        val requests = mutableListOf<okhttp3.Request>()
        val cloud = cloud(requests)

        cloud.moveBookshelfFolderItems(
            credentials,
            originFolderId = 1001L,
            targetFolderId = 2002L,
            items = listOf(
                RedfruitBookshelfFolderItem(
                    itemId = "9999999999999999999",
                    seriesId = "9999999999999999999",
                    title = "测",
                    cover = "",
                    episodeCount = 10,
                    contentType = 1,
                    bookType = 2,
                ),
            ),
        )

        val op = JSONObject(requests.single().bodyText()).getJSONArray("operators").getJSONObject(0)
        assertEquals(3, op.getInt("operate_type"))
        assertEquals("9999999999999999999", op.getString("item_id"))
        assertEquals(2002L, op.getLong("folder_id"))
        assertEquals(1001L, op.getLong("origin_folder_id"))
        assertTrue(op.getLong("modify_time") > 0L)
    }

    @Test
    fun validatedFolderNameRejectsBlankAndOverlong() {
        assertEquals("短名", validatedFolderName(" 短名 "))
        assertEquals("0123456789ABCDE", validatedFolderName("0123456789ABCDE"))
        val tooLong = "0123456789ABCDEF"
        val overlong = runCatching { validatedFolderName(tooLong) }.exceptionOrNull()
        assertTrue(overlong is RedfruitCloudException)
        val blank = runCatching { validatedFolderName("   ") }.exceptionOrNull()
        assertTrue(blank is RedfruitCloudException)
    }

    @Test
    fun setFavoriteUsesOfficialVideoShelfPayloadForAddAndRemove() = runBlocking {
        val requests = mutableListOf<okhttp3.Request>()
        val cloud = cloud(requests)

        cloud.setFavorite(credentials, "9999999999999999999", add = true)
        cloud.setFavorite(credentials, "9999999999999999999", add = false)

        assertEquals(2, requests.size)
        val add = JSONObject(requests[0].bodyText())
        assertEquals(false, add.getBoolean("is_cancelled"))
        val addEntry = add.getJSONArray("update_bookshelf_video_list").getJSONObject(0)
        assertEquals("9999999999999999999", addEntry.getString("book_id"))
        assertEquals(2, addEntry.getInt("book_type"))
        assertEquals(0, addEntry.getInt("video_shelf_operate_type"))
        assertTrue(add.has("shark_extra"))

        val remove = JSONObject(requests[1].bodyText())
        val removeEntry = remove.getJSONArray("update_bookshelf_video_list").getJSONObject(0)
        assertEquals(1, removeEntry.getInt("video_shelf_operate_type"))
        assertEquals("", removeEntry.getString("group_name"))
        assertFalse(remove.has("shark_extra"))
    }

    @Test
    fun writeRequestNeverFollowsRedirectOrRetriesTransportFailure() = runBlocking {
        val requests = mutableListOf<okhttp3.Request>()
        val cloud = cloud(requests, responseCode = 307)
        val error = try {
            cloud.setFavorite(credentials, "9999999999999999999", add = true)
            null
        } catch (caught: IOException) {
            caught
        }
        assertTrue(error is RedfruitCloudException)
        assertEquals(1, requests.size)
    }

    @Test
    fun deleteHistoryPostsOfficialReadHistoryUpdateBody() = runBlocking {
        val requests = mutableListOf<okhttp3.Request>()
        val cloud = cloud(
            requests,
            responseBody = """{"code":0,"data":{"update_fail_datas":[]}}""",
        )

        cloud.deleteHistory(
            credentials,
            mapOf("7318247498772674083" to 1_792_500_000_000L),
        )

        assertEquals(1, requests.size)
        val request = requests.single()
        assertEquals("POST", request.method)
        assertEquals("/reading/bookapi/read_history/update/v1/", request.url.encodedPath)
        val body = JSONObject(request.bodyText())
        val items = body.getJSONArray("update_datas")
        assertEquals(1, items.length())
        val entry = items.getJSONObject(0)
        assertEquals(7318247498772674083L, entry.getLong("book_id"))
        assertEquals(2, entry.getInt("book_type"))
        assertTrue(entry.getBoolean("is_delete"))
        assertEquals(0L, entry.getLong("read_timestamp_ms"))
        assertEquals(1_792_500_000_000L, entry.getLong("update_timestamp_ms"))
        assertTrue(request.header("x-ss-stub").orEmpty().isNotBlank())
    }

    @Test
    fun deleteHistoryThrowsWhenServerReportsUpdateFailDatas() = runBlocking {
        val requests = mutableListOf<okhttp3.Request>()
        val cloud = cloud(
            requests,
            responseBody = """{"code":0,"data":{"update_fail_datas":[{"book_id":7318247498772674083}]}}""",
        )

        val error = try {
            cloud.deleteHistory(credentials, mapOf("7318247498772674083" to 1_792_500_000_000L))
            null
        } catch (caught: IOException) {
            caught
        }
        assertTrue(error is RedfruitCloudException)
    }

    @Test
    fun reservationsPageParsesOfficialUserSubscribeItemAndParams() = runBlocking {
        val requests = mutableListOf<okhttp3.Request>()
        val cloud = cloud(
            requests,
            responseBody = """{"code":0,"data":{
                "online_unread_count_text":"2部已上线",
                "online_total_count":2,
                "offline_total_count":5,
                "has_more":true,
                "next_offset":20,
                "session_id":"sess-42",
                "subscribe_items":[
                    {
                        "item_id":"7401112223334445556",
                        "item_type":18,
                        "name":"预热标题",
                        "cover":"https://example.com/upcoming.jpg",
                        "item_desc":"新剧简介",
                        "is_online":true,
                        "has_subscribed":true,
                        "expected_publish_time":1798000000,
                        "expected_rec_text":"12月28日上线",
                        "sub_title_list":[{"content":"86.2万人预约"}],
                        "subscribe_data":{
                            "series_id":"7409998887776665554",
                            "title":"正式上线剧名",
                            "episode_cnt":76,
                            "cover":"https://example.com/online.jpg"
                        }
                    },
                    {
                        "item_id":"7402223334445556667",
                        "item_type":18,
                        "name":"待播新剧",
                        "cover":"https://example.com/coming.jpg",
                        "is_online":false,
                        "has_subscribed":false,
                        "expected_rec_text":"即将上线"
                    }
                ]
            }}""",
        )

        val page = cloud.reservationsPage(
            credentials,
            tab = RedfruitReservationTab.ONLINE,
            offset = 0,
            limit = 20,
            sessionId = "sess-1",
        )

        assertEquals(1, requests.size)
        val url = requests.single().url
        assertEquals("/reading/user/subscribe/list/v1/", url.encodedPath)
        assertEquals("13", url.queryParameter("tab_type"))
        assertEquals("true", url.queryParameter("is_online"))
        assertEquals("1", url.queryParameter("version"))
        assertEquals("0", url.queryParameter("offset"))
        assertEquals("20", url.queryParameter("limit"))
        assertEquals("sess-1", url.queryParameter("session_id"))

        assertEquals("2部已上线", page.onlineUnreadCountText)
        assertEquals(2, page.onlineTotalCount)
        assertEquals(5, page.offlineTotalCount)
        assertTrue(page.hasMore)
        assertEquals(20, page.nextOffset)
        assertEquals("sess-42", page.sessionId)
        assertEquals(2, page.items.size)

        val onlineRow = page.items[0]
        assertEquals("7409998887776665554", onlineRow.seriesId)
        assertEquals("7401112223334445556", onlineRow.subscribeItemId)
        assertEquals("正式上线剧名", onlineRow.seriesTitle)
        assertEquals(76, onlineRow.episodeCount)
        assertEquals(true, onlineRow.online)
        assertTrue(onlineRow.hasSubscribed)
        assertEquals(18, onlineRow.itemType)
        assertEquals("86.2万人预约", onlineRow.hotText)
        assertEquals("新剧简介", onlineRow.description)

        val comingRow = page.items[1]
        assertEquals("7402223334445556667", comingRow.seriesId)
        assertEquals("待播新剧", comingRow.seriesTitle)
        assertEquals(false, comingRow.online)
        assertFalse(comingRow.hasSubscribed)
        assertEquals("即将上线", comingRow.expectedText)
    }

    @Test
    fun pendingLookupDistinguishesAnEmptyListFromAnIncompletePage() = runBlocking {
        suspend fun read(data: String) = cloud(
            mutableListOf(), responseBody = """{"code":0,"data":$data}""",
        ).reservationsPage(credentials, RedfruitReservationTab.COMING)

        assertTrue(read("""{"subscribe_items":[],"has_more":false}""").reliableForLookup)
        assertTrue(read("""{"offline_total_count":0}""").reliableForLookup)
        assertFalse(read("""{"has_more":false}""").reliableForLookup)
        assertFalse(read("""{"subscribe_items":[],"has_more":true,"next_offset":20}""").reliableForLookup)
        assertFalse(read("""{"subscribe_items":[{}],"has_more":false}""").reliableForLookup)
        val stalled = read("""{"subscribe_items":[{"item_id":"7401112223334445556","name":"测试剧","cover":"https://example.com/test.jpg"}],"has_more":true,"next_offset":0}""")
        assertEquals(1, stalled.items.size)
        assertFalse(stalled.hasMore)
        assertFalse(stalled.reliableForLookup)
    }

    @Test
    fun reservationUnreadSummaryUsesTabType11() = runBlocking {
        val requests = mutableListOf<okhttp3.Request>()
        val cloud = cloud(
            requests,
            responseBody = """{"code":0,"data":{"online_unread_count_text":"3部已上线"}}""",
        )

        val summary = cloud.reservationUnreadSummary(credentials)

        assertEquals("3部已上线", summary)
        assertEquals("11", requests.single().url.queryParameter("tab_type"))
        assertEquals("1", requests.single().url.queryParameter("version"))
    }

    @Test
    fun setReservationAndDeleteReservationsPostOfficialBodies() = runBlocking {
        val requests = mutableListOf<okhttp3.Request>()
        val cloud = cloud(requests)

        cloud.setReservation(credentials, seriesId = "7401112223334445556", subscribe = true, itemType = 18)
        cloud.setReservation(credentials, seriesId = "7401112223334445556", subscribe = false, itemType = 18)
        cloud.deleteReservations(credentials, itemIds = listOf("7401112223334445556"), isOnline = true)

        assertEquals(3, requests.size)
        assertEquals("/reading/bookapi/search/uncover_subscribe/v1/", requests[0].url.encodedPath)
        assertEquals("POST", requests[0].method)
        val sub = JSONObject(requests[0].bodyText())
        assertEquals(7401112223334445556L, sub.getLong("item_id"))
        assertEquals("7401112223334445556", sub.getString("item_id_str"))
        assertEquals(18, sub.getInt("item_type"))
        assertEquals(1, sub.getInt("op_type"))

        val cancel = JSONObject(requests[1].bodyText())
        assertEquals(2, cancel.getInt("op_type"))

        assertEquals("/reading/user/subscribe/delete/v1/", requests[2].url.encodedPath)
        val del = JSONObject(requests[2].bodyText())
        assertEquals("7401112223334445556", del.getJSONArray("item_id").getString(0))
        assertFalse(del.getBoolean("all_select"))
        assertTrue(del.getBoolean("is_online"))
        assertEquals(13, del.getInt("tab_type"))
    }

    @Test
    fun discoverReservationsFallsBackToEditorCanSubscribeWhenPrimaryEmpty() = runBlocking {
        val requests = mutableListOf<okhttp3.Request>()
        val responses = ArrayDeque(
            listOf(
                """{"code":0,"data":{"subscribe_items":[],"has_more":false}}""",
                """{"code":0,"data":{"subscribe_items":[{"item_id":"7405556667778889991","name":"精选待播","cover":"https://example.com/editor.jpg","is_online":false,"has_subscribed":false}],"has_more":false}}""",
            ),
        )
        val interceptor = Interceptor { chain ->
            requests += chain.request()
            Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("fixture")
                .body(responses.removeFirst().toResponseBody())
                .build()
        }
        val registered = VendorConstants.device + mapOf(
            "device_id" to "1905892595378490",
            "iid" to "1905892595382586",
        )
        val cloud = RedfruitCloudLibrary(OkHttpClient.Builder().addInterceptor(interceptor).build()) { registered }

        val (tabUsed, page) = cloud.discoverReservations(credentials, offset = 0)

        assertEquals(2, requests.size)
        assertEquals("2", requests[0].url.queryParameter("tab_type"))
        assertEquals("8", requests[1].url.queryParameter("tab_type"))
        assertEquals(RedfruitReservationTab.EDITOR_DISCOVER, tabUsed)
        assertEquals("7405556667778889991", page.items.single().seriesId)
    }

    @Test
    fun officialReaderKeyAndFullChapterUseAccountSessionAndPassThroughBizCodes() = runBlocking {
        val requests = mutableListOf<okhttp3.Request>()
        val responses = ArrayDeque(
            listOf(
                200 to """{"code":500003,"message":"degrade"}""",
                200 to """{"code":101009,"message":"no permission"}""",
                401 to """{"code":401}""",
            ),
        )
        val interceptor = Interceptor { chain ->
            requests += chain.request()
            val (status, body) = responses.removeFirst()
            Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(status)
                .message("fixture")
                .body(body.toResponseBody())
                .build()
        }
        val registered = VendorConstants.device + mapOf(
            "device_id" to "1905892595378490",
            "iid" to "1905892595382586",
        )
        val cloud = RedfruitCloudLibrary(OkHttpClient.Builder().addInterceptor(interceptor).build()) { registered }

        assertEquals("1905892595378490", cloud.deviceId())
        val regResp = cloud.registerReaderKey(credentials, JSONObject().put("content", "abc").put("keyver", 1))
        assertEquals(500003, regResp.getInt("code"))
        assertEquals("POST", requests[0].method)
        assertEquals("/reading/crypt/registerkey", requests[0].url.encodedPath)
        assertTrue(requests[0].header("Cookie").orEmpty().contains("sessionid=fixture"))
        assertEquals("token-fixture", requests[0].header("X-Tt-Token"))
        assertTrue(requests[0].header("x-ss-stub").orEmpty().isNotBlank())

        val chapterResp = cloud.novelChapterFull(
            credentials,
            mapOf("book_id" to "7143038691944959011", "item_id" to "7210342663218790964", "key_register_ts" to "0"),
        )
        assertEquals(101009, chapterResp.getInt("code"))
        assertEquals("GET", requests[1].method)
        assertEquals("/reading/reader/full/v", requests[1].url.encodedPath)
        assertEquals("7143038691944959011", requests[1].url.queryParameter("book_id"))
        assertEquals("7210342663218790964", requests[1].url.queryParameter("item_id"))
        assertTrue(requests[1].header("Cookie").orEmpty().contains("sessionid=fixture"))
        assertEquals("token-fixture", requests[1].header("X-Tt-Token"))

        val rejected = runCatching { cloud.novelChapterFull(credentials, mapOf("book_id" to "1", "item_id" to "2")) }
            .exceptionOrNull() as? RedfruitCloudException
        assertTrue(rejected?.authenticationRejected == true)
    }

    @Test
    fun passportUserIdParsesNumericUidAndReturnsNullOnExpiredMessage() = runBlocking {
        val requests = mutableListOf<okhttp3.Request>()
        val responses = ArrayDeque(
            listOf(
                """{"message":"success","data":{"user_id":7705824595416190014,"user_id_str":"7705824595416190014"}}""",
                """{"message":"error","data":{"error_code":13,"user_id":0}}""",
            ),
        )
        val interceptor = Interceptor { chain ->
            requests += chain.request()
            Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("fixture")
                .body(responses.removeFirst().toResponseBody())
                .build()
        }
        val registered = VendorConstants.device + mapOf(
            "device_id" to "1905892595378490",
            "iid" to "1905892595382586",
        )
        val cloud = RedfruitCloudLibrary(OkHttpClient.Builder().addInterceptor(interceptor).build()) { registered }

        assertEquals("7705824595416190014", cloud.passportUserId(credentials))
        assertEquals("/passport/account/info/v2/", requests[0].url.encodedPath)
        assertTrue(requests[0].header("Cookie").orEmpty().contains("sessionid=fixture"))
        assertEquals(null, cloud.passportUserId(credentials))
    }

    private fun cloud(
        requests: MutableList<okhttp3.Request>,
        responseCode: Int = 200,
        responseBody: String = """{"code":0,"data":{}}""",
    ): RedfruitCloudLibrary {
        val interceptor = Interceptor { chain ->
            requests += chain.request()
            Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(responseCode)
                .message("fixture")
                .body(responseBody.toResponseBody())
                .build()
        }
        val client = OkHttpClient.Builder()
            .addInterceptor(interceptor)
            .build()
        val registered = VendorConstants.device + mapOf(
            "device_id" to "1905892595378490",
            "iid" to "1905892595382586",
        )
        return RedfruitCloudLibrary(client) { registered }
    }

    private fun okhttp3.Request.bodyText(): String {
        val buffer = Buffer()
        body!!.writeTo(buffer)
        return buffer.readUtf8()
    }

    private companion object {
        val credentials = RedfruitCredentials("sessionid=fixture", "token-fixture")
    }
}
