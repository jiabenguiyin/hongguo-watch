// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.data.reader

import com.hongguo.watch.data.SharedHttpClients
import com.hongguo.watch.upstream.RequestScope
import okhttp3.Request
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

internal data class ChapterParagraphCounts(val total: Int, val free: Int, val received: Int) {
    fun diagnostic() = "declared=$total free=$free received=$received"
}

internal data class PublishedChapter(
    val paragraphs: String,
    val typeface: File?,
    val preview: Boolean,
    val counts: ChapterParagraphCounts? = null,
)

/**
 * Display the public chapter page, using the publisher's own unmodified OpenType webfont.
 * The web reader is separate from the Hongguo app client: no app cookies, identity or credentials.
 * Keep the selected chapter in memory only. No batch fetching, script execution or text export.
 */
internal class PublicNovelReader(private val fonts: File) {
    private val client = SharedHttpClients.newBuilder().followRedirects(false).followSslRedirects(false)
        .connectTimeout(6, TimeUnit.SECONDS).callTimeout(12, TimeUnit.SECONDS).build()

    fun read(itemId: String): PublishedChapter {
        val html = String(fetch(page(itemId), 2 * 1024 * 1024), Charsets.UTF_8)
        val paragraphs = visibleParagraphs(html)
        val urls = webFonts(html)
        val needsFont = paragraphs.any { it in '\ue000'..'\uf8ff' }
        val font = if (needsFont) loadFont(urls) else null
        return PublishedChapter(paragraphs, font, isPreview(html))
    }

    private fun fetch(url: String, maxBytes: Int): ByteArray {
        val call = client.newCall(Request.Builder().url(url).build())
        return RequestScope.execute(call) { response ->
            if (!response.isSuccessful) throw IOException("阅读页暂不可用")
            val body = response.body ?: throw IOException("阅读页为空")
            if (body.contentLength() > maxBytes) throw IOException("阅读页过大")
            val out = ByteArrayOutputStream()
            val buf = ByteArray(16384)
            body.byteStream().use { input ->
                while (true) {
                    val count = input.read(buf)
                    if (count == -1) break
                    if (out.size() + count > maxBytes) throw IOException("阅读页过大")
                    out.write(buf, 0, count)
                }
            }
            out.toByteArray()
        }
    }

    @Synchronized
    private fun loadFont(urls: List<String>): File {
        fonts.mkdirs()
        for (url in urls) {
            RequestScope.ensureActive()
            val file = File(fonts, url.substringAfterLast('/'))
            if (file.isFile && file.length() > 0L) return file
            try {
                val bytes = fetch(url, 1024 * 1024)
                if (bytes.size < 12 || !bytes.copyOfRange(0, 4).contentEquals("OTTO".toByteArray())) continue
                val tmp = File.createTempFile("font", ".tmp", fonts)
                try {
                    tmp.writeBytes(bytes)
                    if (!tmp.renameTo(file)) continue
                } finally { tmp.delete() }
                fonts.listFiles()?.filter { it.extension == "otf" && it != file }
                    ?.sortedByDescending { it.lastModified() }?.drop(3)?.forEach { it.delete() }
                return file
            } catch (_: IOException) {
                // Another origin for the same CSS face may still be available.
            }
        }
        throw InvalidBook("阅读字体暂时无法加载，请重试或在官网阅读")
    }

    internal companion object {
        fun isPreview(html: String) = html.contains("muye-to-vip") ||
            html.contains("muye-to-fanqie") || html.contains("会员登录后，可在网页畅读全文")

        fun page(itemId: String): String {
            require(Novel.ID.matches(itemId))
            return "https://fanqienovel.com/reader/$itemId"
        }

        private val start = Regex("""<div\s+[^>]*class=["']muye-reader-content(?:\s[^"']*)?["'][^>]*>""")
        private val paragraph = Regex("""(?s)<p(?:\s[^>]*)?>(.*?)</p>""")
        private val inlineTag = Regex("""</?[a-zA-Z][^>]*>""")
        private val entities = Regex("""&(#x[\da-fA-F]{1,6}|#\d{1,7}|amp|apos|quot|lt|gt|nbsp|hellip|mdash);""")
        private val typeface = Regex("""@font-face\s*\{([^{}]{1,4000})\}""")
        private val regular = Regex("""font-weight:\s*(400|normal)\s*[;}]?""")
        private val url = Regex("""url\(["']?(https://lf\d+-awef\.bytetos\.com/obj/awesome-font/[a-z0-9]+/[a-zA-Z0-9_-]+\.otf)["']?\)""")
        fun webFonts(html: String): List<String> {
            val face = typeface.findAll(html).firstOrNull { regular.containsMatchIn(it.groupValues[1]) }
                ?.groupValues?.get(1) ?: return emptyList()
            return url.findAll(face).map { it.groupValues[1] }.distinct().take(2).toList()
        }

        fun visibleParagraphs(html: String): String {
            val from = start.find(html)?.range?.last?.plus(1)
                ?: throw InvalidBook("本章暂无公开阅读页，可前往官网查看")
            val end = html.indexOf("</div>", from)
            if (end !in (from + 1)..html.length) throw InvalidBook("阅读页内容不完整")
            val area = html.substring(from, end)
            if (area.contains("<script", true) || area.contains("<style", true)) {
                throw InvalidBook("阅读页格式已变化，请在官网打开")
            }
            val text = paragraph.findAll(area).map { match ->
                val plain = inlineTag.replace(match.groupValues[1], "")
                entities.replace(plain) { m ->
                    val key = m.groupValues[1]
                    when (key) {
                        "amp" -> "&"
                        "lt" -> "<"
                        "gt" -> ">"
                        "quot" -> "\""
                        "apos" -> "'"
                        "nbsp" -> " "
                        "hellip" -> "…"
                        "mdash" -> "—"
                        else -> {
                            val n = if (key.startsWith("#x")) key.drop(2).toIntOrNull(16) else key.drop(1).toIntOrNull()
                            if (n != null && Character.isValidCodePoint(n)) String(Character.toChars(n)) else m.value
                        }
                    }
                }.trim()
            }.filter { it.isNotBlank() }.joinToString("\n")
            if (text.isEmpty()) throw InvalidBook("暂无可阅读段落，请在官网查看")
            return text
        }
    }
}
