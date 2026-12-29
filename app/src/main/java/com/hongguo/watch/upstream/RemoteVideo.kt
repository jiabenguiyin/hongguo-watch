// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.upstream

// 远程视频资源处理：管理播放数据读取与资源关闭。

import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.ProtocolException
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

internal class MediaRangeHttpException(val statusCode: Int) : IOException(mediaHttpHint(statusCode))

internal fun mediaHttpHint(statusCode: Int): String =
    when (statusCode) {
        401, 403 -> "播放请求被拒绝（HTTP $statusCode）"
        404, 410 -> "视频地址已失效，请重试"
        408, 504 -> "视频连接超时，请重试"
        429 -> "播放请求过于频繁，请稍后重试"
        in 500..599 -> "视频服务暂时不可用，请稍后重试"
        in 200..299, 416 -> "视频服务器不支持分段读取（HTTP $statusCode）"
        else -> "视频读取失败（HTTP $statusCode）"
    }

internal class MediaRangeFormatException(val fault: String = "invalid") :
    IOException("视频分段响应异常")

/** 本地播放和电视投屏共用首段准备逻辑。取消时中断在途请求。 */
internal suspend fun RemoteVideo.prepareForPlayback(): RemoteVideo = withContext(Dispatchers.IO) {
    suspendCancellableCoroutine { continuation ->
        continuation.invokeOnCancellation { close() }
        continuation.resumeWith(runCatching { prepare() }.onFailure { close() })
    }
}

internal fun isSafeBackupRedirectTarget(url: HttpUrl): Boolean {
    val validSchemeAndPort =
        (url.isHttps && url.port == 443) || (!url.isHttps && url.scheme == "http" && url.port == 80)
    if (!validSchemeAndPort) return false
    if (url.username.isNotEmpty() || url.password.isNotEmpty() || url.fragment != null) return false
    val host = url.host.lowercase(Locale.ROOT).trimEnd('.')
    if (host.isEmpty()) return false
    if (
        host == "localhost" ||
        host.endsWith(".localhost") ||
        host.endsWith(".local") ||
        host.endsWith(".internal") ||
        host.endsWith(".invalid")
    ) {
        return false
    }
    if (isPrivateOrLoopbackLiteral(host)) return false
    return true
}

private fun isPrivateOrLoopbackLiteral(host: String): Boolean {
    val cleaned = host.removePrefix("[").removeSuffix("]")
    val isIpLiteral = cleaned.contains(':') || cleaned.all { it in '0'..'9' || it == '.' }
    if (!isIpLiteral) return false
    val address = runCatching { InetAddress.getByName(cleaned) }.getOrNull() ?: return true
    if (
        address.isAnyLocalAddress ||
        address.isLoopbackAddress ||
        address.isLinkLocalAddress ||
        address.isSiteLocalAddress ||
        address.isMulticastAddress
    ) {
        return true
    }
    val bytes = address.address
    if (bytes.size == 4) {
        val b0 = bytes[0].toInt() and 0xff
        val b1 = bytes[1].toInt() and 0xff
        // 100.64.0.0/10 (CGNAT) and 0.0.0.0/8
        if (b0 == 0 || (b0 == 100 && b1 in 64..127)) return true
    } else if (bytes.size == 16) {
        val b0 = bytes[0].toInt() and 0xff
        // fc00::/7 unique local IPv6
        if ((b0 and 0xfe) == 0xfc) return true
    }
    return false
}

private val REDIRECT_CODES = setOf(301, 302, 303, 307, 308)
private const val MAX_BACKUP_REDIRECTS = 3

private fun safeBackupRedirectInterceptor(): Interceptor = Interceptor { chain ->
    var request = chain.request()
    var response = chain.proceed(request)
    var hops = 0
    while (response.code in REDIRECT_CODES && hops < MAX_BACKUP_REDIRECTS) {
        val location = response.header("Location")?.trim().orEmpty()
        if (location.isEmpty()) break
        val target = response.request.url.resolve(location)
        if (target == null || !isSafeBackupRedirectTarget(target)) {
            break
        }
        response.close()
        request = request.newBuilder().url(target).build()
        response = chain.proceed(request)
        hops++
    }
    response
}

internal fun OkHttpClient.forCdnBackup(): OkHttpClient =
    newBuilder()
        .followRedirects(false)
        .followSslRedirects(false)
        .apply { interceptors().add(0, safeBackupRedirectInterceptor()) }
        .build()

/** One playback stream. No listening socket or local HTTP service. */
class RemoteVideo @JvmOverloads constructor(
    http: OkHttpClient,
    val info: StreamInfo,
    private val userAgent: String = VendorConstants.contentVideoUa,
    private val referer: String? = "https://novel.snssdk.com/",
    hasReadyBackup: Boolean = false,
) : Closeable {
    private val transport = if (info.isCdnBackup) http.forCdnBackup() else http
    // Only shorten the primary probe when the current rendition has a usable second CDN.
    // The backup, continued reads, cache and casting keep their ordinary timeouts.
    private val quickProbe = hasReadyBackup && !info.isCdnBackup
    private val prepareTransport = transport.newBuilder()
        .connectTimeout(
            probeLimit(transport.connectTimeoutMillis, if (quickProbe) 4_000L else PREPARE_CONNECT_TIMEOUT_MS),
            TimeUnit.MILLISECONDS,
        )
        .readTimeout(
            probeLimit(transport.readTimeoutMillis, if (quickProbe) 5_000L else PREPARE_READ_TIMEOUT_MS),
            TimeUnit.MILLISECONDS,
        )
        .callTimeout(
            probeLimit(transport.callTimeoutMillis, if (quickProbe) 8_000L else PREPARE_CALL_TIMEOUT_MS),
            TimeUnit.MILLISECONDS,
        )
        .build()
    private val upstreamRejection = AtomicReference<MediaRangeHttpException?>(null)
    @Volatile private var closed = false
    private val calls = mutableSetOf<Call>()

    data class Range(val bytes: ByteArray, val total: Long)

    var total: Long = 0
        private set

    private lateinit var prepared: MediaCrypto.Prepared
    @Volatile private var prefix = byteArrayOf()
    private var partialIndex = false

    private fun newCall(start: Long, end: Long, forPrepare: Boolean = false): Call {
        if (closed) throw IOException("播放请求已取消")
        upstreamRejection.get()?.let { throw it }
        require(start >= 0 && end >= start && end - start < 8 * 1024 * 1024)
        if (info.isCdnBackup && !PlaybackModels.isOfficialBackup(info.url)) {
            throw IOException("备用视频地址无效")
        }
        val request =
            Request.Builder()
                .url(info.url)
                .header("User-Agent", userAgent)
                .apply { if (!referer.isNullOrBlank()) header("Referer", referer) }
                .header("Range", "bytes=$start-$end")
                .header("Accept-Encoding", "identity")
                .build()
        val client = if (forPrepare) prepareTransport else transport
        val call = client.newCall(request)
        synchronized(calls) {
            if (closed) throw IOException("播放请求已取消")
            calls += call
        }
        return call
    }

    private fun rangeSize(response: Response, start: Long, end: Long): Pair<Int, Long> {
        if (response.code != 206) {
            val failure = MediaRangeHttpException(response.code)
            if (response.code == 401 || response.code == 403 || response.code == 429) {
                upstreamRejection.compareAndSet(null, failure)
            }
            throw failure
        }
        val header = response.headers("Content-Range").singleOrNull()
            ?: throw MediaRangeFormatException("missing_or_multiple")
        val match = CONTENT_RANGE.matchEntire(header.trim())
            ?: throw MediaRangeFormatException("syntax")
        val (begin, finish, size) = match.destructured
        val full = size.toLongOrNull() ?: throw MediaRangeFormatException("size")
        if (full <= start) throw MediaRangeFormatException("size")
        val last = minOf(end, full - 1)
        if (begin.toLongOrNull() != start || finish.toLongOrNull() != last)
            throw MediaRangeFormatException("bounds")
        if (total != 0L && full != total) throw MediaRangeFormatException("total_changed")
        return (last - start + 1).toInt() to full
    }

    private fun range(start: Long, end: Long, forPrepare: Boolean = false): Range {
        val call = newCall(start, end, forPrepare = forPrepare)
        try {
            return RequestScope.execute(call) { response ->
                val (n, full) = rangeSize(response, start, end)
                val body = response.body ?: throw MediaRangeFormatException()
                val bytes = body.source().readByteArray(n.toLong())
                Range(bytes, full)
            }
        } catch (_: ProtocolException) {
            throw MediaRangeFormatException()
        } finally {
            synchronized(calls) { calls -= call }
        }
    }

    /**
     * Consume the index progressively within one request. Avoid a second round trip when moov ends
     * after the initial probe but inside the existing 256 KiB range.
     */
    private fun indexPrefix(initialBytes: Int): Range {
        val call = newCall(0, 256 * 1024 - 1, forPrepare = true)
        try {
            return RequestScope.execute(call) { response ->
                val (size, full) = rangeSize(response, 0, 256 * 1024 - 1)
                val source = (response.body ?: throw MediaRangeFormatException()).source()
                val first = source.readByteArray(minOf(initialBytes, size).toLong())
                val needed = minOf(MediaCrypto.headerEnd(first, full), size)
                val bytes =
                    if (needed > first.size)
                        first + source.readByteArray((needed - first.size).toLong())
                    else first
                Range(bytes, full)
            }
        } catch (_: ProtocolException) {
            throw MediaRangeFormatException()
        } finally {
            synchronized(calls) { calls -= call }
        }
    }

    /**
     * One bounded HTTP range, delivered as bytes arrive instead of waiting for the whole body. The
     * playback data source owns this reader; close() interrupts an outstanding body read.
     */
    fun openRead(start: Long, length: Int): InputStream {
        check(::prepared.isInitialized)
        require(start in 0 until total && length in 1..1024 * 1024)
        val end = start + minOf(total - start, length.toLong()) - 1
        val call = newCall(start, end)
        // The player may stop consuming a range while paused or sufficiently buffered.
        // A wall-clock call timeout would cancel healthy streams during that idle time.
        // Keep the client's connect/read timeouts and explicit close() cancellation.
        call.timeout().clearTimeout()
        var response: Response? = null
        try {
            val opened = call.execute()
            response = opened
            val (size, _) = rangeSize(opened, start, end)
            val input = (opened.body ?: throw MediaRangeFormatException()).byteStream()
            return object : InputStream() {
                private var position = start
                private var remaining = size
                private var readerClosed = false
                private val scratch = ByteArray(32 * 1024)

                override fun read(): Int {
                    val single = ByteArray(1)
                    return if (read(single, 0, 1) < 0) -1 else single[0].toInt() and 255
                }

                override fun read(target: ByteArray, offset: Int, count: Int): Int {
                    require(offset >= 0 && count >= 0 && offset <= target.size - count)
                    if (count == 0) return 0
                    if (readerClosed || closed) throw IOException("播放请求已取消")
                    if (remaining == 0) return -1
                    val n = try {
                        input.read(scratch, 0, minOf(count, remaining, scratch.size))
                    } catch (_: ProtocolException) {
                        throw MediaRangeFormatException()
                    }
                    if (n < 0) throw java.io.EOFException("视频分段意外结束")
                    if (info.key == null) {
                        scratch.copyInto(target, offset, endIndex = n)
                    } else {
                        MediaCrypto.decrypt(scratch.copyOf(n), position, info.key, prepared)
                            .copyInto(target, offset)
                    }
                    position += n
                    remaining -= n
                    return n
                }

                override fun close() {
                    if (readerClosed) return
                    readerClosed = true
                    if (remaining > 0) call.cancel()
                    opened.close()
                    synchronized(calls) { calls -= call }
                }
            }
        } catch (error: Exception) {
            call.cancel()
            response?.close()
            synchronized(calls) { calls -= call }
            if (error is ProtocolException) throw MediaRangeFormatException()
            throw error
        }
    }

    @JvmOverloads
    @Synchronized
    fun prepare(initialBytes: Int = 256 * 1024): RemoteVideo {
        require(initialBytes in 16 * 1024..256 * 1024)
        if (::prepared.isInitialized) return this
        val first = when {
            partialIndex -> Range(prefix, total)
            info.key != null && initialBytes < 256 * 1024 -> indexPrefix(initialBytes)
            else -> range(0, initialBytes - 1L, forPrepare = true)
        }
        return preparePrefix(first, allowMore = true)
    }

    /** 只取一个有界分段。大索引保留已读部分，到切集调用 prepare 时才补齐。 */
    @Synchronized
    internal fun stageNext(bytes: Int) {
        require(bytes in 16 * 1024..512 * 1024)
        check(!::prepared.isInitialized && !partialIndex)
        val first = range(0, bytes - 1L, forPrepare = true)
        if (first.bytes.size < 8 || String(first.bytes, 4, 4, Charsets.US_ASCII) != "ftyp") {
            throw MediaRangeFormatException()
        }
        preparePrefix(first, allowMore = false)
    }

    private fun preparePrefix(first: Range, allowMore: Boolean): RemoteVideo {
        total = first.total
        prefix = first.bytes
        if (info.key == null) {
            prepared = MediaCrypto.prepare(byteArrayOf(), null)
            return this
        }
        val end = MediaCrypto.headerEnd(first.bytes, total)
        if (!allowMore && end > first.bytes.size) {
            partialIndex = true
            return this
        }
        val header =
            if (end > first.bytes.size)
                first.bytes + range(first.bytes.size.toLong(), end - 1L, forPrepare = true).bytes
            else first.bytes.copyOf(end)
        if (header.size > prefix.size) prefix = header
        prepared = MediaCrypto.prepare(header, info.key)
        partialIndex = false
        if (prepared.samples.any { it.end > total }) throw IOException("视频样本超出资源大小")
        return this
    }

    /** Bounded warm-up. Retains raw bytes so decryption still uses the absolute sample offset. */
    @Synchronized
    fun warm(bytes: Int = 1024 * 1024): RemoteVideo {
        require(bytes in 256 * 1024..4 * 1024 * 1024)
        prepare()
        val size = minOf(total, bytes.toLong()).toInt()
        if (prefix.size < size) prefix = prefix + range(prefix.size.toLong(), size - 1L).bytes
        return this
    }

    /** Bytes already held locally; a player can consume these before another network range. */
    fun cachedBytes(start: Long): Int =
        (prefix.size.toLong() - start).coerceIn(0, Int.MAX_VALUE.toLong()).toInt()

    fun read(start: Long, length: Int): ByteArray {
        require(length in 1..1024 * 1024 && start >= 0)
        if (closed) throw IOException("播放请求已取消")
        if (start >= total) return byteArrayOf()
        val cached = prefix
        val end = start + minOf(total - start, length.toLong())
        val available = (minOf(end, cached.size.toLong()) - start).coerceAtLeast(0).toInt()
        val first =
            if (available > 0) cached.copyOfRange(start.toInt(), start.toInt() + available)
            else byteArrayOf()
        val raw =
            if (start + available < end) first + range(start + available, end - 1).bytes else first
        return if (info.key == null) raw else MediaCrypto.decrypt(raw, start, info.key, prepared)
    }

    /** Native IJK callbacks can lose the actual HTTP status. Keep it for the current source. */
    internal fun upstreamRejection(): MediaRangeHttpException? = upstreamRejection.get()

    /**
     * Coded video dimensions after prepare(); null before prepare or when the header has no
     * readable video track.
     */
    fun trackInfo(): VideoTracks.Track? {
        if (!::prepared.isInitialized) return null
        return VideoTracks.videoTrack(prepared.header)
    }

    override fun close() {
        synchronized(calls) {
            closed = true
            calls.toList().forEach { it.cancel() }
            calls.clear()
        }
    }

    private companion object {
        val CONTENT_RANGE = Regex("""bytes[ \t]+([0-9]+)-([0-9]+)/([0-9]+)""", RegexOption.IGNORE_CASE)
        fun probeLimit(configuredMs: Int, ceilingMs: Long): Long =
            if (configuredMs > 0) minOf(configuredMs.toLong(), ceilingMs) else ceilingMs
        const val PREPARE_CONNECT_TIMEOUT_MS = 6_000L
        const val PREPARE_READ_TIMEOUT_MS = 7_000L
        const val PREPARE_CALL_TIMEOUT_MS = 12_000L
    }
}
