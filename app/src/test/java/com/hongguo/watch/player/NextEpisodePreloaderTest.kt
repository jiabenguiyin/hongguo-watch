package com.hongguo.watch.player

import com.hongguo.watch.data.StreamSelection
import com.hongguo.watch.data.model.StreamInfo
import com.hongguo.watch.player.NextEpisodePreloader.Target
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class NextEpisodePreloaderTest {
    private val target = Target("series", "e2", 480, false)
    private val stream = StreamInfo("https://media.example/test.mp4", "480p",
        referer = "https://example.org/", userAgent = "PlayerTest", codec = "h264")
    private val selected = StreamSelection(stream, emptyList(), "quality-key", listOf(480, 720))
    private val media = ByteArray(900 * 1024) { it.toByte() }.apply {
        "ftyp".toByteArray().copyInto(this, 4)
    }
    private val requests = AtomicInteger()
    private val client = OkHttpClient.Builder().addInterceptor { chain ->
        val req = chain.request()
        val (start, last) = req.header("Range")!!.removePrefix("bytes=").split('-').map { it.toInt() }
        val end = minOf(last, media.lastIndex)
        requests.incrementAndGet()
        Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(206).message("partial")
            .header("Content-Range", "bytes $start-$end/${media.size}")
            .body(media.copyOfRange(start, end + 1).toResponseBody()).build()
    }.build()

    private suspend fun NextEpisodePreloader.waitUntilIdle() = withTimeout(3_000L) {
        while (isLoading) delay(5)
    }

    @Test fun stutterDoesNotDiscardPreloadedAvcOrLowerResolutionVideo() = runBlocking {
        val loader = NextEpisodePreloader(this, client) { 0L }
        for (candidate in listOf(stream, stream.copy(quality = "360p", codec = "bytevc1"))) {
            loader.start(target, true, { true }) { selected.copy(stream = candidate) }
            loader.waitUntilIdle()
            loader.invalidateSlowHevc(480)
            requireNotNull(loader.take(target)).use { assertEquals(candidate, it.selection.stream) }
        }
        loader.start(target, true, { true }) { selected.copy(stream = stream.copy(codec = "bytevc1")) }
        loader.waitUntilIdle()
        loader.invalidateSlowHevc(480)
        assertNull(loader.take(target))
    }

    @Test fun wifiPrefetchIsConsumedOnceAndIjkReadsAcrossTheBoundary() = runBlocking {
        val loader = NextEpisodePreloader(this, client) { 0L }
        repeat(3) { loader.start(target, true, { true }) { selected } }
        loader.waitUntilIdle()
        assertTrue(loader.retainFor("series", "e2"))
        val result = requireNotNull(loader.take(target))
        assertEquals(selected, result.selection)
        assertNull(loader.take(target))
        val video = requireNotNull(result.takeVideo(stream))
        result.close()
        assertNull(result.takeVideo(stream))
        val boundary = NextEpisodePolicy.WIFI_BYTES
        assertEquals(512 * 1024, video.cachedBytes(0))
        val source = IjkRemoteDataSource(video)
        val data = ByteArray(16)
        assertEquals(8, source.readAt(boundary - 8L, data, 0, 16))
        assertEquals(1, requests.get())
        assertEquals(8, source.readAt(boundary.toLong(), data, 8, 8))
        assertArrayEquals(media.copyOfRange(boundary - 8, boundary + 8), data)
        assertEquals(2, requests.get())
        source.close()
        video.close()
    }

    @Test fun cellularUsesOneSmallRangeAndOriginalHeaders() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(206)
                .addHeader("Content-Range", "bytes 0-262143/${media.size}")
                .setBody(Buffer().write(media, 0, 262144)))
            val loader = NextEpisodePreloader(this, OkHttpClient()) { 0L }
            val actual = stream.copy(url = server.url("/episode.mp4").toString())
            loader.start(target, false, { true }) { selected.copy(stream = actual) }
            loader.waitUntilIdle()
            val req = requireNotNull(server.takeRequest(1, TimeUnit.SECONDS))
            assertEquals("bytes=0-262143", req.getHeader("Range"))
            assertEquals("PlayerTest", req.getHeader("User-Agent"))
            assertEquals("https://example.org/", req.getHeader("Referer"))
            val result = requireNotNull(loader.take(target))
            requireNotNull(result.takeVideo(actual)).use {
                assertEquals(256 * 1024, it.cachedBytes(0))
                assertArrayEquals(media.copyOfRange(0, 4096), it.read(0, 4096))
            }
            assertEquals(1, server.requestCount)
        }
    }

    @Test fun mismatchedEpisodeSeriesQualityDecoderMirrorOrKeyCannotReuseBytes() = runBlocking {
        var now = 0L
        val loader = NextEpisodePreloader(this, client) { now }
        for (other in listOf(target.copy(series = "other"), target.copy(episode = "e3"),
            target.copy(cap = 360), target.copy(avcOnly = true))) {
            loader.start(target, false, { true }) { selected }
            loader.waitUntilIdle()
            assertNull(loader.take(other))
            assertFalse(loader.hasAttempt)
        }
        loader.start(target, false, { true }) { selected }
        loader.waitUntilIdle()
        requireNotNull(loader.take(target)).use { result ->
            assertNull(result.takeVideo(stream.copy(url = "https://other.example/next")))
            assertNull(result.takeVideo(stream.copy(decryptionKey = byteArrayOf(1))))
            assertNull(result.takeVideo(stream.copy(codec = "hevc")))
        }
        loader.start(target, true, { true }) { selected }
        loader.waitUntilIdle()
        now += 181_000
        assertNull(loader.take(target))
    }

    @Test fun noPreviewsOverCapOrUnknownQualityAndNoRetryStorm() = runBlocking {
        val loader = NextEpisodePreloader(this, client) { 0L }
        for (bad in listOf(stream.copy(isPreview = true), stream.copy(quality = "1080p"),
            stream.copy(quality = "auto"), stream.copy(codec = "hevc"))) {
            val avc = target.copy(avcOnly = true)
            loader.start(avc, true, { true }) { selected.copy(stream = bad) }
            loader.waitUntilIdle()
            assertNull(loader.take(avc))
        }
        var tries = 0
        repeat(3) {
            loader.start(target, false, { true }) {
                tries++
                throw IOException("unavailable")
            }
            loader.waitUntilIdle()
        }
        assertEquals(1, tries)
        assertNull(loader.take(target))
        assertEquals(0, requests.get())
    }

    @Test fun revokedConsentOrChangedEpisodeDropsLateResults() = runBlocking {
        val loader = NextEpisodePreloader(this, client) { 0L }
        loader.start(target, true, { false }) { selected }
        loader.waitUntilIdle()
        assertNull(loader.take(target))
        val slow = CompletableDeferred<StreamSelection>()
        loader.start(target, true, { true }) { slow.await() }
        yield()
        assertFalse(loader.retainFor("series", "e4"))
        slow.complete(selected)
        yield()
        assertNull(loader.take(target))
        assertEquals(0, requests.get())
    }

    @Test fun switchingDuringPrefixReadTakesUrlImmediatelyAndCancelsBody() = runBlocking {
        val pending = CountDownLatch(1)
        val cancelled = CountDownLatch(1)
        val slow = OkHttpClient.Builder().addInterceptor { chain ->
            pending.countDown()
            val deadline = System.nanoTime() + 3_000_000_000L
            while (!chain.call().isCanceled() && System.nanoTime() < deadline) Thread.sleep(5)
            if (chain.call().isCanceled()) cancelled.countDown()
            throw IOException("stopped")
        }.build()
        val loader = NextEpisodePreloader(this, slow) { 0L }
        loader.start(target, true, { true }) { selected }
        yield()
        assertTrue(pending.await(2, TimeUnit.SECONDS))
        val result = requireNotNull(loader.take(target))
        assertEquals(selected, result.selection)
        assertNull(result.takeVideo(stream))
        assertTrue(cancelled.await(1, TimeUnit.SECONDS))
    }

    @Test fun cancelledPrefetchDoesNotRepeatedlyTryAgainWhenCurrentVideoBuffers() = runBlocking {
        val loader = NextEpisodePreloader(this, client) { 0L }
        val pending = CompletableDeferred<StreamSelection>()
        var calls = 0
        loader.start(target, true, { true }) {
            calls++
            pending.await()
        }
        yield()
        loader.stopLoading()
        pending.complete(selected)
        repeat(4) {
            loader.start(target, true, { true }) {
                calls++
                selected
            }
            yield()
        }
        assertEquals(1, calls)
        assertEquals(0, requests.get())
        assertNull(loader.take(target))
    }

    @Test fun ignoredRangeUsesOnlyPlainStreamAndHttpRejectionIsDropped() = runBlocking {
        for (status in listOf(200, 403, 416, 503)) {
            val http = OkHttpClient.Builder().addInterceptor { chain ->
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                    .code(status).message("no range").body(byteArrayOf().toResponseBody()).build()
            }.build()
            val loader = NextEpisodePreloader(this, http) { 0L }
            loader.start(target, false, { true }) { selected }
            loader.waitUntilIdle()
            val result = loader.take(target)
            if (status == 200) {
                assertEquals(selected, result?.selection)
                assertNull(result?.takeVideo(stream))
            } else assertNull(result)
        }
    }

    @Test fun nonVideoIsNotHandedToThePlayer() = runBlocking {
        val loader = NextEpisodePreloader(this, client) { 0L }
        "html".toByteArray().copyInto(media, 4)
        loader.start(target, false, { true }) { selected }
        loader.waitUntilIdle()
        assertNull(loader.take(target))
        assertEquals(1, requests.get())
    }

    @Test fun largeIndexIsOnlyCompletedAtPlaybackAndNeverRefetchesThePrefix() = runBlocking {
        java.nio.ByteBuffer.wrap(media).apply {
            putInt(8)
            put("ftyp".toByteArray())
            putInt(400_000)
            put("moov".toByteArray())
        }
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(206)
                .addHeader("Content-Range", "bytes 0-262143/${media.size}")
                .setBody(Buffer().write(media, 0, 262144)))
            server.enqueue(MockResponse().setResponseCode(503))
            val loader = NextEpisodePreloader(this, OkHttpClient()) { 0L }
            val actual = stream.copy(url = server.url("/long.mp4").toString(), decryptionKey = ByteArray(16))
            loader.start(target, false, { true }) { selected.copy(stream = actual) }
            loader.waitUntilIdle()
            assertEquals(1, server.requestCount)
            assertEquals("bytes=0-262143", server.takeRequest().getHeader("Range"))
            val result = requireNotNull(loader.take(target))
            requireNotNull(result.takeVideo(actual)).use { video ->
                assertEquals(262144, video.cachedBytes(0))
                assertThrows(IOException::class.java) { video.prepare() }
            }
            assertEquals(2, server.requestCount)
            assertEquals("bytes=262144-400007", server.takeRequest().getHeader("Range"))
        }
    }

    @Test fun clearingThePageDropsTheSlotAndClosingAnUnusedResultClosesItsVideo() = runBlocking {
        val loader = NextEpisodePreloader(this, client) { 0L }
        loader.start(target, false, { true }) { selected }
        loader.waitUntilIdle()
        assertTrue(loader.retainFor(target.series, target.episode))
        loader.clear()
        assertFalse(loader.hasAttempt)
        assertNull(loader.take(target))
        loader.start(target, false, { true }) { selected }
        loader.waitUntilIdle()
        val prepared = requireNotNull(loader.take(target))
        val remote = requireNotNull(prepared.takeVideo(stream))
        NextEpisodePreloader.Prepared(selected, remote).close()
        assertThrows(IOException::class.java) { remote.read(0L, 1) }
        Unit
    }
}
