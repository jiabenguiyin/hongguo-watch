// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.data.reader

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStreamWriter
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.Locale

internal open class InvalidReaderFile(message: String) : IOException(message)
internal open class InvalidBook(message: String) : InvalidReaderFile(message)

internal data class TextChapter(val name: String, val start: Int)

internal data class LocalBook(
    val id: String,
    val title: String,
    val author: String,
    val format: String,
    val length: Int,
    val chapters: List<TextChapter>,
) {
    fun chapterAt(offset: Int): Int {
        val match = chapters.binarySearchBy(offset) { it.start }
        return if (match >= 0) match else (-match - 2).coerceAtLeast(0)
    }

    fun chapterEnd(index: Int) = chapters.getOrNull(index + 1)?.start ?: length
}

internal data class ShelfSummary(val id: String, val title: String, val author: String, val format: String, val count: Int)

internal data class ImportResult(val book: LocalBook, val duplicate: Boolean)

/**
 * Only called from worker threads. The original stays with the sender. A book becomes visible
 * only after both the text and its directory have been written to a staging directory.
 * UTF-16LE lets the reader seek by Android text offset without decoding a whole novel on a watch.
 */
internal class BookShelf(private val root: File) {
    private val idPattern = Regex("[0-9a-f]{64}")

    private fun directory(id: String): File {
        require(idPattern.matches(id))
        return File(root, id)
    }

    @Synchronized
    fun list(): List<ShelfSummary> {
        val dirs = root.listFiles().orEmpty()
        // A previous process may have died during import. This directory is private to this store.
        dirs.filter { it.name.startsWith(".import-") }.forEach { it.deleteRecursively() }
        return dirs.filter { idPattern.matches(it.name) && it.isDirectory }
            .sortedByDescending { it.lastModified() }
            .mapNotNull { dir ->
                runCatching {
                    val card = File(dir, "summary.json")
                    if (!card.isFile) {
                        val old = open(dir.name)
                        ShelfSummary(old.id, old.title, old.author, old.format, old.chapters.size)
                    } else {
                        val data = JSONObject(card.readText())
                        ShelfSummary(dir.name, data.getString("title"), data.optString("author"),
                            data.getString("format"), data.getInt("count"))
                    }
                }.getOrNull()
            }
    }

    fun open(id: String): LocalBook {
        val dir = directory(id)
        val meta = JSONObject(File(dir, "book.json").readText())
        val toc = meta.getJSONArray("chapters")
        val length = meta.getInt("length")
        val chapters = List(toc.length()) { index ->
            val row = toc.getJSONArray(index)
            TextChapter(row.getString(0), row.getInt(1))
        }
        if (length !in 1..MAX_CHARS || File(dir, "text").length() != 2L * length ||
            chapters.firstOrNull()?.start != 0 || chapters.last().start >= length ||
            (1 until chapters.size).any { chapters[it - 1].start >= chapters[it].start }
        ) throw InvalidBook("书籍文件不完整，请移除后重新导入")
        return LocalBook(id, meta.getString("title"), meta.optString("author"), meta.getString("format"), length, chapters)
    }

    /** Return exactly [start, end). Page navigation must align start and end at character boundaries. */
    fun read(book: LocalBook, start: Int, end: Int): String {
        require(start in 0..end && end <= book.length && end - start <= MAX_WINDOW)
        val bytes = ByteArray(2 * (end - start))
        RandomAccessFile(File(directory(book.id), "text"), "r").use {
            it.seek(2L * start)
            it.readFully(bytes)
        }
        return String(bytes, Charsets.UTF_16LE)
    }

    fun alignedOffset(book: LocalBook, offset: Int): Int {
        val at = offset.coerceIn(0, book.length - 1)
        if (at == 0) return at
        val sample = read(book, at - 1, at + 1)
        return if (sample.first().isHighSurrogate()) at - 1 else at
    }

    @Synchronized
    fun remove(id: String): Boolean = directory(id).deleteRecursively()

    @Synchronized
    fun import(name: String, input: InputStream, checkActive: () -> Unit = {}): ImportResult {
        if (!root.isDirectory && !root.mkdirs()) throw IOException("书架不可用")
        val stage = File(root, ".import-" + java.util.UUID.randomUUID())
        if (!stage.mkdir()) throw IOException("无法创建临时目录")
        try {
            checkSpace(root, 0)
            val source = File(stage, "source")
            val hash = MessageDigest.getInstance("SHA-256")
            val chunk = ByteArray(32 * 1024)
            var total = 0
            source.outputStream().buffered().use { out ->
                while (true) {
                    checkActive()
                    val n = input.read(chunk)
                    if (n < 0) break
                    if (n == 0) continue
                    total += n
                    if (total > MAX_BYTES) throw InvalidBook("文件超过 24 MB，请分卷后导入")
                    if (total % (1024 * 1024) < n) checkSpace(root, n)
                    hash.update(chunk, 0, n)
                    out.write(chunk, 0, n)
                }
            }
            if (total == 0) throw InvalidBook("文件是空的")
            val id = hash.digest().joinToString("") { "%02x".format(Locale.ROOT, it.toInt() and 255) }
            val destination = directory(id)
            if (destination.exists()) return ImportResult(open(id), true)
            val isZip = source.inputStream().use { it.read() == 0x50 && it.read() == 0x4b && it.read() == 3 && it.read() == 4 }
            val fileName = name.substringAfterLast('/').substringAfterLast('\\').trim()
            val fallback = cleanLabel(fileName.substringBeforeLast('.')).ifBlank { "未命名书籍" }
            val format = if (isZip || fileName.endsWith(".epub", true)) "EPUB" else "TXT"
            if (format == "TXT" && fileName.contains('.') && !fileName.endsWith(".txt", true)) {
                throw InvalidBook("请选择 TXT 或未加密的文字版 EPUB")
            }
            val content = File(stage, "text")
            val book = if (format == "EPUB") {
                BookWriter(content, checkActive).use { writer ->
                    val info = EpubText.extract(source, writer)
                    writer.finish(id, info.first.ifBlank { fallback }, info.second, format)
                }
            } else {
                TxtText.extract(source, content, id, fallback, checkActive)
            }
            if (!source.delete()) throw IOException("无法清理临时文件")
            val meta = JSONObject().put("title", book.title).put("author", book.author)
                .put("length", book.length).put("format", book.format)
                .put("count", book.chapters.size)
            // Listing the shelf must not load every chapter list into memory.
            File(stage, "summary.json").writeText(meta.toString())
            meta.put("chapters", JSONArray().apply {
                book.chapters.forEach { put(JSONArray().put(it.name).put(it.start)) }
            })
            File(stage, "book.json").writeText(meta.toString())
            checkActive()
            if (!stage.renameTo(destination)) throw IOException("无法保存书籍")
            return ImportResult(book, false)
        } finally {
            if (stage.exists()) stage.deleteRecursively()
        }
    }

    internal companion object {
        const val MAX_BYTES = 24 * 1024 * 1024
        const val MAX_CHARS = 16 * 1024 * 1024
        const val MAX_WINDOW = 8192
        private val labels = Regex("[\\p{Cc}\\p{Cf}\\s]+")
        fun cleanLabel(text: String): String = labels.replace(text.take(320), " ").trim().take(100)
            .dropLastWhile { it.isHighSurrogate() }
        fun checkSpace(dir: File, extra: Int) {
            if (dir.usableSpace < 64L * 1024 * 1024 + extra) throw InvalidBook("手表空间不足，请先清理一些文件")
        }
    }
}

/** Streams paragraphs to disk. Even a single-line book never becomes an unbounded in-memory string. */
internal class BookWriter(private val file: File, val checkActive: () -> Unit) : java.io.Closeable {
    private val text = OutputStreamWriter(file.outputStream().buffered(32768), Charsets.UTF_16LE)
    private val chapters = mutableListOf<TextChapter>()
    var length = 0
        private set
    private var inLine = false
    private var pendingHeading: String? = null

    fun startChapter(title: String) {
        endLine()
        pendingHeading = BookShelf.cleanLabel(title).ifBlank { "第 " + (chapters.size + 1) + " 章" }
    }

    fun endLine() { inLine = false }

    fun append(value: String) {
        if (value.isEmpty()) return
        if (length + value.length + 1 > BookShelf.MAX_CHARS) throw InvalidBook("正文太长，请分卷后导入")
        if (length / 524288 != (length + value.length + 1) / 524288) BookShelf.checkSpace(file, 1024 * 1024)
        if (!inLine) {
            if (length > 0) {
                text.write('\n'.code)
                length++
            }
            if (chapters.isEmpty() || pendingHeading != null) {
                if (chapters.size >= 12000) throw InvalidBook("章节过多，请分卷后导入")
                chapters += TextChapter(pendingHeading ?: "开篇", length)
                pendingHeading = null
            }
            inLine = true
        }
        text.write(value)
        length += value.length
    }

    fun finish(id: String, title: String, author: String, format: String): LocalBook {
        if (length == 0) throw InvalidBook("没有可阅读的正文")
        if (chapters.size == 1 && chapters.first().name == "开篇") chapters[0] = TextChapter("正文", 0)
        return LocalBook(id, title, author, format, length, chapters)
    }
    override fun close() = text.close()
}
