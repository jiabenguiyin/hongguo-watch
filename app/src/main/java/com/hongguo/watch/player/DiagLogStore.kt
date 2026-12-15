package com.hongguo.watch.player

import okio.FileSystem
import okio.Path.Companion.toOkioPath
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.nio.charset.StandardCharsets
import java.util.UUID

/**
 * 诊断事件本机落盘（NDJSON：每行一个 JSON 事件）+ 超限裁剪。
 * 上传契约见项目计划「自建服务器诊断上传」。
 */
internal class DiagLogStore(
    private val logFile: File,
    private val maxLines: Int = DEFAULT_MAX_LINES,
    private val maxBytes: Long = DEFAULT_MAX_BYTES,
    private val trimLineMargin: Int = TRIM_LINE_MARGIN,
    private val trimByteMargin: Long = TRIM_BYTE_MARGIN,
) {
    @Volatile
    private var lineCount: Int = -1

    // Calls are serialized by PlayerDiagLog's file lock. A prefix can disappear
    // through trimming while a POST is in flight, even if its text is repeated.
    private var firstLine = 0L
    data class Snapshot(val firstLine: Long, val lines: List<String>)

    fun snapshot(): Snapshot = Snapshot(firstLine, readAllLines())

    fun ensureParent(): File {
        logFile.parentFile?.mkdirs()
        return logFile
    }

    /** 读取全部非空行（文件不存在则空列表）。 */
    fun readAllLines(): List<String> {
        val file = logFile
        if (!file.isFile) {
            lineCount = 0
            return emptyList()
        }
        return try {
            BufferedReader(InputStreamReader(FileInputStream(file), UTF_8)).use { reader ->
                reader.lineSequence().map { it.trimEnd() }.filter { it.isNotEmpty() }.toList()
            }.also { lineCount = it.size }
        } catch (_: Exception) {
            emptyList()
        }
    }

    /** 追加一行并在超限时裁剪尾部窗口。 */
    fun appendLine(line: String) {
        if (line.isBlank()) return
        ensureParent()
        if (lineCount < 0) lineCount = readAllLines().size
        try {
            BufferedWriter(OutputStreamWriter(FileOutputStream(logFile, true), UTF_8)).use { writer ->
                writer.write(line)
                writer.newLine()
            }
            lineCount += 1
        } catch (_: Exception) {
            return
        }
        trimIfNeeded()
    }

    fun trimIfNeeded() {
        val file = logFile
        if (!file.isFile) return
        val known = if (lineCount >= 0) lineCount else readAllLines().size
        val overBytes = file.length() > maxBytes + trimByteMargin
        val overLines = known > maxLines + trimLineMargin
        if (!overBytes && !overLines) return
        var lines = readAllLines().toMutableList()
        if (lines.isEmpty()) return
        val originalSize = lines.size
        if (lines.size > maxLines) {
            lines = lines.takeLast(maxLines).toMutableList()
        }
        var bytes = byteSize(lines)
        while (bytes > maxBytes && lines.size > 1) {
            val removed = lines.removeAt(0)
            bytes -= removed.toByteArray(UTF_8).size + 1L
        }
        if (writeAll(lines)) firstLine += originalSize - lines.size
    }

    /** Advance only through the acknowledged part of this exact snapshot. */
    fun acknowledge(snapshot: Snapshot, through: Int): Boolean {
        require(through in 0..snapshot.lines.size)
        val removed = firstLine - snapshot.firstLine
        if (removed < 0) return false
        if (removed >= through) return true
        val expected = snapshot.lines.subList(removed.toInt(), through)
        val current = readAllLines()
        if (current.size < expected.size || current.subList(0, expected.size) != expected) return false
        if (!writeAll(current.drop(expected.size))) return false
        firstLine += expected.size
        return true
    }

    private fun writeAll(lines: List<String>): Boolean {
        val temp = File(logFile.parentFile, logFile.name + ".tmp")
        return try {
            ensureParent()
            BufferedWriter(OutputStreamWriter(FileOutputStream(temp, false), UTF_8)).use { writer ->
                for (line in lines) {
                    writer.write(line)
                    writer.newLine()
                }
            }
            // Same filesystem: keep the original intact if the replacement fails.
            FileSystem.SYSTEM.atomicMove(temp.toOkioPath(), logFile.toOkioPath())
            lineCount = lines.size
            true
        } catch (_: Exception) {
            false
        } finally {
            temp.delete()
        }
    }

    private fun byteSize(lines: List<String>): Long {
        var size = 0L
        for (line in lines) size += line.toByteArray(UTF_8).size + 1L
        return size
    }

    companion object {
        const val DEFAULT_MAX_LINES = 2000
        const val DEFAULT_MAX_BYTES = 512L * 1024L
        private const val TRIM_LINE_MARGIN = 128
        private const val TRIM_BYTE_MARGIN = 64L * 1024L
        private val UTF_8 = StandardCharsets.UTF_8

        /** 与参考实现同名，便于作者对照服务端。 */
        fun defaultFile(filesDir: File): File = File(filesDir, "diagnostics.ndjson")

        fun loadOrCreateInstallId(prefsFile: File): String {
            prefsFile.parentFile?.mkdirs()
            try {
                if (prefsFile.isFile) {
                    val existing = prefsFile.readText(UTF_8).trim()
                    if (existing.isNotEmpty()) return existing
                }
            } catch (_: Exception) {
            }
            val id = UUID.randomUUID().toString()
            try {
                prefsFile.writeText(id, UTF_8)
            } catch (_: Exception) {
            }
            return id
        }

        fun installIdFile(filesDir: File): File = File(filesDir, "diag_install_id")
    }
}
