package com.hongguo.watch.data.audio

import android.content.Context
import com.hongguo.watch.data.model.Audiobook
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.charset.StandardCharsets

data class AudiobookHistoryEntry(
    val book: Audiobook,
    val chapterId: String,
    val chapterIndex: Int,
    val chapterTitle: String,
    val positionMs: Long,
    val durationMs: Long,
    val toneId: Long,
    val toneLabel: String = "",
    val speed: Float = 1.0f,
    val updatedAtMs: Long = System.currentTimeMillis(),
)

/**
 * 听书本地收听历史与断点续听存储（纯 File + 临时文件原子替换，便于 JVM 单测）。
 */
class AudiobookHistoryStore(private val file: File) {
    constructor(context: Context) : this(
        File(context.applicationContext.noBackupFilesDir, FILE_NAME),
    )

    private val lock = Any()
    private val pending = java.util.concurrent.ConcurrentHashMap<String, AudiobookHistoryEntry>()

    fun list(): List<AudiobookHistoryEntry> = synchronized(lock) {
        readLocked().sortedByDescending { it.updatedAtMs }
    }

    fun get(bookId: String): AudiobookHistoryEntry? =
        pending[bookId] ?: synchronized(lock) { readLocked().firstOrNull { it.book.id == bookId } }

    /** Reserve the new user intent before dispatching IO. Slow writes cannot undo a rewind or chapter switch. */
    internal fun stage(entry: AudiobookHistoryEntry): () -> Unit {
        pending[entry.book.id] = entry
        return {
            synchronized(lock) {
                if (pending[entry.book.id] === entry) {
                    try { commit(entry) } finally { pending.remove(entry.book.id, entry) }
                }
            }
        }
    }

    fun save(entry: AudiobookHistoryEntry) = synchronized(lock) {
        pending.remove(entry.book.id)
        commit(entry)
    }

    private fun commit(entry: AudiobookHistoryEntry) {
        val current = readLocked().filterNot { it.book.id == entry.book.id }.toMutableList()
        current.add(0, entry)
        writeLocked(current.take(MAX_ENTRIES))
    }

    fun remove(bookId: String) = synchronized(lock) {
        pending.remove(bookId)
        val next = readLocked().filterNot { it.book.id == bookId }
        writeLocked(next)
    }

    fun clear() = synchronized(lock) {
        pending.clear()
        writeLocked(emptyList())
    }

    private fun readLocked(): List<AudiobookHistoryEntry> {
        if (!file.isFile || file.length() <= 0L) return emptyList()
        return runCatching {
            val root = JSONObject(file.readText(StandardCharsets.UTF_8))
            val arr = root.optJSONArray("entries") ?: return@runCatching emptyList()
            buildList(arr.length()) {
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val bookId = obj.optString("bookId").trim()
                    val title = obj.optString("title").trim()
                    if (bookId.isEmpty() || title.isEmpty()) continue
                    val tagsArr = obj.optJSONArray("tags")
                    val tags = buildList {
                        if (tagsArr != null) {
                            for (t in 0 until tagsArr.length()) {
                                tagsArr.optString(t).trim().takeIf { it.isNotEmpty() }?.let { add(it) }
                            }
                        }
                    }
                    add(
                        AudiobookHistoryEntry(
                            book = Audiobook(
                                id = bookId,
                                title = title,
                                cover = obj.optString("cover"),
                                author = obj.optString("author"),
                                abstractText = obj.optString("abstractText"),
                                chapterCount = obj.optInt("chapterCount", 0).coerceAtLeast(0),
                                score = obj.optString("score"),
                                listenCountText = obj.optString("listenCountText"),
                                tags = tags,
                                bookType = obj.optInt("bookType", 1),
                                isHumanNarrated = obj.optBoolean("isHumanNarrated", false),
                            ),
                            chapterId = obj.optString("chapterId"),
                            chapterIndex = obj.optInt("chapterIndex", 1).coerceAtLeast(1),
                            chapterTitle = obj.optString("chapterTitle"),
                            positionMs = obj.optLong("positionMs", 0L).coerceAtLeast(0L),
                            durationMs = obj.optLong("durationMs", 0L).coerceAtLeast(0L),
                            toneId = obj.optLong("toneId", 0L),
                            toneLabel = obj.optString("toneLabel"),
                            speed = obj.optDouble("speed", 1.0).toFloat().coerceIn(0.75f, 2.0f),
                            updatedAtMs = obj.optLong("updatedAtMs", 0L),
                        ),
                    )
                }
            }
        }.getOrDefault(emptyList())
    }

    private fun writeLocked(entries: List<AudiobookHistoryEntry>) {
        val arr = JSONArray()
        for (e in entries) {
            arr.put(
                JSONObject()
                    .put("bookId", e.book.id)
                    .put("title", e.book.title)
                    .put("cover", e.book.cover)
                    .put("author", e.book.author)
                    .put("abstractText", e.book.abstractText)
                    .put("chapterCount", e.book.chapterCount)
                    .put("score", e.book.score)
                    .put("listenCountText", e.book.listenCountText)
                    .put("tags", JSONArray(e.book.tags))
                    .put("bookType", e.book.bookType)
                    .put("isHumanNarrated", e.book.isHumanNarrated)
                    .put("chapterId", e.chapterId)
                    .put("chapterIndex", e.chapterIndex)
                    .put("chapterTitle", e.chapterTitle)
                    .put("positionMs", e.positionMs)
                    .put("durationMs", e.durationMs)
                    .put("toneId", e.toneId)
                    .put("toneLabel", e.toneLabel)
                    .put("speed", e.speed.toDouble())
                    .put("updatedAtMs", e.updatedAtMs),
            )
        }
        val payload = JSONObject().put("v", 1).put("entries", arr).toString()
        runCatching {
            file.parentFile?.mkdirs()
            val tmp = File(file.parentFile, "${file.name}.tmp")
            tmp.writeText(payload, StandardCharsets.UTF_8)
            if (!tmp.renameTo(file)) {
                tmp.copyTo(file, overwrite = true)
                tmp.delete()
            }
        }
    }

    companion object {
        private const val FILE_NAME = "audiobook_history.json"
        private const val MAX_ENTRIES = 80
    }
}
