package com.hongguo.watch.data.redfruit

import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class NovelCloudRecordsTest {
    private fun history(id: String, type: Int = 0, time: Long = 100) =
        JSONObject().put("book_id", id).put("book_name", "测试").put("book_type", type)
            .put("read_timestamp_ms", time).put("update_timestamp_ms", time)
    private fun page(rows: List<JSONObject>, more: Boolean = false) = JSONObject().put("data",
        JSONObject().put("data_list", JSONArray(rows)).put("has_more", more))
    private fun shelf(ids: Collection<String>) = JSONObject().put("data", JSONObject()
        .put("book_shelf_info_all", JSONArray(ids.map { history(it) })))

    @Test fun batchRemovalIsTypedAndHonorsBothFailureLists() = runBlocking {
        val selected = (100001..100102).map { it.toString() }.toSet()
        var reads = 0
        val sizes = mutableListOf<Int>()
        val service = NovelCloudRecords { path, _, body ->
            if (body == null) shelf(if (reads++ == 0) selected else emptySet()) else {
                assertEquals("/reading/bookapi/bookshelf/delete/v1/", path)
                val payload = JSONObject(String(body))
                assertFalse(payload.has("book_id"))
                val list = payload.getJSONArray("identify_data")
                sizes.add(list.length())
                for (i in 0 until list.length()) {
                    val row = list.getJSONObject(i)
                    assertEquals(0, row.getInt("book_type"))
                    assertTrue(row.getLong("modify_time") > 0)
                    assertTrue(row.getString("book_id") in selected)
                }
                if (sizes.size == 1) JSONObject().put("error_identify_data", JSONArray().put(history("100001")))
                    .put("retryable_identify_data", JSONArray().put(history("100002"))) else JSONObject()
            }
        }
        assertEquals(selected - setOf("100001","100002"), service.remove(NovelRecordKind.SHELF, selected, emptyMap()))
        assertEquals(listOf(50,50,2), sizes)
    }

    @Test fun historyPreservesOtherTypesAndNewerReads() = runBlocking {
        val first = "7123456789012345678"
        val next = "7123456789012345679"
        var changed = false
        var written = false
        val service = NovelCloudRecords { path, params, body ->
            if (body == null) {
                assertEquals("0", params["book_type"])
                if (params["offset"] == "0") page(listOf(history("100001", 1), history("100002", 2)), true)
                else {
                    assertEquals("2", params["offset"])
                    val rows = mutableListOf(history(next, time = if (changed) 200 else 100))
                    if (!written) rows.add(history(first))
                    page(rows)
                }
            } else {
                assertEquals("/reading/bookapi/read_history/update/v1/", path)
                val updates = JSONObject(String(body)).getJSONArray("update_datas")
                assertEquals(1, updates.length())
                val row = updates.getJSONObject(0)
                assertEquals(first.toLong(), row.getLong("book_id"))
                assertTrue(row.getBoolean("is_delete"))
                assertEquals(100L, row.getLong("read_timestamp_ms"))
                assertEquals(0, row.getInt("book_type"))
                written = true
                JSONObject()
            }
        }
        val initial = service.history().associateBy { it.book.id }
        assertEquals(setOf(first, next), initial.keys)
        changed = true
        assertEquals(setOf(first), service.remove(NovelRecordKind.HISTORY, initial.keys, initial))
    }

    @Test fun noWriteReplayOrFalseSuccessOnTimeout() = runBlocking {
        var writes = 0
        val service = NovelCloudRecords { _, _, body ->
            if (body != null) { writes++; throw IOException() }
            shelf(setOf("100001"))
        }
        assertTrue(service.remove(NovelRecordKind.SHELF, setOf("100001"), emptyMap()).isEmpty())
        assertEquals(1, writes)
    }

    @Test fun delayedShelfReadbackConfirmsWithoutSecondWrite() = runBlocking {
        val selected = setOf("100001")
        var reads = 0
        var writes = 0
        val api = NovelCloudRecords { _, _, body ->
            if (body != null) { writes++; JSONObject() }
            else shelf(if (++reads <= 3) selected else emptySet())
        }
        assertEquals(selected, api.remove(NovelRecordKind.SHELF, selected, emptyMap()))
        assertEquals(1, writes)
        assertEquals(4, reads)
    }

    @Test fun lostAcknowledgementRequiresConsistentAbsence() = runBlocking {
        val selected = setOf("100001")
        var reads = 0
        var writes = 0
        val api = NovelCloudRecords { _, _, body ->
            if (body != null) { writes++; throw IOException("lost response") }
            else shelf(if (++reads == 1) selected else emptySet())
        }
        assertEquals(selected, api.remove(NovelRecordKind.SHELF, selected, emptyMap()))
        assertEquals(3, reads)
        assertEquals(1, writes)
    }

    @Test fun transientVerificationFailureRetriesOnlyTheRead() = runBlocking {
        val selected = setOf("100001")
        var reads = 0
        var writes = 0
        val api = NovelCloudRecords { _, _, body ->
            if (body != null) { writes++; JSONObject() }
            else when (++reads) {
                1 -> shelf(selected)
                2 -> throw IOException()
                else -> shelf(emptySet())
            }
        }
        assertEquals(selected, api.remove(NovelRecordKind.SHELF, selected, emptyMap()))
        assertEquals(1, writes)
    }

    @Test fun rateLimitDoesNotRetryOrClaimSuccess() = runBlocking {
        val selected = setOf("100001")
        var calls = 0
        val api = NovelCloudRecords { _, _, body ->
            calls++
            if (body != null) throw RedfruitCloudException("rate limited", httpStatus = 429)
            shelf(selected)
        }
        val error = runCatching { api.remove(NovelRecordKind.SHELF, selected, emptyMap()) }.exceptionOrNull()
        assertEquals(429, (error as RedfruitCloudException).httpStatus)
        assertEquals(2, calls)
    }

    private fun emptySnapshot() = JSONObject().put("is_all", true).put("server_time", 12345)
        .put("limit", 500).put("fold_except_recent_n_days", 30)

    @Test fun lastBookCanReturnMetadataOnly() = runBlocking {
        val selected = setOf("100001")
        var writes = 0
        var reads = 0
        val api = NovelCloudRecords { _, _, body ->
            if (body != null) { writes++; JSONObject() }
            else if (++reads == 1) shelf(selected)
            else JSONObject().put("data", emptySnapshot())
        }
        assertEquals(selected, api.remove(NovelRecordKind.SHELF, selected, emptyMap()))
        assertEquals(2, reads)
        assertEquals(1, writes)
    }

    @Test fun unsafeEmptySnapshotsCannotTriggerLocalCleanup() = runBlocking {
        for (data in listOf(JSONObject(), emptySnapshot().put("is_all", false),
            emptySnapshot().put("has_more", true), emptySnapshot().put("book_shelf_info_all", "bad"),
            emptySnapshot().put("book_shelf_info_update", JSONObject()), emptySnapshot().put("unexpected", JSONArray()))) {
            var writes = 0
            val api = NovelCloudRecords { _, _, body ->
                if (body != null) { writes++; JSONObject() }
                else if (writes == 0) shelf(setOf("100001"))
                else JSONObject().put("data", data)
            }
            assertTrue(runCatching { api.remove(NovelRecordKind.SHELF, setOf("100001"), emptyMap()) }.isFailure)
            assertEquals(1, writes)
        }
    }

    @Test fun malformedResponseCannotConfirmLocalCleanup() = runBlocking {
        var posted = false
        val service = NovelCloudRecords { _, _, body ->
            if (body != null) posted = true
            if (posted) JSONObject() else shelf(setOf("100001"))
        }
        assertTrue(runCatching { service.remove(NovelRecordKind.SHELF, setOf("100001"), emptyMap()) }.isFailure)
        assertTrue(posted)
    }

    @Test fun historyReadbackMustActuallyChange() = runBlocking {
        var writes = 0
        val service = NovelCloudRecords { _, _, body ->
            if (body != null) { writes++; JSONObject() } else page(listOf(history("100001")))
        }
        val initial = service.history().associateBy { it.book.id }
        assertTrue(service.remove(NovelRecordKind.HISTORY, initial.keys, initial).isEmpty())
        assertEquals(1, writes)
    }
}
