// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.cast

import com.hongguo.watch.upstream.RemoteVideo
import java.io.Closeable
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.io.RandomAccessFile
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/** 单集只读数据源，不对接收端暴露磁盘路径、上游地址或请求凭据。 */
internal interface CastMedia : Closeable {
    val length: Long
    fun copy(range: LongRange, output: OutputStream, started: () -> Unit)

    class Local(private val file: File) : CastMedia {
        override val length = file.length().also { require(it > 0 && file.isFile) }
        override fun close() = Unit
        override fun copy(range: LongRange, output: OutputStream, started: () -> Unit) {
            RandomAccessFile(file, "r").use { input ->
                input.seek(range.first)
                val buffer = ByteArray(32 * 1024)
                var remaining = range.last - range.first + 1
                while (remaining > 0) {
                    val count = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
                    if (count <= 0) throw EOFException()
                    output.write(buffer, 0, count)
                    if (input.filePointer == range.first + count) started()
                    remaining -= count
                }
            }
        }
    }

    class Online(private val video: RemoteVideo) : CastMedia {
        override val length = video.total.also { require(it > 0) }
        override fun close() = video.close()
        override fun copy(range: LongRange, output: OutputStream, started: () -> Unit) {
            val buffer = ByteArray(32 * 1024)
            var pos = range.first
            while (pos <= range.last) {
                val cached = video.cachedBytes(pos)
                val remaining = range.last - pos + 1
                if (cached > 0) {
                    val bytes = video.read(pos, minOf(cached.toLong(), remaining, buffer.size.toLong()).toInt())
                    output.write(bytes)
                    if (pos == range.first) started()
                    pos += bytes.size
                } else {
                    val size = minOf(remaining, 512 * 1024L).toInt()
                    video.openRead(pos, size).use { input ->
                        var left = size
                        while (left > 0) {
                            val count = input.read(buffer, 0, minOf(left, buffer.size))
                            if (count <= 0) throw EOFException()
                            output.write(buffer, 0, count)
                            if (pos == range.first) started()
                            pos += count
                            left -= count
                        }
                    }
                }
            }
        }
    }
}

/** 每次选集都换端口和随机路径，只服务选中电视的 IP。关掉会话即中断所有读写。 */
internal class CastRelay(
    local: Inet4Address,
    private val recipient: Inet4Address,
    private val media: CastMedia,
) : Closeable {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val path = "/${UUID.randomUUID()}.mp4"
    private val clients = mutableSetOf<Socket>()
    private val server = ServerSocket(0, 3, local)
    val url = "http://${local.hostAddress}:${server.localPort}$path"
    val length get() = media.length
    val firstBytes = CompletableDeferred<Unit>()

    init {
        scope.launch {
            while (!server.isClosed) {
                val socket = try {
                    server.accept()
                } catch (_: IOException) {
                    break
                }
                val allowed = synchronized(clients) {
                    !server.isClosed && socket.inetAddress == recipient && clients.size < 3 && clients.add(socket)
                }
                if (!allowed) {
                    socket.close()
                    continue
                }
                launch {
                    try {
                        socket.use { serve(it) }
                    } catch (_: Exception) {
                        // 电视拖动、探测容器、切换影片都会主动断开旧请求。
                    } finally {
                        synchronized(clients) { clients.remove(socket) }
                    }
                }
            }
        }
    }

    private fun serve(socket: Socket) {
        socket.soTimeout = 4000
        val input = socket.getInputStream().buffered()
        val output = socket.getOutputStream()
        val line = input.httpLine().split(' ')
        fun reply(status: String, fields: String = "", size: Long = 0) {
            val text = "HTTP/1.1 $status\r\nConnection: close\r\nContent-Length: $size\r\n$fields\r\n"
            output.write(text.toByteArray(Charsets.US_ASCII))
        }
        if (line.size != 3 || line[1] != path) return reply("404 Not Found")
        if (line[0] != "GET" && line[0] != "HEAD") return reply("405 Method Not Allowed", "Allow: GET, HEAD\r\n")
        val requested = input.httpHeaders()["range"]
        val range = byteRange(requested, media.length)
            ?: return reply("416 Range Not Satisfiable", "Content-Range: bytes */${media.length}\r\n")
        val fields = buildString {
            append("Content-Type: video/mp4\r\nAccept-Ranges: bytes\r\nCache-Control: no-store\r\n")
            append("transferMode.dlna.org: Streaming\r\ncontentFeatures.dlna.org: DLNA.ORG_OP=01;DLNA.ORG_CI=0\r\n")
            if (requested != null) append("Content-Range: bytes ${range.first}-${range.last}/${media.length}\r\n")
        }
        reply(if (requested == null) "200 OK" else "206 Partial Content", fields, range.last - range.first + 1)
        if (line[0] == "GET") media.copy(range, output) { firstBytes.complete(Unit) }
    }

    override fun close() {
        synchronized(clients) {
            if (server.isClosed) return
            runCatching { server.close() }
            clients.forEach { runCatching { it.close() } }
            clients.clear()
        }
        firstBytes.cancel()
        scope.cancel()
        media.close()
    }

    companion object {
        private val RANGE = Regex("bytes=([0-9]*)-([0-9]*)", RegexOption.IGNORE_CASE)
        fun byteRange(raw: String?, length: Long): LongRange? {
            if (length <= 0) return null
            if (raw == null) return 0L until length
            val (left, right) = RANGE.matchEntire(raw.trim())?.destructured ?: return null
            if (left.isEmpty()) {
                val count = right.toLongOrNull()?.takeIf { it > 0L } ?: return null
                return (length - count).coerceAtLeast(0) until length
            }
            val start = left.toLongOrNull()?.takeIf { it < length } ?: return null
            val end = if (right.isEmpty()) length - 1 else right.toLongOrNull() ?: return null
            return (start..minOf(end, length - 1)).takeUnless { it.isEmpty() }
        }
    }
}
