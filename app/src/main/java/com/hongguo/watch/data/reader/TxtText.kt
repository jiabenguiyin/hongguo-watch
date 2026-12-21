// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.data.reader

import java.io.File
import java.io.InputStreamReader
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction

internal object TxtText {
    private val heading = Regex(
        """^(?:第[零〇一二三四五六七八九十百千万两壹贰叁\d０-９ .]{1,18}[章回节卷篇部集话]|卷[一二三四五六七八九十百\d]{1,8}|chapter\s+[0-9ivxlcdm]+(?:\b|$)|序[章言幕]|前言|尾声|后记|楔子|番外).*""",
        RegexOption.IGNORE_CASE,
    )

    fun extract(source: File, file: File, id: String, title: String, check: () -> Unit): LocalBook {
        val prefix = ByteArray(4)
        source.inputStream().use { it.read(prefix) }
        val declared = when {
            prefix[0] == 0xff.toByte() && prefix[1] == 0xfe.toByte() -> Charsets.UTF_16LE
            prefix[0] == 0xfe.toByte() && prefix[1] == 0xff.toByte() -> Charsets.UTF_16BE
            prefix[0] == 0xef.toByte() && prefix[1] == 0xbb.toByte() && prefix[2] == 0xbf.toByte() -> Charsets.UTF_8
            else -> null
        }
        val candidates = if (declared != null) listOf(declared) else listOf(Charsets.UTF_8, Charset.forName("GB18030"))
        for (charset in candidates) {
            try {
                BookWriter(file, check).use { writer ->
                    val decoder = charset.newDecoder()
                        .onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
                    InputStreamReader(source.inputStream(), decoder).use { input ->
                        val line = StringBuilder()
                        val buffer = CharArray(8192)
                        var longLine = false
                        fun flush(complete: Boolean) {
                            val raw = line.toString()
                            val value = if (longLine) raw else if (complete) raw.trim() else raw.trimStart()
                            if (value.isNotEmpty()) {
                                if (!longLine && complete && value.length <= 70 && heading.matches(value)) {
                                    writer.startChapter(value)
                                }
                                writer.append(value)
                            }
                            line.setLength(0)
                            if (complete) writer.endLine()
                            longLine = !complete
                        }
                        while (true) {
                            check()
                            val read = input.read(buffer)
                            if (read < 0) break
                            for (i in 0 until read) when (val c = buffer[i]) {
                                '\n', '\r', '\u2028', '\u2029', '\u000c' -> flush(true)
                                '\t' -> line.append(' ')
                                '\uFEFF' -> Unit
                                else -> {
                                    if (c.code < 32) throw InvalidBook("这不是可阅读的 TXT 文本")
                                    line.append(c)
                                    if (line.length >= 4096 && !c.isHighSurrogate()) flush(false)
                                }
                            }
                        }
                        flush(true)
                    }
                    return writer.finish(id, title, "", "TXT")
                }
            } catch (_: CharacterCodingException) {
                // The next attempt truncates the partial output and rebuilds the directory.
            }
        }
        throw InvalidBook("编码无法识别，请将 TXT 另存为 UTF-8")
    }
}
