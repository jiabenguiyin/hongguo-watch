// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.data

import android.content.Context
import com.hongguo.watch.data.sync.EncryptedSessionFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/** Independent, device-only, encrypted answer history. No server or login session identifiers. */
internal class XiaoguoHistory(private val context: Context) {
    data class Entry(val question: String, val answer: String)
    private val lock = Mutex()
    private fun file(owner: String): EncryptedSessionFile {
        val key = ViewingInterestStore.key(owner)
        return EncryptedSessionFile(context, "xiaoguo-$key", "xiaoguo_history_$key")
    }

    suspend fun read(owner: String) = withContext(Dispatchers.IO) {
        lock.withLock { decode(file(owner).read()) }
    }

    suspend fun add(owner: String, entry: Entry) = withContext(Dispatchers.IO) {
        lock.withLock {
            val output = file(owner)
            val entries = (listOf(entry) + decode(output.read())).distinct().take(LIMIT)
            output.write(encode(entries))
        }
    }

    suspend fun clear(owner: String) = withContext(Dispatchers.IO) {
        lock.withLock { file(owner).clear() }
    }

    companion object {
        private const val LIMIT = 12
        internal fun encode(rows: List<Entry>): JSONObject {
            val array = JSONArray()
            for (row in rows.take(LIMIT)) {
                val pair = JSONArray().put(row.question.take(512)).put(row.answer.take(12_000))
                if (array.toString().toByteArray().size + pair.toString().toByteArray().size > 60 * 1024) break
                array.put(pair)
            }
            return JSONObject().put("answers", array)
        }

        internal fun decode(root: JSONObject?): List<Entry> = buildList {
            val rows = root?.optJSONArray("answers") ?: return@buildList
            for (n in 0 until minOf(LIMIT, rows.length())) {
                val pair = rows.optJSONArray(n) ?: continue
                val question = pair.opt(0) as? String ?: continue
                val answer = pair.opt(1) as? String ?: continue
                if (question.isNotBlank() && answer.isNotBlank()) add(Entry(question, answer))
            }
        }
    }
}
