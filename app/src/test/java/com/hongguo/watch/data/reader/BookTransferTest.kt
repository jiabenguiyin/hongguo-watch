package com.hongguo.watch.data.reader

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.net.Inet4Address
import java.net.InetAddress
import java.net.Socket
import java.net.URI
import java.net.URLEncoder
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

class BookTransferTest {
    @get:Rule val tmp = TemporaryFolder()
    private val address = InetAddress.getByName("127.0.0.1") as Inet4Address

    @Test fun onlyAnIntentionalUploadCanFinishTransfer() {
        val store = BookShelf(tmp.newFolder())
        BookTransfer(address,store,"choose".toByteArray()).use { receiver ->
            val uri = URI(receiver.url)
            val result = CompletableFuture.supplyAsync { receiver.receive {} }
            fun send(method: String, path:String=uri.path, origin: String="http://" + uri.authority,
                     length: Int=5): String {
                return Socket(address,uri.port).use { socket ->
                    socket.soTimeout=5000
                    val header = "$method $path HTTP/1.1\r\nHost: " + uri.authority +
                        "\r\nOrigin: $origin\r\nX-Book: " + URLEncoder.encode("一本书.txt","UTF-8") +
                        "\r\nContent-Length: $length\r\n\r\n"
                    socket.getOutputStream().write((header + if (method=="POST") "hello" else "").toByteArray())
                    socket.getInputStream().bufferedReader().readText()
                }
            }
            assertTrue(send("GET","/").startsWith("HTTP/1.1 404"))
            assertTrue(send("GET").endsWith("choose"))
            assertTrue(send("POST",origin="http://other.invalid").startsWith("HTTP/1.1 403"))
            assertTrue(send("POST",length=BookShelf.MAX_BYTES + 1).startsWith("HTTP/1.1 400"))
            assertFalse(result.isDone)
            assertTrue(send("POST").contains("导入成功"))
            val added = result.get(4,TimeUnit.SECONDS)
            assertEquals("一本书",added.book.title)
            assertEquals("hello",store.read(added.book,0,5))
        }
    }

    @Test fun interruptDoesNotSaveIncompleteBook() {
        val store = BookShelf(tmp.newFolder())
        val receiver = BookTransfer(address,store,byteArrayOf())
        val uri = URI(receiver.url)
        val started = CompletableFuture<Unit>()
        val result = CompletableFuture.supplyAsync { runCatching { receiver.receive { started.complete(Unit) } } }
        try {
            Socket(address,uri.port).use {
                it.getOutputStream().write(("POST " + uri.path + " HTTP/1.1\r\nHost: " + uri.authority +
                    "\r\nOrigin: http://" + uri.authority + "\r\nX-Book: a.txt\r\nContent-Length: 555\r\n\r\nabc").toByteArray())
                started.get(3,TimeUnit.SECONDS)
                receiver.close()
                assertTrue(result.get(4,TimeUnit.SECONDS).isFailure)
                assertTrue(store.list().isEmpty())
            }
        } finally { receiver.close() }
    }
}
