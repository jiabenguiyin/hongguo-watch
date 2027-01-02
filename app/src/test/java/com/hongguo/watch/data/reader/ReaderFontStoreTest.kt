package com.hongguo.watch.data.reader

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.net.Inet4Address
import java.net.InetAddress
import java.net.Socket
import java.net.URI
import java.net.URLEncoder
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ReaderFontStoreTest {
    @get:Rule val tmp = TemporaryFolder()
    private val font = File("src/main/assets/reader/kai.ttf")
    private val dir by lazy { tmp.newFolder() }
    private val store by lazy { ReaderFontStore(dir) { true } }

    @Test fun keepOneCopyWithoutAcceptingAPathFromTheSender() {
        assertTrue(ReaderFontStore.validDirectory(font))
        val first = font.inputStream().use { store.import("../名字/../书体.TTF", it) }
        val second = font.inputStream().use { store.import("new.ttf", it) }
        assertEquals("书体", first.label)
        assertEquals(first.file.parentFile, dir)
        assertEquals(first, second)
        assertEquals(listOf(first), store.list())
        assertEquals(first, ReaderFontStore(dir) { true }.find(first.id))
        assertTrue(store.remove("../书体.ttf"))
        assertTrue(first.file.exists())
        assertTrue(store.remove(first.id))
        assertTrue(store.list().isEmpty())
    }

    @Test fun interruptedOrRejectedFilesNeverReplaceAnExistingFace() {
        val saved = font.inputStream().use { store.import("测试.ttf", it) }
        assertThrows(IOException::class.java) { store.import("测试.ttf", byteArrayOf(1,2,3).inputStream()) }
        assertThrows(IOException::class.java) { store.import("不是字体.woff", byteArrayOf(1).inputStream()) }
        var checks = 0
        assertThrows(IOException::class.java) {
            font.inputStream().use { stream ->
                store.import("测试.ttf", stream) { if (++checks > 2) throw IOException("取消") }
            }
        }
        assertEquals(listOf(saved), store.list())
        assertEquals(1, dir.listFiles()!!.size)
    }

    @Test fun rejectTruncatedTablesAndPlatformFailures() {
        val partial = tmp.newFile()
        font.copyTo(partial, overwrite = true)
        RandomAccessFile(partial, "rw").use { it.setLength(512) }
        assertFalse(ReaderFontStore.validDirectory(partial))
        val notSupported = ReaderFontStore(dir) { false }
        assertThrows(IOException::class.java) {
            font.inputStream().use { notSupported.import("字体.ttf", it) }
        }
        assertTrue(dir.listFiles()!!.isEmpty())
    }

    @Test fun uploadedFaceCannotBeConfusedWithAPreset() {
        val custom = font.inputStream().use { store.import("楷体.ttf", it) }
        assertEquals("楷体 (2)", custom.label)
        assertEquals(custom, store.find(custom.id))
    }

    @Test fun stopOversizeUnknownLengthStreams() {
        val stream = object : InputStream() {
            override fun read() = 1
            override fun read(buf: ByteArray, off: Int, len: Int) = len
        }
        assertThrows(IOException::class.java) { store.import("a.otf", stream) }
        assertTrue(dir.listFiles()!!.isEmpty())
    }

    @Test fun phoneFormOnlyOffersTheRequestedType() {
        val template = File("src/main/res/raw/reader_transfer.html").readText()
        val books = String(TransferKind.BOOK.form(template))
        val fonts = String(TransferKind.FONT.form(template))
        assertFalse(books.contains("{{"))
        assertFalse(fonts.contains("{{"))
        assertTrue(books.contains("x-book") && books.contains(".epub") && !books.contains(".ttf"))
        assertTrue(fonts.contains("x-font") && fonts.contains(".ttf") && fonts.contains(".otf"))
        assertFalse(fonts.contains("x-book"))
    }

    @Test fun bookRequestsAndForeignOriginsCannotCompleteFontUpload() {
        val addr = InetAddress.getByName("127.0.0.1") as Inet4Address
        FontTransfer(addr, store, "font picker".toByteArray()).use { receiver ->
            val uri = URI(receiver.url)
            val result = CompletableFuture.supplyAsync { receiver.receive {} }
            fun send(field: String = "X-Font", name: String = "自带字体.ttf", sendFile: Boolean = false,
                     origin: String = "http://" + uri.authority, size: Long = font.length()) =
                Socket(addr, uri.port).use { peer ->
                    peer.soTimeout = 5000
                    val header = "POST ${uri.path} HTTP/1.1\r\nHost: ${uri.authority}\r\nOrigin: $origin\r\n" +
                        "$field: ${URLEncoder.encode(name, "UTF-8")}\r\nContent-Length: $size\r\n\r\n"
                    val stream = peer.getOutputStream()
                    stream.write(header.toByteArray())
                    if (sendFile) font.inputStream().use { it.copyTo(stream) }
                    peer.getInputStream().bufferedReader().readText()
                }
            assertTrue(send(field = "X-Book").startsWith("HTTP/1.1 403"))
            assertTrue(send(origin = "http://else.invalid").startsWith("HTTP/1.1 403"))
            assertTrue(send(name = "book.txt").startsWith("HTTP/1.1 400"))
            assertTrue(send(size = ReaderFontStore.MAX_BYTES + 1L).startsWith("HTTP/1.1 400"))
            assertFalse(result.isDone)
            assertTrue(send(sendFile = true).startsWith("HTTP/1.1 200"))
            assertEquals("自带字体", result.get(4, TimeUnit.SECONDS).label)
        }
    }
}
