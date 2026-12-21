// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.data.reader

import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.SAXException
import org.xml.sax.helpers.DefaultHandler
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.StringReader
import java.net.URLDecoder
import java.util.Locale
import java.util.zip.ZipException
import java.util.zip.ZipFile
import javax.xml.parsers.SAXParserFactory

/** Extract the text spine only. No WebView, script execution, network requests or archive paths on disk. */
internal object EpubText {
    private const val SECTION_LIMIT = 3 * 1024 * 1024
    private const val TOTAL_LIMIT = 32 * 1024 * 1024
    private val whitespace = Regex("\\s+")
    private val docType = Regex("""<!DOCTYPE\s+html(?:\s+(?:PUBLIC|SYSTEM)\s+[^<>\[\]]+)?\s*>""", RegexOption.IGNORE_CASE)
    private val named = Regex("&([a-zA-Z]{2,10});")
    private val entities = mapOf(
        "nbsp" to " ", "ensp" to " ", "emsp" to "　", "thinsp" to " ", "hellip" to "…",
        "mdash" to "—", "ndash" to "–", "ldquo" to "“", "rdquo" to "”", "lsquo" to "‘",
        "rsquo" to "’", "copy" to "©", "middot" to "·", "bull" to "•", "laquo" to "«", "raquo" to "»",
    )

    fun extract(source: File, writer: BookWriter): Pair<String, String> {
        try {
            return ZipFile(source).use { zip ->
                if (zip.size() > 8192) throw InvalidBook("EPUB 文件条目过多")
                val reader = Archive(zip, writer)
                if (zip.getEntry("META-INF/encryption.xml") != null) {
                    throw InvalidBook("此 EPUB 含加密资源，请选择未加密的文字版")
                }
                var packagePath: String? = null
                reader.parse("META-INF/container.xml", object : Elements() {
                    override fun start(tag: String, attrs: Attributes) {
                        if (tag == "rootfile" && packagePath == null) packagePath = attrs.getValue("full-path")
                    }
                })
                val opf = resolve("", packagePath ?: throw InvalidBook("找不到 EPUB 目录"))
                val pkg = Package()
                reader.parse(opf, pkg)
                if (pkg.order.isEmpty()) throw InvalidBook("EPUB 缺少阅读顺序")
                val partDir = opf.substringBeforeLast('/', "")
                for ((index, id) in pkg.order.withIndex()) {
                    writer.checkActive()
                    val item = pkg.items[id] ?: throw InvalidBook("EPUB 章节缺失")
                    if (!item.second.contains("html", ignoreCase = true)) continue
                    val path = resolve(partDir, item.first)
                    val text = Section(writer, index + 1)
                    reader.parse(path, text)
                }
                BookShelf.cleanLabel(pkg.title.toString()) to BookShelf.cleanLabel(pkg.author.toString())
            }
        } catch (_: ZipException) {
            throw InvalidBook("EPUB 压缩包已损坏或不受支持")
        } catch (_: SAXException) {
            throw InvalidBook("EPUB 结构不完整，请尝试文字版或 TXT")
        }
    }

    private fun resolve(directory: String, raw: String): String {
        val path = try {
            URLDecoder.decode(raw.substringBefore('#').replace("+", "%2B"), "UTF-8")
        } catch (_: IllegalArgumentException) {
            throw InvalidBook("章节路径无效")
        }
        if (path.startsWith('/') || ':' in path || '\\' in path || '\u0000' in path) throw InvalidBook("不支持外部章节")
        val parts = directory.split('/').filter { it.isNotEmpty() }.toMutableList()
        for (part in path.split('/')) when (part) {
            "", "." -> Unit
            ".." -> if (parts.isEmpty()) throw InvalidBook("章节路径无效") else parts.removeAt(parts.lastIndex)
            else -> parts += part
        }
        return parts.joinToString("/")
    }

    private class Archive(val zip: ZipFile, val writer: BookWriter) {
        var total = 0
        val parser = SAXParserFactory.newInstance().apply { isNamespaceAware = true }.newSAXParser()

        fun parse(name: String, target: Elements) {
            val e = zip.getEntry(name) ?: throw InvalidBook("EPUB 缺少目录或章节文件")
            if (e.size > SECTION_LIMIT) throw InvalidBook("单章文件过大，请尝试 TXT 版")
            val bytes = zip.getInputStream(e).use { input ->
                val output = ByteArrayOutputStream()
                val chunk = ByteArray(16384)
                while (true) {
                    writer.checkActive()
                    val n = input.read(chunk)
                    if (n == -1) break
                    total += n
                    if (total > TOTAL_LIMIT || output.size() + n > SECTION_LIMIT) {
                        throw InvalidBook("EPUB 正文过大，请分卷后导入")
                    }
                    output.write(chunk, 0, n)
                }
                output.toByteArray()
            }
            val charset = if (bytes.size >= 2 && ((bytes[0] == 0xff.toByte() && bytes[1] == 0xfe.toByte()) ||
                    (bytes[0] == 0xfe.toByte() && bytes[1] == 0xff.toByte()))) Charsets.UTF_16 else Charsets.UTF_8
            val raw = String(bytes, charset).removePrefix("\uFEFF")
            // Common EPUB 2 XHTML files declare a public HTML DTD. Drop the declaration itself.
            val xml = if (raw.contains("<!DOCTYPE", true)) docType.replace(raw, "") else raw
            if (xml.contains("<!DOCTYPE", true) || xml.contains("<!ENTITY", true)) {
                throw InvalidBook("不支持带自定义实体的 EPUB")
            }
            val normalized = if ('&' in xml) named.replace(xml) { entities[it.groupValues[1]] ?: it.value } else xml
            parser.parse(InputSource(StringReader(normalized)), target)
        }
    }

    private open class Elements : DefaultHandler() {
        private var depth = 0
        override fun resolveEntity(publicId: String?, systemId: String?): InputSource {
            throw SAXException("External entities are not supported")
        }
        override fun startElement(uri: String, localName: String, qName: String, attributes: Attributes) {
            if (++depth > 96) throw SAXException("Too many nested elements")
            start(localName.ifEmpty { qName.substringAfter(':') }.lowercase(Locale.ROOT), attributes)
        }
        override fun endElement(uri: String, localName: String, qName: String) {
            --depth
            end(localName.ifEmpty { qName.substringAfter(':') }.lowercase(Locale.ROOT))
        }
        open fun start(tag: String, attrs: Attributes) = Unit
        open fun end(tag: String) = Unit
    }

    private class Package : Elements() {
        val title = StringBuilder()
        val author = StringBuilder()
        val items = mutableMapOf<String, Pair<String, String>>()
        val order = mutableListOf<String>()
        var collecting: StringBuilder? = null
        override fun start(tag: String, attrs: Attributes) {
            when (tag) {
                "title" -> if (title.isEmpty()) collecting = title
                "creator" -> if (author.isEmpty()) collecting = author
                "item" -> {
                    if (items.size >= 8192) throw SAXException("Manifest too large")
                    val id = attrs.getValue("id") ?: return
                    items[id] = (attrs.getValue("href") ?: return) to attrs.getValue("media-type").orEmpty()
                }
                "itemref" -> {
                    if (order.size >= 8192) throw SAXException("Spine too large")
                    if (attrs.getValue("linear") != "no") order.add(attrs.getValue("idref") ?: return)
                }
            }
        }
        override fun end(tag: String) {
            if (tag == "title" || tag == "creator") collecting = null
        }
        override fun characters(ch: CharArray, start: Int, length: Int) {
            collecting?.takeIf { it.length < 256 }?.append(ch, start, minOf(length, 256))
        }
    }

    private val blocks = setOf("p", "div", "li", "br", "hr", "section", "article", "blockquote", "tr", "pre")
    private val hidden = setOf("script", "style", "svg", "rt", "rp", "nav", "noscript", "iframe", "object")
    private val headings = setOf("h1", "h2", "h3", "h4", "h5", "h6")

    private class Section(val writer: BookWriter, val number: Int) : Elements() {
        var body = false
        var ignore = 0
        var pending = true
        var inTitle = false
        var inHeading = false
        private val title = StringBuilder()
        private val line = StringBuilder()
        private var continued = false

        override fun start(tag: String, attrs: Attributes) {
            if (ignore > 0 || tag in hidden || attrs.getValue("hidden") != null) {
                ignore++
                return
            }
            when {
                tag == "body" -> body = true
                !body && tag == "title" -> inTitle = true
                body && tag in headings -> {
                    flush()
                    inHeading = true
                }
                body && tag in blocks -> flush()
            }
        }

        override fun characters(ch: CharArray, start: Int, length: Int) {
            if (ignore > 0) return
            if (inTitle && title.length < 160) title.append(ch, start, minOf(length, 160))
            if (!body) return
            for (i in start until start + length) {
                line.append(ch[i])
                if (line.length >= 4096 && !ch[i].isHighSurrogate()) flush(more = true)
            }
        }

        override fun end(tag: String) {
            if (ignore > 0) {
                ignore--
                return
            }
            if (tag == "title") inTitle = false
            if (body && (tag == "body" || tag in blocks || tag in headings)) flush()
            if (tag == "body") body = false
            if (tag in headings) inHeading = false
        }

        private fun flush(more: Boolean = false) {
            var value = whitespace.replace(line.toString(), " ")
            line.setLength(0)
            if (!continued) value = value.trimStart()
            if (!more) value = value.trimEnd()
            if (value.isNotEmpty()) {
                if (inHeading && !continued) writer.startChapter(value)
                else if (pending) writer.startChapter(title.toString().trim().ifBlank { "第 $number 节" })
                pending = false
                writer.append(value)
            }
            continued = more
            if (!more) writer.endLine()
        }
    }
}
