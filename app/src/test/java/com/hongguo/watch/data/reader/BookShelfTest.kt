package com.hongguo.watch.data.reader

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.nio.charset.Charset
import java.util.concurrent.CancellationException
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class BookShelfTest {
    @get:Rule val tmp = TemporaryFolder()
    private val shelf by lazy { BookShelf(tmp.newFolder("shelf")) }
    private fun add(text: String, charset: Charset = Charsets.UTF_8) =
        shelf.import("传来的书.txt", text.byteInputStream(charset)).book

    @Test fun chineseEncodingAndChapterBoundaries() {
        for (encoding in listOf(Charsets.UTF_8, Charsets.UTF_16, Charset.forName("GB18030"))) {
            val b = add("前言\r\n山海\r\n\r\n第一章 风起\r一楼\n第2节 雨停\n二楼\nChapter 3. A quiet day\n3", encoding)
            assertEquals("传来的书", b.title)
            assertEquals(listOf("前言", "第一章 风起", "第2节 雨停", "Chapter 3. A quiet day"), b.chapters.map { it.name })
            assertEquals("第一章 风起\n一楼\n", shelf.read(b, b.chapters[1].start, b.chapterEnd(1)))
            assertEquals(2, b.chapterAt(b.chapters[2].start))
            assertEquals(1, b.chapterAt(b.chapters[2].start - 1))
            assertEquals(3, b.chapterAt(b.length))
            assertEquals(b, shelf.open(b.id))
        }
    }

    @Test fun longSingleLineKeepsAllTextAndSurrogatePairs() {
        val input = "山".repeat(4095) + "🌠" + "风吹草低".repeat(9000)
        val b = add(input)
        assertEquals(input.length, b.length)
        assertEquals(4095, shelf.alignedOffset(b, 4096))
        assertEquals(input.substring(4010, 8060), shelf.read(b, 4010, 8060))
        assertEquals(1, b.chapters.size)
        assertEquals(input.takeLast(20), shelf.read(b,b.length - 20, b.length))
    }

    @Test fun duplicateKeepsShelfEntryAndOriginalName() {
        val b = add("湖心亭")
        val duplicate = shelf.import("../另一本.txt","湖心亭".byteInputStream())
        assertTrue(duplicate.duplicate)
        assertEquals(b, duplicate.book)
        assertEquals(listOf(b.id), shelf.list().map { it.id })
        assertEquals(b.chapters.size, shelf.list().single().count)
        assertTrue(shelf.remove(b.id))
        assertTrue(shelf.list().isEmpty())
        assertThrows(IllegalArgumentException::class.java) { shelf.remove("..") }
    }

    @Test fun failedImportDoesNotExposePartialContent() {
        val b = add("已保存")
        for (unreadable in listOf("", " \n", "%PDF\u0000无效")) {
            assertThrows(InvalidBook::class.java) { add(unreadable) }
        }
        assertThrows(CancellationException::class.java) {
            shelf.import("其他.txt", "第一章".byteInputStream()) { throw CancellationException() }
        }
        assertEquals(listOf(b.id), shelf.list().map { it.id })
        assertEquals(b.chapters.size, shelf.list().single().count)
        assertEquals(listOf(b.id), tmp.root.resolve("shelf").list()!!.toList())
    }

    private fun epub(
        first: String = """<!DOCTYPE html><html><head><title>导读</title></head><body><h1>第一章</h1><p>先<b>到</b>&nbsp;这里。</p><script>不展示</script></body></html>""",
        path: String = "文%20章.xhtml",
        locked: Boolean = false,
    ): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            fun add(name:String, content:String) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(content.toByteArray())
                zip.closeEntry()
            }
            add("META-INF/container.xml", """<container><rootfiles><rootfile full-path="EPUB/book.opf"/></rootfiles></container>""")
            add("EPUB/book.opf", """
                <package xmlns:dc="http://purl.org/dc/elements/1.1/">
                 <metadata><dc:title>春风</dc:title><dc:creator>无名</dc:creator></metadata>
                 <manifest>
                  <item id="t" href="two.xhtml" media-type="application/xhtml+xml"/>
                  <item id="o" href="$path" media-type="application/xhtml+xml"/>
                 </manifest>
                 <spine><itemref idref="o"/><itemref idref="t"/><itemref idref="o" linear="no"/></spine>
                </package>
            """.trimIndent())
            add("EPUB/two.xhtml", """<html><head><title>第二章</title></head><body><p>后到</p><p>终</p></body></html>""")
            add("EPUB/文 章.xhtml", first)
            if (locked) add("META-INF/encryption.xml","<xml/>")
        }
        return out.toByteArray()
    }

    @Test fun epubUsesSpineAndSuppressesMarkup() {
        val b = shelf.import("book.epub", epub().inputStream()).book
        assertEquals("EPUB", b.format)
        assertEquals("春风", b.title)
        assertEquals("无名", b.author)
        assertEquals(listOf("第一章","第二章"), b.chapters.map { it.name })
        assertEquals("第一章\n先到 这里。\n后到\n终", shelf.read(b, 0, b.length))
        assertEquals("后到\n终", shelf.read(b,b.chapters[1].start,b.length))
    }

    @Test fun skipsLockedNonTextOrMalformedBooks() {
        for (data in listOf(
            epub(locked=true), epub("<html><body><img src='cover'/></body></html>", path="../../chap.xhtml"),
            epub(path="https://example.invalid/content"), epub(first="<html><body>"),
            epub(first="<!DOCTYPE html [<!ENTITY test 'no'>]><html><body>&test;</body></html>"),
            epub(first="<html><body>"+"a".repeat(3*1024*1024)+"</body></html>"),
        )) {
            assertThrows(InvalidBook::class.java) { shelf.import("test.epub",data.inputStream()) }
        }
        assertTrue(shelf.list().isEmpty())
    }
}
