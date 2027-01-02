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

internal enum class TransferKind(
    val noun: String, val header: String, val extensions: Set<String>, val limit: Int,
    val formats: String, val mime: String,
) {
    BOOK("电子书", "x-book", setOf("txt", "epub"), BookShelf.MAX_BYTES,
        "TXT 或未加密的文字版 EPUB", "text/plain,application/epub+zip"),
    FONT("字体", "x-font", setOf("ttf", "otf"), ReaderFontStore.MAX_BYTES,
        "TTF 或 OTF", "font/ttf,font/otf,application/x-font-ttf,application/x-font-opentype,application/octet-stream"),
    ;

    val instruction get() = "请选择 ${limit / 1024 / 1024} MB 内的 $formats"
    fun form(template: String) = template
        .replace("{{noun}}", noun)
        .replace("{{formats}}", formats)
        .replace("{{limit}}", limit.toString())
        .replace("{{mb}}", (limit / 1024 / 1024).toString())
        .replace("{{accept}}", extensions.joinToString(",") { ".$it" } + "," + mime)
        .replace("{{header}}", header)
        .replace("{{instruction}}", instruction)
        .toByteArray()
}

internal class BookTransfer(
    address: Inet4Address,
    shelf: BookShelf,
    form: ByteArray,
) : ReaderTransfer<ImportResult>(address, form, TransferKind.BOOK, shelf::import, {
    if (it.duplicate) "书架中已有这本书，已保留进度" else "导入成功，请在手表上阅读"
})

internal class FontTransfer(
    address: Inet4Address,
    store: ReaderFontStore,
    form: ByteArray,
) : ReaderTransfer<ReaderFontFile>(address, form, TransferKind.FONT, store::import, {
    "字体已保存，请在手表上预览并选择「使用」"
})

/** One foreground Wi-Fi transfer, with a dedicated form and importer for the selected file type. */
internal open class ReaderTransfer<T : Any>(
    address: Inet4Address,
    private val form: ByteArray,
    private val kind: TransferKind,
    private val save: (String, InputStream, () -> Unit) -> T,
    private val success: (T) -> String,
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

    fun receive(onUpload: () -> Unit): T {
        while (!listener.isClosed) {
            val socket = listener.accept()
            client = socket
            try {
                socket.use {
                    if (listener.isClosed) throw IOException("已取消")
                    val result = exchange(it, onUpload)
                    if (result != null) return result
                }
            } catch (e: InvalidReaderFile) {
                throw e
            } catch (_: IOException) {
                // Browsers can pre-open idle sockets and request icons. Keep the actual form available.
                if (listener.isClosed) break
            } finally {
                client = null
            }
        }
        throw IOException("传输已结束")
    }

    private fun exchange(socket: Socket, onUpload: () -> Unit): T? {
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
            if (key in headers && key in setOf("content-length", "host", "origin", kind.header)) throw IOException("重复请求头")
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
        if (request[0] != "POST" || headers["origin"] != "http://$authority" || headers[kind.header] == null) {
            reply("403 Forbidden")
            return null
        }
        val length = headers["content-length"]?.toIntOrNull() ?: 0
        val name = runCatching { URLDecoder.decode(headers.getValue(kind.header), "UTF-8") }.getOrNull().orEmpty()
        if (length !in 1..kind.limit || name.length > 512 ||
            name.substringAfterLast('.', "").lowercase() !in kind.extensions
        ) {
            reply("400 Bad Request", kind.instruction.toByteArray())
            return null
        }
        socket.soTimeout = 15000
        if (headers["expect"].equals("100-continue", ignoreCase = true)) {
            output.write("HTTP/1.1 100 Continue\r\n\r\n".toByteArray())
        }
        onUpload()
        val result = try {
            save(name, Body(input, length)) {
                if (listener.isClosed) throw IOException("已取消")
            }
        } catch (error: Exception) {
            val message = if (error is InvalidReaderFile) error.message ?: "无法导入" else "传输中断，请在手表上重新扫码"
            runCatching { reply("422 Unprocessable Content", message.toByteArray()) }
            throw InvalidReaderFile(message)
        }
        runCatching { reply("200 OK", success(result).toByteArray()) }
        return result
    }

    private class Body(input: InputStream, var remaining: Int) : FilterInputStream(input) {
        override fun read(): Int {
            if (remaining == 0) return -1
            val byte = super.read()
            if (byte < 0) throw EOFException()
            remaining--
            return byte
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            if (remaining == 0) return -1
            val n = super.read(b, off, minOf(remaining, len))
            if (n < 0) throw EOFException()
            remaining -= n
            return n
        }
    }
}
