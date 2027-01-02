// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.data.reader

import java.io.File
import java.io.InputStream
import java.io.RandomAccessFile
import java.security.MessageDigest

internal data class ReaderFontFile(val id: String, val label: String, val file: File)

/** The storage key comes from the file contents, never the sender's path or a font's metadata. */
internal class ReaderFontStore(
    private val root: File,
    private val canLoad: (File) -> Boolean,
) {
    fun list(): List<ReaderFontFile> = root.listFiles().orEmpty().mapNotNull { file ->
        val match = FILE_NAME.matchEntire(file.name) ?: return@mapNotNull null
        if (!file.isFile) return@mapNotNull null
        ReaderFontFile(match.groupValues[1], match.groupValues[2], file)
    }.sortedByDescending { it.file.lastModified() }

    fun find(id: String) = list().firstOrNull { it.id == id }

    fun remove(id: String): Boolean = synchronized(lock) { find(id)?.file?.delete() ?: true }

    fun import(name: String, input: InputStream, checkActive: () -> Unit = {}): ReaderFontFile {
        val extension = name.substringAfterLast('.', "").lowercase()
        if (extension != "ttf" && extension != "otf") throw InvalidReaderFile("请选择 TTF 或 OTF 字体")
        val baseName = BookShelf.cleanLabel(name.substringAfterLast('/').substringAfterLast('\\').substringBeforeLast('.'))
            .take(48).dropLastWhile { it.isHighSurrogate() }.trim(' ', '.').ifEmpty { "自定义字体" }
        if (!root.isDirectory && !root.mkdirs()) throw InvalidReaderFile("无法建立字体目录")
        BookShelf.checkSpace(root, 0)
        val part = File.createTempFile("incoming-", ".part", root)
        try {
            val digest = MessageDigest.getInstance("SHA-256")
            val buffer = ByteArray(32 * 1024)
            var bytes = 0
            part.outputStream().use { out ->
                while (true) {
                    checkActive()
                    val count = input.read(buffer)
                    if (count < 0) break
                    bytes += count
                    if (bytes > MAX_BYTES) throw InvalidReaderFile("字体文件不能超过 24 MB")
                    if (bytes % (1024 * 1024) < count) BookShelf.checkSpace(root, count)
                    digest.update(buffer, 0, count)
                    out.write(buffer, 0, count)
                }
            }
            checkActive()
            val id = digest.digest().joinToString("") { "%02x".format(it) }
            find(id)?.let { return it }
            if (!validDirectory(part) || !canLoad(part)) {
                throw InvalidReaderFile("字体已损坏或手表不支持，请换一个 TTF 或 OTF 文件")
            }
            return synchronized(lock) {
                checkActive()
                val saved = list()
                saved.firstOrNull { it.id == id }?.let { return@synchronized it }
                val names = saved.mapTo(mutableSetOf("系统默认", "清晰粗体", "楷体")) { it.label }
                var label = baseName
                var index = 2
                while (label in names) label = "$baseName (${index++})"
                val target = File(root, "$id-$label.$extension")
                if (!part.renameTo(target)) throw InvalidReaderFile("保存字体失败，请检查剩余空间")
                ReaderFontFile(id, label, target)
            }
        } finally {
            if (part.exists()) part.delete()
        }
    }

    companion object {
        const val MAX_BYTES = 24 * 1024 * 1024
        private val lock = Any()
        private val FILE_NAME = Regex("([0-9a-f]{64})-(.+)\\.(ttf|otf)")

        /** Reject incomplete sfnt files before asking the platform to open the font. */
        internal fun validDirectory(file: File): Boolean = RandomAccessFile(file, "r").use { data ->
            val size = data.length()
            if (size !in 12L..MAX_BYTES.toLong()) return false
            val signature = data.readInt()
            if (signature != 0x00010000 && signature != 0x4f54544f) return false
            val count = data.readUnsignedShort()
            val start = 12L + 16L * count
            if (count !in 1..256 || start > size) return false
            data.seek(12L)
            val tables = HashSet<String>()
            var head = -1L
            val tag = ByteArray(4)
            repeat(count) {
                data.readFully(tag)
                val key = String(tag, Charsets.US_ASCII)
                if (!tables.add(key)) return false
                data.readInt()
                val offset = data.readInt().toLong()
                val length = data.readInt().toLong()
                if (offset < start || length < 0 || offset + length > size) return false
                if (key == "head" && length >= 54) head = offset
            }
            if (head < 0 || !tables.containsAll(listOf("cmap", "hhea", "hmtx", "maxp", "name"))) return false
            if (signature == 0x00010000 && ("glyf" !in tables || "loca" !in tables)) return false
            if (signature == 0x4f54544f && "CFF " !in tables && "CFF2" !in tables) return false
            data.seek(head + 12)
            data.readInt() == 0x5f0f3cf5
        }
    }
}
