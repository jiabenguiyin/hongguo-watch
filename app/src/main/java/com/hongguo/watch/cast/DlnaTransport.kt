// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.cast

import com.hongguo.watch.cast.DlnaProtocol.field
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.URI
import java.util.Locale
import javax.net.SocketFactory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.w3c.dom.Element

internal fun InputStream.httpLine(limit: Int = 2048): String {
    val bytes = ByteArrayOutputStream()
    while (bytes.size() < limit) {
        when (val c = read()) {
            -1 -> throw EOFException()
            10 -> return bytes.toString("ISO-8859-1").removeSuffix("\r")
            else -> bytes.write(c)
        }
    }
    throw IOException("HTTP line too long")
}

internal fun InputStream.httpHeaders(): Map<String, String> {
    val headers = mutableMapOf<String, String>()
    var budget = 16 * 1024
    while (budget > 0) {
        val line = httpLine(4096)
        if (line.isEmpty()) return headers
        budget -= line.length + 2
        if (':' !in line) throw IOException("Malformed header")
        val key = line.substringBefore(':').trim().lowercase(Locale.ROOT)
        if (key in headers && key in setOf("range", "content-length", "transfer-encoding")) throw IOException("Duplicate header")
        headers[key] = line.substringAfter(':').trim()
    }
    throw IOException("HTTP headers too long")
}

private fun InputStream.xmlBody(headers: Map<String, String>): String {
    val max = 128 * 1024
    val bytes = ByteArrayOutputStream()
    val buffer = ByteArray(4096)
    fun readPart(size: Int) {
        if (size < 0 || size > max - bytes.size()) throw IOException("Invalid body size")
        var rest = size
        while (rest > 0) {
            val count = read(buffer, 0, minOf(rest, buffer.size))
            if (count < 0) throw EOFException()
            bytes.write(buffer, 0, count)
            rest -= count
        }
    }
    when {
        "transfer-encoding" in headers -> {
            if (!headers["transfer-encoding"].equals("chunked", true)) throw IOException("Unsupported encoding")
            while (true) {
                val length = httpLine(128).substringBefore(';').trim().toIntOrNull(16) ?: throw IOException("Bad chunk")
                if (length == 0) break
                readPart(length)
                if (httpLine(8).isNotEmpty()) throw IOException("Bad chunk boundary")
            }
        }
        "content-length" in headers -> readPart(headers.getValue("content-length").toIntOrNull() ?: -1)
        else -> while (true) {
            val n = read(buffer)
            if (n < 0) break
            if (n > max - bytes.size()) throw IOException("Oversized device response")
            bytes.write(buffer, 0, n)
        }
    }
    return bytes.toString("UTF-8").removePrefix("\uFEFF")
}

/** 只向 SSDP 来源的同一 IPv4 端点发送 DLNA 命令。没有重定向、代理、凭据或外部 URL。 */
internal class DlnaTransport(private val sockets: SocketFactory) {
    suspend fun describe(uri: URI, peer: java.net.Inet4Address): Renderer? {
        val response = exchange(peer, uri)
        if (response.first != 200) return null
        return DlnaProtocol.renderer(uri, peer, response.second)
    }

    suspend fun call(tv: Renderer, command: String, args: Map<String, String> = emptyMap()): Element =
        call(tv.address, tv.control, tv.service, command, args)

    suspend fun getServiceXml(tv: Renderer, service: DlnaService): Element? {
        val uri = service.scpd ?: return null
        val (status, text) = exchange(tv.address, uri)
        return if (status == 200) DlnaProtocol.xml(text).documentElement else null
    }

    suspend fun call(
        tv: Renderer,
        service: DlnaService,
        command: String,
        args: Map<String, String>,
        timeoutMs: Int = 5_000,
    ): Element = call(tv.address, service.control, service.type, command, args, timeoutMs)

    private suspend fun call(
        peer: java.net.Inet4Address,
        uri: URI,
        service: String,
        command: String,
        args: Map<String, String>,
        timeoutMs: Int = 5_000,
    ): Element {
        val (status, text) = exchange(peer, uri, "$service#$command", DlnaProtocol.envelope(service, command, args), timeoutMs)
        if (text.isBlank()) throw DlnaFault(status)
        val root = try {
            DlnaProtocol.xml(text).documentElement
        } catch (error: Exception) {
            if (status !in 200..299) throw DlnaFault(status)
            throw error
        }
        val fault = root.field("errorCode").toIntOrNull()
        if (fault != null || status !in 200..299) throw DlnaFault(fault ?: status)
        return root.getElementsByTagNameNS("*", command + "Response").item(0) as? Element
            ?: throw IOException("No DLNA response")
    }

    private suspend fun exchange(
        peer: java.net.Inet4Address,
        uri: URI,
        action: String? = null,
        xml: String = "",
        timeoutMs: Int = if (action == null) 2_800 else 5_000,
    ): Pair<Int, String> = withTimeout(timeoutMs.toLong()) {
        require(DlnaProtocol.allowed(uri, peer))
        val port = uri.port.takeIf { it > 0 } ?: 80
        val absolute = URI(uri.toASCIIString())
        val path = absolute.rawPath.orEmpty().ifEmpty { "/" } + (absolute.rawQuery?.let { "?$it" } ?: "")
        val body = xml.toByteArray()
        val header = buildString {
            append(if (action == null) "GET" else "POST")
            append(" $path HTTP/1.1\r\nHost: ${peer.hostAddress}:$port\r\nConnection: close\r\n")
            if (action != null) {
                append("Content-Type: text/xml; charset=\"utf-8\"\r\nSOAPACTION: \"$action\"\r\n")
                append("Content-Length: ${body.size}\r\n")
            }
            append("\r\n")
        }
        withContext(Dispatchers.IO) {
            suspendCancellableCoroutine { cont ->
                val socket = sockets.createSocket()
                cont.invokeOnCancellation { runCatching { socket.close() } }
                cont.resumeWith(runCatching {
                    socket.use {
                        it.soTimeout = minOf(if (action == null) 1600 else 3400, timeoutMs)
                        it.connect(InetSocketAddress(peer, port), minOf(1400, timeoutMs))
                        val output = it.getOutputStream()
                        output.write(header.toByteArray(Charsets.US_ASCII))
                        if (body.isNotEmpty()) output.write(body)
                        output.flush()
                        val stream = it.getInputStream().buffered()
                        val status = stream.httpLine().split(' ').getOrNull(1)?.toIntOrNull()
                            ?: throw IOException("Invalid HTTP status")
                        status to stream.xmlBody(stream.httpHeaders())
                    }
                })
            }
        }
    }
}
