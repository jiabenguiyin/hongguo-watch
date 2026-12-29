// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.upstream

import java.io.IOException
import java.net.InetAddress
import java.net.Proxy
import java.util.concurrent.TimeUnit
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Test

class RemoteVideoTest {
    @Test fun distinguishServerRejectionAndRateLimitFromUnsupportedRange() {
        assertEquals("播放请求过于频繁，请稍后重试", MediaRangeHttpException(429).message)
        assertEquals("视频连接超时，请重试", MediaRangeHttpException(504).message)
        assertEquals("播放请求被拒绝（HTTP 403）", MediaRangeHttpException(403).message)
        assertEquals("视频服务器不支持分段读取（HTTP 200）", MediaRangeHttpException(200).message)
        assertEquals("视频服务暂时不可用，请稍后重试", MediaRangeHttpException(503).message)
    }

    private val media = byteArrayOf(1, 2, 3, 4)
    private val officialUrl = "https://v1.qznovelvod.com/media"

    @Test fun unitCaseAndHeaderWhitespaceDoNotInvalidateOtherwiseExactRanges() {
        for (header in listOf("Bytes 0-3/4", "BYTES   0-3/4", "bytes\t0-3/4")) {
            RemoteVideo(fixture { response(it, 206, header) }, stream()).use { video ->
                video.prepare()
                assertEquals(4L, video.total)
                assertArrayEquals(media, video.read(0, 4))
            }
        }
    }

    @Test fun duplicateAndMismatchedRangesAreNeverPlayed() {
        val duplicate = fixture { req ->
            response(req, 206, "bytes 0-3/4").newBuilder().addHeader("Content-Range", "bytes 4-7/8").build()
        }
        RemoteVideo(duplicate, stream()).use { video ->
            assertEquals("missing_or_multiple", assertThrows(MediaRangeFormatException::class.java) { video.prepare() }.fault)
        }
        RemoteVideo(fixture { response(it, 206, "bytes 0-2/4") }, stream()).use { video ->
            assertEquals("bounds", assertThrows(MediaRangeFormatException::class.java) { video.prepare() }.fault)
        }
    }

    @Test fun fasterProbeOnlyAppliesToPrimaryWithAReadyBackup() {
        fun timeouts(ready: Boolean, backup: Boolean = false, ceiling: Long = 0L): List<Int> {
            val seen = mutableListOf<Int>()
            val client = OkHttpClient.Builder()
                .connectTimeout(ceiling, TimeUnit.SECONDS).readTimeout(ceiling, TimeUnit.SECONDS)
                .callTimeout(ceiling, TimeUnit.SECONDS)
                .addInterceptor { chain ->
                    seen += chain.connectTimeoutMillis()
                    seen += chain.readTimeoutMillis()
                    seen += TimeUnit.NANOSECONDS.toMillis(chain.call().timeout().timeoutNanos()).toInt()
                    response(chain.request(), 206, "bytes 0-3/4")
                }.build()
            RemoteVideo(client, stream(isBackup = backup), hasReadyBackup = ready).use { it.prepare() }
            return seen
        }
        assertEquals(listOf(4_000, 5_000, 8_000), timeouts(true))
        assertEquals(listOf(6_000, 7_000, 12_000), timeouts(false))
        assertEquals(listOf(6_000, 7_000, 12_000), timeouts(true, backup = true))
        assertEquals(listOf(2_000, 2_000, 2_000), timeouts(true, ceiling = 2))
    }

    @Test
    fun partialResponseWithMissingMalformedOrInvalidRangeHasTypedFailure() {
        val invalidHeaders = listOf(
            null,
            "bytes 0-3/*",
            "bytes 0-3/0",
            "bytes 1-3/4",
            "bytes 0-2/4",
            "bytes 0-3/9223372036854775808",
            "bytes 9223372036854775808-3/4",
            "bytes 0-9223372036854775808/4",
        )
        for (header in invalidHeaders) {
            val client = fixture { response(it, 206, header) }
            RemoteVideo(client, stream()).use {
                assertThrows("Content-Range: $header", MediaRangeFormatException::class.java) { it.prepare() }
            }
        }
    }

    @Test
    fun nonPartialResponseRetainsHttpStatus() {
        for (status in listOf(200, 403, 404, 429)) {
            val client = fixture { response(it, status) }
            RemoteVideo(client, stream()).use {
                val error = assertThrows(MediaRangeHttpException::class.java) { it.prepare() }
                assertEquals(status, error.statusCode)
            }
        }
    }

    @Test
    fun deliberateMediaRejectionCarriesToThePlayerAndStopsFurtherRangeCalls() {
        for (status in listOf(401, 403, 429)) {
            var requests = 0
            val client = fixture { request ->
                if (++requests == 1) response(request, 206, "bytes 0-3/4") else response(request, status)
            }
            RemoteVideo(client, stream()).use { video ->
                video.prepare()
                assertThrows(MediaRangeHttpException::class.java) { video.openRead(2, 2).close() }
                assertEquals(status, video.upstreamRejection()?.statusCode)
                assertThrows(MediaRangeHttpException::class.java) { video.openRead(2, 2).close() }
            }
            assertEquals(2, requests)
        }
    }

    @Test
    fun rejectsChangedTotalWhenOpeningLaterRange() {
        val ranges = mutableListOf<String?>()
        val client = fixture { request ->
            ranges += request.header("Range")
            if (ranges.size == 1) response(request, 206, "bytes 0-3/4")
            else response(request, 206, "bytes 2-3/5")
        }
        RemoteVideo(client, stream()).use { video ->
            video.prepare()
            assertEquals(4L, video.total)
            assertArrayEquals(byteArrayOf(2, 3), video.read(1, 2))
            assertThrows(MediaRangeFormatException::class.java) { video.openRead(2, 2).close() }
        }
        assertEquals(listOf("bytes=0-262143", "bytes=2-3"), ranges)
    }

    @Test
    fun backupRejectsUnapprovedHostBeforeRequest() {
        val url = "https://not-qznovelvod.com.invalid/media?token=fixture-token"
        val client = fixture { throw AssertionError("Rejected backup reached the HTTP client") }
        val error = assertThrows(IOException::class.java) {
            RemoteVideo(client, stream(url, isBackup = true)).use { it.prepare() }
        }
        assertFalse(error.message.orEmpty().contains("fixture-token"))
    }

    @Test
    fun backupDoesNotFollowRedirectWhilePrimaryStillDoes() {
        MockWebServer().use { server ->
            repeat(2) {
                server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "/media"))
            }
            server.enqueue(
                MockResponse().setResponseCode(206).setHeader("Content-Range", "bytes 0-3/4")
                    .setBody(Buffer().write(media)),
            )
            server.start(InetAddress.getByName("127.0.0.1"), 0)
            val loopbackUrl = server.url("/redirect")
            val client = OkHttpClient.Builder()
                .proxy(Proxy.NO_PROXY)
                .callTimeout(5, TimeUnit.SECONDS)
                .followRedirects(true)
                .followSslRedirects(true)
                .addInterceptor { chain ->
                    // RemoteVideo validates the original URL before OkHttp. Rewrite it here so
                    // OkHttp's own redirect handling runs against a local server only.
                    assertEquals(officialUrl, chain.request().url.toString())
                    chain.proceed(chain.request().newBuilder().url(loopbackUrl).build())
                }
                .build()

            RemoteVideo(client, stream(isBackup = true)).use {
                val error = assertThrows(MediaRangeHttpException::class.java) { it.prepare() }
                assertEquals(302, error.statusCode)
            }
            assertEquals(1, server.requestCount)
            RemoteVideo(client, stream()).use {
                assertArrayEquals(media, it.prepare().read(0, media.size))
            }
            assertEquals(3, server.requestCount)
        }
    }

    @Test
    fun backupFollowsSafePublicCdnRedirectAndBlocksPrivateTargets() {
        val seenUrls = mutableListOf<String>()
        val client = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val req = chain.request()
                val url = req.url.toString()
                seenUrls += url
                if (url == officialUrl) {
                    Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(302)
                        .message("Found")
                        .header("Location", "https://v2.fqnovelvod.com/edge-media")
                        .body(ByteArray(0).toResponseBody())
                        .build()
                } else {
                    response(req, 206, "bytes 0-3/4")
                }
            }
            .build()

        RemoteVideo(client, stream(isBackup = true)).use { video ->
            assertArrayEquals(media, video.prepare().read(0, media.size))
        }
        assertEquals(
            listOf(officialUrl, "https://v2.fqnovelvod.com/edge-media"),
            seenUrls,
        )

        // Private IP, loopback, credentials, and non-standard ports must stay blocked.
        val privateTargets = listOf(
            "https://127.0.0.1/media",
            "https://192.168.1.1/media",
            "https://10.0.0.5/media",
            "https://localhost/media",
            "https://user:pass@v2.fqnovelvod.com/media",
            "http://v2.fqnovelvod.com:8080/media",
        )
        for (badTarget in privateTargets) {
            val badClient = OkHttpClient.Builder()
                .addInterceptor { chain ->
                    val req = chain.request()
                    Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(302)
                        .message("Found")
                        .header("Location", badTarget)
                        .body(ByteArray(0).toResponseBody())
                        .build()
                }
                .build()
            RemoteVideo(badClient, stream(isBackup = true)).use { video ->
                val err = assertThrows("Target $badTarget", MediaRangeHttpException::class.java) {
                    video.prepare()
                }
                assertEquals(302, err.statusCode)
            }
        }
    }

    private fun stream(url: String = officialUrl, isBackup: Boolean = false): StreamInfo =
        StreamInfo(url, key = null, quality = "480p", isCdnBackup = isBackup)

    private fun fixture(respond: (Request) -> Response): OkHttpClient =
        OkHttpClient.Builder().addInterceptor { respond(it.request()) }.build()

    private fun response(request: Request, status: Int, range: String? = null): Response =
        Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(status).message("fixture")
            .apply { if (range != null) header("Content-Range", range) }
            .body(media.toResponseBody())
            .build()
}
