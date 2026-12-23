// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.data.redfruit

import com.hongguo.watch.data.reader.Novel
import com.hongguo.watch.data.reader.ReadingSync
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException

internal data class NovelHistory(val book: Novel, val readMs: Long, val changedMs: Long)
internal enum class NovelRecordKind { SHELF, HISTORY }
internal enum class RemovalIssue { CHANGED, MISSING, REJECTED, UNCONFIRMED }

/** Explicit text-book operations only. Progress, video and listening records are separate. */
internal class NovelCloudRecords(
    private val call: suspend (String, Map<String, String>, ByteArray?) -> JSONObject,
) {
    suspend fun history(): List<NovelHistory> {
        val rows = linkedMapOf<String, NovelHistory>()
        val pages = hashSetOf<List<String>>()
        var offset = 0
        repeat(32) {
            val answer = call("/reading/bookapi/read_history/list/v1/", mapOf(
                "book_type" to "0", "offset" to offset.toString(), "limit" to "100",
                "full_field" to "true", "query_soft_deleted" to "false",
                "is_first_load" to (offset == 0).toString(),
            ), null)
            val data = answer.optJSONObject("data") ?: invalid()
            val list = data.optJSONArray("data_list") ?: invalid()
            val page = mutableListOf<String>()
            for (i in 0 until list.length()) {
                val row = list.optJSONObject(i) ?: invalid()
                val id = row.optString("book_id_str").ifBlank { row.optString("book_id") }
                page += id
                if (!row.has("book_type") || id.isBlank()) invalid()
                if (row.optInt("book_type", -1) != 0 || row.flag("is_delete") ||
                    row.flag("is_listen_mode") || row.flag("is_interactive_game")) continue
                val book = ReadingSync.parseBook(row) ?: continue
                val read = row.optLong("read_timestamp_ms")
                val changed = row.optLong("update_timestamp_ms", read)
                if (read <= 0 || id.toLongOrNull() == null) invalid()
                if (changed >= (rows[id]?.changedMs ?: 0)) rows[id] = NovelHistory(book, read, changed)
            }
            if (!data.flag("has_more")) return rows.values.sortedByDescending { it.readMs }
            if (page.isEmpty() || !pages.add(page)) invalid()
            offset = data.optInt("next_offset").takeIf { it > offset } ?: (offset + list.length())
        }
        invalid()
    }

    private suspend fun shelf(): Set<String> {
        val root = call("/reading/bookapi/bookshelf/list/v1/", mapOf("server_time" to "0"), null)
        val data = root.optJSONObject("data") ?: invalid()
        if (data.flag("has_more") || (data.has("is_all") && !data.flag("is_all"))) invalid()
        // The last removal returns a full snapshot with metadata only, omitting the array.
        // Never infer absence from an incomplete, unknown, or malformed response.
        val list = data.optJSONArray("book_shelf_info_all") ?: data.optJSONArray("book_shelf_info")
            ?: data.optJSONObject("book_shelf_info_update")?.optJSONArray("book_shelf_info")
        if (list == null) {
            val metadata = setOf("is_all", "server_time", "limit", "fold_except_recent_n_days", "has_more")
            if (data.opt("is_all") == true && data.optLong("server_time", 0) > 0 &&
                data.opt("limit") is Number && data.opt("fold_except_recent_n_days") is Number &&
                data.keys().asSequence().all { it in metadata } &&
                (!data.has("has_more") || data.opt("has_more") == false)
            ) return emptySet()
            invalid()
        }
        return buildSet {
            for (i in 0 until list.length()) {
                val row = list.optJSONObject(i) ?: invalid()
                if (!row.has("book_type")) invalid()
                if (row.optInt("book_type", -1) != 0 || row.flag("is_delete")) continue
                val id = row.optString("book_id")
                if (!Novel.ID.matches(id)) invalid()
                add(id)
            }
        }
    }

    /** Only return IDs absent on read-back. Never replay a write after ambiguous failure. */
    suspend fun remove(
        kind: NovelRecordKind, ids: Set<String>, expected: Map<String, NovelHistory>,
        report: (String) -> Unit = {}, onIssue: (RemovalIssue) -> Unit = {},
    ): Set<String> {
        if (ids.isEmpty()) return emptySet()
        require(ids.all { Novel.ID.matches(it) && it.toLongOrNull() != null })
        val shelfMode = kind == NovelRecordKind.SHELF
        suspend fun <T> preflight(load: suspend () -> T): T = try {
            load()
        } catch (e: IOException) {
            report("preflight=${SyncIssue.classify(e)}")
            if (!SyncIssue.classify(e).reconnectable) throw e
            delay(450)
            load()
        }
        val current = if (shelfMode) emptyMap() else preflight { history().associateBy { it.book.id } }
        val present = if (shelfMode) preflight { shelf() } else current.keys
        val eligible = ids.filter { id ->
            id in present && (shelfMode || current[id]?.let { now ->
                val old = expected[id]
                old != null && old.book.id == id && old.readMs == now.readMs && old.changedMs == now.changedMs
            } == true)
        }
        val missing = ids.count { it !in present }
        val changed = ids.size - missing - eligible.size
        report("requested=${ids.size} eligible=${eligible.size} missing=$missing changed=$changed")
        if (missing > 0) onIssue(RemovalIssue.MISSING)
        if (changed > 0) onIssue(RemovalIssue.CHANGED)
        val accepted = mutableSetOf<String>()
        val uncertain = mutableSetOf<String>()
        for (batch in eligible.chunked(50)) {
            val entries = JSONArray()
            val now = System.currentTimeMillis()
            for (id in batch) {
                val row = JSONObject().put("book_type", 0)
                if (shelfMode) {
                    row.put("book_id", id).put("modify_time", now)
                } else {
                    row.put("book_id", id.toLong()).put("is_delete", true)
                        .put("read_timestamp_ms", current.getValue(id).readMs).put("update_timestamp_ms", now)
                }
                entries.put(row)
            }
            val path = if (shelfMode) "/reading/bookapi/bookshelf/delete/v1/" else "/reading/bookapi/read_history/update/v1/"
            val body = JSONObject().put(if (shelfMode) "identify_data" else "update_datas", entries)
            val response = try {
                call(path, emptyMap(), body.toString().toByteArray())
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (e: IOException) {
                val issue = SyncIssue.classify(e)
                report("write=$issue size=${batch.size}")
                if (issue == SyncIssue.RATE_LIMIT || issue == SyncIssue.SESSION) throw e
                // A lost response can follow a committed write. Only re-read, never resend it.
                if (issue.reconnectable || ((e as? RedfruitCloudException)?.httpStatus ?: 0) in 500..599) {
                    accepted.addAll(batch)
                    uncertain.addAll(batch)
                } else {
                    onIssue(RemovalIssue.REJECTED)
                }
                break
            }
            val failed = mutableSetOf<String>()
            for (section in listOfNotNull(response, response.optJSONObject("data"))) {
                for (key in listOf("error_identify_data", "retryable_identify_data", "update_fail_datas")) {
                    if (section.isNull(key)) continue
                    val errors = section.optJSONArray(key) ?: invalid()
                    for (i in 0 until errors.length()) {
                        val id = errors.optJSONObject(i)?.optString("book_id") ?: invalid()
                        if (id !in batch) invalid()
                        failed.add(id)
                    }
                }
            }
            report("write=ok size=${batch.size} rejected=${failed.size}")
            if (failed.isNotEmpty()) onIssue(RemovalIssue.REJECTED)
            accepted.addAll(batch - failed)
        }
        if (accepted.isEmpty()) return emptySet()
        val waits = longArrayOf(0, 850, 1600)
        var confirmed = emptySet<String>()
        var previouslyAbsent = emptySet<String>()
        for ((attempt, wait) in waits.withIndex()) {
            if (wait > 0) delay(wait)
            val remaining = try {
                if (shelfMode) shelf() else history().mapTo(hashSetOf()) { it.book.id }
            } catch (e: IOException) {
                val issue = SyncIssue.classify(e)
                report("check=$attempt error=$issue")
                if (!issue.reconnectable || attempt == waits.lastIndex) throw e
                continue
            }
            val absent = accepted - remaining
            // A lost acknowledgement needs two consistent snapshots before local cleanup.
            confirmed = absent.filterTo(hashSetOf()) { it !in uncertain || it in previouslyAbsent }
            previouslyAbsent = absent
            report("check=$attempt confirmed=${confirmed.size} expected=${accepted.size}")
            if (confirmed.size == accepted.size) break
        }
        if (confirmed.size != accepted.size) onIssue(RemovalIssue.UNCONFIRMED)
        return confirmed
    }

    private fun JSONObject.flag(key: String) = optBoolean(key) || optInt(key) == 1
    private fun invalid(): Nothing = throw RedfruitCloudException("红果未返回完整的书籍列表")
}
