package com.hongguo.watch.player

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
        if (lines.size > maxLines) {
            lines = lines.takeLast(maxLines).toMutableList()
        }
        var bytes = byteSize(lines)
        while (bytes > maxBytes && lines.size > 1) {
            val removed = lines.removeAt(0)
            bytes -= removed.toByteArray(UTF_8).size + 1L
        }
        writeAll(lines)
    }

    /** 删除文件头部 [count] 行（上传成功后调用）。 */
    fun removeFirstLines(count: Int) {
        if (count <= 0) return
        val lines = readAllLines()
        if (count >= lines.size) {
            if (!logFile.delete()) writeAll(emptyList())
            lineCount = 0
            return
        }
        writeAll(lines.drop(count))
    }

    fun writeAll(lines: List<String>) {
        ensureParent()
        try {
            BufferedWriter(OutputStreamWriter(FileOutputStream(logFile, false), UTF_8)).use { writer ->
                for (line in lines) {
                    if (line.isBlank()) continue
                    writer.write(line)
                    writer.newLine()
                }
            }
            lineCount = lines.count { it.isNotBlank() }
        } catch (_: Exception) {
            // 诊断落盘失败不影响播放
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
