package com.hongguo.watch.cast

import com.hongguo.watch.cast.DlnaProtocol.field
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.URI
import java.util.concurrent.TimeUnit
import javax.net.SocketFactory
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DlnaSessionTest {
    @get:Rule val folder = TemporaryFolder()
    private val address = InetAddress.getByName("127.0.0.1") as Inet4Address
    private val type = "urn:schemas-upnp-org:service:AVTransport:1"
    private val client = OkHttpClient.Builder().callTimeout(3, TimeUnit.SECONDS).build()
    private val source = ByteArray(5000) { (it % 213).toByte() }
    private fun video() = CastMedia.Local(folder.newFile().apply { writeBytes(source) })

    private inner class Tv : Dispatcher() {
        @Volatile var uri = ""
        @Volatile var state = "STOPPED"
        @Volatile var time = "00:00:00"
        @Volatile var fetched = false
        @Volatile var accept = true
        @Volatile var ignoreStop = false
        @Volatile var ignoreSeekOnce = false
        @Volatile var refuseNextUri = false
        @Volatile var loseOwnershipOnNextSeek = false
        @Volatile var stopCalls = 0
        @Volatile var uriWrites = 0
        override fun dispatch(request: RecordedRequest): MockResponse {
            if (request.path == "/desc") {
                return MockResponse().setChunkedBody(
                    """<root><device><deviceType>urn:schemas-upnp-org:device:MediaRenderer:1</deviceType>
                        <friendlyName>TV</friendlyName><serviceList><service><serviceType>$type</serviceType>
                        <controlURL>/av</controlURL></service></serviceList></device></root>""", 24)
            }
            if (request.path != "/av") return MockResponse().setResponseCode(404)
            val action = request.getHeader("SOAPACTION")!!.removeSurrounding("\"").substringAfter('#')
            val doc = DlnaProtocol.xml(request.body.readUtf8()).documentElement
            var extra = ""
            when (action) {
                "SetAVTransportURI" -> {
                    uriWrites++
                    if (refuseNextUri) {
                        refuseNextUri = false
                        return MockResponse().setResponseCode(500).setBody("<Fault><errorCode>701</errorCode></Fault>")
                    }
                    uri = doc.field("CurrentURI")
                    time = "00:00:00"
                }
                "Play" -> {
                    state = "PLAYING"
                    if (accept) client.newCall(Request.Builder().url(uri).build()).execute().use {
                        fetched = it.body!!.bytes().contentEquals(source)
                    }
                }
                "Pause" -> state = "PAUSED_PLAYBACK"
                "Stop" -> {
                    stopCalls++
                    if (!ignoreStop) state = "STOPPED"
                }
                "Seek" -> {
                    if (loseOwnershipOnNextSeek) {
                        loseOwnershipOnNextSeek = false
                        uri = "http://other.example/remote"
                    } else if (ignoreSeekOnce) ignoreSeekOnce = false
                    else time = doc.field("Target")
                }
                "GetPositionInfo" -> extra = "<RelTime>$time</RelTime><TrackDuration>00:02:00</TrackDuration><TrackURI>$uri</TrackURI>"
                "GetTransportInfo" -> extra = "<CurrentTransportState>$state</CurrentTransportState>"
            }
            return MockResponse().setChunkedBody(
                """<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/"><s:Body><u:${action}Response xmlns:u="$type">$extra</u:${action}Response></s:Body></s:Envelope>""", 31)
        }
    }

    private suspend fun testReceiver(run: suspend (Tv, DlnaSession) -> Unit) {
        MockWebServer().use { server ->
            val tv = Tv()
            server.dispatcher = tv
            server.start(address, 0)
            val transport = DlnaTransport(SocketFactory.getDefault())
            val receiver = requireNotNull(transport.describe(URI("http://127.0.0.1:${server.port}/desc"), address))
            DlnaSession(address, receiver, transport).use { session -> run(tv, session) }
        }
    }

    @Test fun transferPauseSeekSwitchReturnAndStop() = runBlocking {
        testReceiver { tv, session ->
            session.start(video(), "第一集", 12_500)
            assertTrue(tv.fetched)
            assertEquals(TvPosition("PLAYING", 12_000, 120_000), session.position())
            session.pause()
            assertEquals("PAUSED_PLAYBACK", session.position().state)
            session.seek(47_000L)
            assertEquals("00:00:47", tv.time)
            session.play()
            val first = tv.uri
            session.start(video(), "第二集", 0)
            assertTrue(first != tv.uri)
            assertEquals(0L, session.position().positionMs)
            assertThrows(IOException::class.java) { client.newCall(Request.Builder().url(first).build()).execute().close() }
            session.close()
            assertThrows(IOException::class.java) { client.newCall(Request.Builder().url(tv.uri).build()).execute().close() }
            tv.time = "00:00:38"
            assertEquals(TvStopResult(true, 38_000L), session.stopIfOurs())
            assertEquals("STOPPED", tv.state)
        }
    }

    @Test fun stopAcknowledgementWithoutPlaybackStoppingIsNotASafeHandoff() = runBlocking {
        testReceiver { tv, session ->
            assertTrue(session.stopIfOurs().stopped)
            session.start(video(), "第一集", 5000)
            tv.ignoreStop = true
            session.close()
            assertEquals(TvStopResult(false, 5000L), session.stopIfOurs())
            assertEquals(1, tv.stopCalls)
            assertEquals("PLAYING", tv.state)
        }
    }

    @Test fun unknownTrackDoesNotGetStoppedOrReportedAsSilent() = runBlocking {
        testReceiver { tv, session ->
            session.start(video(), "第一集", 0)
            tv.uri = "NOT_IMPLEMENTED"
            assertFalse(session.stopIfOurs().stopped)
            assertEquals(0, tv.stopCalls)
        }
    }

    @Test fun onlyTheActualEndOfAPlayingEpisodeCanAutoAdvance() {
        val stopped = TvPosition("STOPPED", 0L, null)
        val end = CastEndTracker()
        assertEquals(CastEndObservation.ACTIVE, end.observe(TvPosition("PLAYING", 118_000L, 120_000L),
            true, 120_000L, now = 1_000L, settling = false))
        assertEquals(CastEndObservation.VERIFY_STOP, end.observe(stopped, true, 120_000L, now = 3_000L, settling = false))
        assertEquals(CastEndObservation.EPISODE_FINISHED, end.observe(stopped, true, 120_000L, now = 3_400L, settling = false))
    }

    @Test fun variantChangeUsesTvPlayheadAndPreservesPausedState() = runBlocking {
        testReceiver { tv, session ->
            session.start(video(), "第 1 集 · 360p", 0)
            val old = tv.uri
            tv.time = "00:00:38"
            session.pause()
            val changed = session.replaceVariant(video(), "第 1 集 · 720p")
            assertTrue(changed.applied)
            assertEquals(TvPosition("PAUSED_PLAYBACK", 38_000L, 120_000L), changed.position)
            assertTrue(tv.uri != old)
            assertEquals(2, tv.uriWrites)
            assertEquals(0, tv.stopCalls)
            assertThrows(IOException::class.java) { client.newCall(Request.Builder().url(old).build()).execute().close() }
        }
    }

    @Test fun unconfirmedNewPositionRestoresOriginalRelayAndPlayingState() = runBlocking {
        testReceiver { tv, session ->
            session.start(video(), "第 1 集 · 360p", 0)
            val old = tv.uri
            tv.time = "00:01:02"
            tv.ignoreSeekOnce = true
            val changed = session.replaceVariant(video(), "第 1 集 · 720p")
            assertFalse(changed.applied)
            assertTrue(changed.restored)
            assertEquals(TvPosition("PLAYING", 62_000L, 120_000L), changed.position)
            assertEquals(old, tv.uri)
            assertEquals(3, tv.uriWrites)
            assertEquals(0, tv.stopCalls)
            client.newCall(Request.Builder().url(old).build()).execute().use { assertTrue(it.body!!.bytes().contentEquals(source)) }
        }
    }

    @Test fun rejectionBeforeTvSwitchesDoesNotRestartOldVideo() = runBlocking {
        testReceiver { tv, session ->
            session.start(video(), "第 1 集 · 360p", 0)
            val old = tv.uri
            tv.time = "00:00:19"
            tv.refuseNextUri = true
            val changed = session.replaceVariant(video(), "第 1 集 · 720p")
            assertFalse(changed.applied)
            assertFalse(changed.restored)
            assertEquals(TvPosition("PLAYING", 19_000L, 120_000L), changed.position)
            assertEquals(old, tv.uri)
            assertEquals(2, tv.uriWrites)
            assertEquals(0, tv.stopCalls)
        }
    }

    @Test fun variantChangeDoesNotOverrideAnotherSenderDuringRollback() = runBlocking {
        testReceiver { tv, session ->
            session.start(video(), "第 1 集 · 360p", 0)
            tv.time = "00:00:19"
            tv.loseOwnershipOnNextSeek = true
            assertTrue(runCatching { session.replaceVariant(video(), "第 1 集 · 720p") }
                .exceptionOrNull() is TvSourceChanged)
            assertEquals("http://other.example/remote", tv.uri)
            assertEquals(2, tv.uriWrites)
            assertEquals(0, tv.stopCalls)
        }
    }

    @Test fun switchingInputDoesNotStopAnotherSendersVideo() = runBlocking {
        testReceiver { tv, session ->
            session.start(video(), "第三集", 0)
            tv.uri = "http://other.example/unrelated"
            assertTrue(runCatching { session.stopIfOurs() }.exceptionOrNull() is TvSourceChanged)
            assertEquals("PLAYING", tv.state)
        }
    }

    @Test fun acceptedCommandsWithoutAnyMediaReadDoNotReportSuccess() = runBlocking {
        testReceiver { tv, session ->
            tv.accept = false
            val attempt = runCatching { withTimeout(1300) { session.start(video(), "测试", 0) } }
            assertTrue(attempt.isFailure)
            assertTrue(tv.uri.isNotEmpty())
            assertFalse(tv.fetched)
            assertThrows(IOException::class.java) { client.newCall(Request.Builder().url(tv.uri).build()).execute().close() }
        }
    }
}
