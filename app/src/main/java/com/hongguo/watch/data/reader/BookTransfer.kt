// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.data.reader

import java.io.Closeable
import java.io.EOFException
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.net.Inet4Address
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.util.UUID

/**
 * One foreground transfer. Bound only to the selected Wi-Fi address, never the wildcard address.
 * The sender gets an upload form and a generic status. There is no endpoint for listing/reading books.
 */
internal class BookTransfer(
    address: Inet4Address,
    private val shelf: BookShelf,
    private val form: ByteArray,
) : Closeable {
    private val listener = ServerSocket(0, 3, address)
    private val path = "/" + UUID.randomUUID().toString().replace("-", "")
    private val authority = requireNotNull(address.hostAddress) + ":" + listener.localPort
    val url = "http://$authority$path"
    @Volatile private var client: Socket? = null

    override fun close() {
        runCatching { listener.close() }
        runCatching { client?.close() }
    }

    fun receive(onUpload: () -> Unit): ImportResult {
        while (!listener.isClosed) {
            val socket = listener.accept()
            client = socket
            try {
                socket.use {
                    if (listener.isClosed) throw IOException("已取消")
                    val result = exchange(it, onUpload)
                    if (result != null) return result
                }
            } catch (e: InvalidBook) {
                throw e
            } catch (_: IOException) {
                // Browsers can pre-open idle sockets and request icons. Keep the actual form available.
                if (listener.isClosed) break
            } finally {
                client = null
            }
        }
        throw IOException("传书已结束")
    }

    private fun exchange(socket: Socket, onUpload: () -> Unit): ImportResult? {
        socket.soTimeout = 3500
        val input = socket.getInputStream().buffered()
        val output = socket.getOutputStream()
        fun reply(status: String, data: ByteArray = ByteArray(0), type: String = "text/plain") {
            val headers = "HTTP/1.1 $status\r\nConnection: close\r\nContent-Type: $type; charset=utf-8\r\n" +
                "Content-Length: " + data.size + "\r\nCache-Control: no-store\r\nReferrer-Policy: no-referrer\r\n" +
                "X-Content-Type-Options: nosniff\r\nContent-Security-Policy: default-src 'none'; script-src 'unsafe-inline'; " +
                "style-src 'unsafe-inline'; connect-src 'self'; frame-ancestors 'none'; base-uri 'none'\r\n\r\n"
            output.write(headers.toByteArray(Charsets.US_ASCII))
            output.write(data)
            output.flush()
        }
        var budget = 16 * 1024
        fun line(): String = buildString {
            while (--budget >= 0) {
                val b = input.read()
                if (b == -1) throw EOFException()
                if (b == 10) return@buildString
                if (b != 13) append(b.toChar())
            }
            throw IOException("请求头太大")
        }
        val request = line().split(' ')
        if (request.size != 3 || request[1] != path) {
            reply("404 Not Found")
            return null
        }
        val headers = mutableMapOf<String, String>()
        while (true) {
            val row = line()
            if (row.isEmpty()) break
            val key = row.substringBefore(':').trim().lowercase()
            if (key in headers && key in setOf("content-length", "host", "origin")) throw IOException("重复请求头")
            headers[key] = row.substringAfter(':', "").trim()
        }
        if (headers["host"] != authority || "transfer-encoding" in headers) {
            reply("400 Bad Request")
            return null
        }
        if (request[0] == "GET") {
            reply("200 OK", form, "text/html")
            return null
        }
        if (request[0] != "POST" || headers["origin"] != "http://$authority" || headers["x-book"] == null) {
            reply("403 Forbidden")
            return null
        }
        val length = headers["content-length"]?.toIntOrNull() ?: 0
        val name = runCatching { URLDecoder.decode(headers.getValue("x-book"), "UTF-8") }.getOrNull().orEmpty()
        if (length !in 1..BookShelf.MAX_BYTES || name.length > 512 ||
            name.substringAfterLast('.').lowercase() !in setOf("txt", "epub")
        ) {
            reply("400 Bad Request", "请选择 24 MB 内的 TXT 或 EPUB".toByteArray())
            return null
        }
        socket.soTimeout = 15000
        if (headers["expect"].equals("100-continue", ignoreCase = true)) {
            output.write("HTTP/1.1 100 Continue\r\n\r\n".toByteArray())
        }
        onUpload()
        val result = try {
            shelf.import(name, Body(input, length)) {
                if (listener.isClosed) throw IOException("已取消")
            }
        } catch (error: Exception) {
            val message = if (error is InvalidBook) error.message ?: "无法导入" else "传输中断，请在手表上重新传书"
            runCatching { reply("422 Unprocessable Content", message.toByteArray()) }
            throw InvalidBook(message)
        }
        runCatching { reply("200 OK", (if (result.duplicate) "书架中已有这本书，已保留进度" else "导入成功，请在手表上阅读").toByteArray()) }
        return result
    }

    private class Body(input: InputStream, var remaining: Int) : FilterInputStream(input) {
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (remaining == 0) return -1
            val n = super.read(b, off, minOf(remaining, len))
            if (n < 0) throw EOFException()
            remaining -= n
            return n
        }
    }
}
