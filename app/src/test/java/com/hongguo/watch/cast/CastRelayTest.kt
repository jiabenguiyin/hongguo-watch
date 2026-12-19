package com.hongguo.watch.cast

import com.hongguo.watch.upstream.RemoteVideo
import com.hongguo.watch.upstream.StreamInfo
import java.io.File
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class CastRelayTest {
    @get:Rule val folder = TemporaryFolder()
    private val loopback = InetAddress.getByName("127.0.0.1") as Inet4Address
    private val client = OkHttpClient.Builder().callTimeout(4, TimeUnit.SECONDS).build()
    private val bytes = ByteArray(700 * 1024) { (it % 251).toByte() }
    private fun file(): File = folder.newFile().apply { writeBytes(bytes) }
    private fun request(uri: String, range: String? = null, method: String = "GET") =
        client.newCall(Request.Builder().url(uri).method(method, null).apply {
            if (range != null) header("Range", range)
        }.build()).execute()

    @Test fun singleRangesOnlyNeverReadOutsideBounds() {
        assertEquals(0L..99L, CastRelay.byteRange(null, 100L))
        assertEquals(50L..99L, CastRelay.byteRange("bytes=50-", 100L))
        assertEquals(0L..99L, CastRelay.byteRange("bytes=-150", 100L))
        assertEquals(77L..99L, CastRelay.byteRange("bytes=-23", 100L))
        assertEquals(7L..8L, CastRelay.byteRange("bytes=7-1000", 9L))
        listOf("bytes=", "bytes=3-2","bytes=100-","bytes=-0","bytes=0-1,3-4","bytes=99999999999999999999-")
            .forEach { assertNull(CastRelay.byteRange(it, 100L)) }
    }

    @Test fun localSessionSupportsHeadSeekingWrongPathAndRevocation() {
        val media = CastMedia.Local(file())
        val relay = CastRelay(loopback, loopback, media)
        relay.use {
            request(it.url, method = "HEAD").use { head ->
                assertEquals(200, head.code)
                assertEquals(bytes.size.toString(), head.header("Content-Length"))
                assertEquals("bytes", head.header("Accept-Ranges"))
            }
            assertFalse(it.firstBytes.isCompleted)
            request(it.url + "-old").use { wrong -> assertEquals(404, wrong.code) }
            request(it.url, "bytes=123-231").use { response ->
                assertEquals(206, response.code)
                assertEquals("bytes 123-231/${bytes.size}", response.header("Content-Range"))
                assertArrayEquals(bytes.copyOfRange(123,232), response.body!!.bytes())
            }
            assertTrue(
                runBlocking {
                    withTimeoutOrNull(1_000) {
                        it.firstBytes.await()
                        true
                    } ?: false
                },
            )
            request(it.url, "bytes=999999-").use { invalid -> assertEquals(416, invalid.code) }
            request(it.url).use { all -> assertArrayEquals(bytes, all.body!!.bytes()) }
        }
        assertThrows(IOException::class.java) { request(relay.url).close() }
    }

    @Test fun unauthorizedReceiverCannotReadEvenWithTheRightPath() {
        val another = InetAddress.getByName("127.0.0.2") as Inet4Address
        CastRelay(loopback, another, CastMedia.Local(file())).use { server ->
            assertThrows(IOException::class.java) { request(server.url).close() }
            assertFalse(server.firstBytes.isCompleted)
        }
    }

    @Test fun onlineRelayCrossesThePreparedPrefixWithoutRepeatingIt() {
        MockWebServer().use { origin ->
            fun range(first: Int, end: Int) {
                origin.enqueue(MockResponse().setResponseCode(206)
                    .addHeader("Content-Range", "bytes $first-$end/${bytes.size}")
                    .setBody(Buffer().write(bytes, first, end-first+1)))
            }
            range(0,262143)
            range(262144,320000)
            val source = RemoteVideo(client, StreamInfo(origin.url("/video").toString(),null,"480p")).prepare()
            CastRelay(loopback, loopback, CastMedia.Online(source)).use { relay ->
                request(relay.url, "bytes=262000-320000").use {
                    assertArrayEquals(bytes.copyOfRange(262000,320001), it.body!!.bytes())
                }
            }
            assertEquals(2,origin.requestCount)
            assertEquals("bytes=0-262143",origin.takeRequest().getHeader("Range"))
            assertEquals("bytes=262144-320000",origin.takeRequest().getHeader("Range"))
        }
    }
}
