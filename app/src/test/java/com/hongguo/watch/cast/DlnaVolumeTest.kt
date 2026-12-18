package com.hongguo.watch.cast

import com.hongguo.watch.cast.DlnaProtocol.field
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.URI
import javax.net.SocketFactory
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DlnaVolumeTest {
    private val ip = InetAddress.getByName("127.0.0.1") as Inet4Address
    private val transportType = "urn:schemas-upnp-org:service:AVTransport:1"
    private val renderingType = "urn:schemas-upnp-org:service:RenderingControl:2"
    private val transport = DlnaTransport(SocketFactory.getDefault())

    private fun service(type: String, control: String, scpd: String = "") =
        """<service><serviceType>$type</serviceType><controlURL>$control</controlURL>
        <SCPDURL>$scpd</SCPDURL></service>"""

    private fun renderer(services: String, nested: String = "") =
        """<device><deviceType>urn:schemas-upnp-org:device:MediaRenderer:2</deviceType>
        <friendlyName>Fixture TV</friendlyName><serviceList>$services</serviceList>$nested</device>"""

    private val av = service(transportType, "/av")
    private val audio = service(renderingType, "/rc", "/render.xml")

    @Test fun onlyPairsRenderingControlFromSameDeviceAndPeer() {
        val uri = URI("http://127.0.0.1:8000/desc")
        fun parse(body: String) = requireNotNull(DlnaProtocol.renderer(uri, ip, "<root>$body</root>"))
        val local = parse(renderer(av + audio))
        assertEquals(DlnaService(renderingType, uri.resolve("/rc"), uri.resolve("/render.xml")), local.rendering)
        assertNull(parse(renderer(av, "<deviceList>${renderer(audio)}</deviceList>")).rendering)
        assertNull(parse(renderer(av + service(renderingType, "http://127.0.0.2/rc"))).rendering)
        val unsafeDescriptor = parse(renderer(av + service(renderingType, "/rc", "//127.0.0.2/render.xml")))
        assertNull(requireNotNull(unsafeDescriptor.rendering).scpd)
        assertEquals(uri.resolve("/av"), unsafeDescriptor.control)
        assertNull(parse(renderer(av + service(renderingType, "/bad path"))).rendering)
    }

    private inner class Tv : Dispatcher() {
        @Volatile var volume = 10
        @Volatile var readOnlyScpd = false
        @Volatile var missingScpd = false
        @Volatile var setFault = false
        @Volatile var muteFault = false
        @Volatile var invalidLevel = false
        @Volatile var declaredMin = "0"
        @Volatile var declaredMax = "20"
        @Volatile var declaredStep = "1"
        @Volatile var ignoreWrites = false
        @Volatile var readsBeforeApply = 0
        @Volatile var requested: Int? = null
        @Volatile var lastMute: Boolean? = null
        val targets = mutableListOf<Int>()
        var muteCalls: Int = 0
            private set
        private var waitingReads = 0
        var changes: Int = 0
            private set

        override fun dispatch(request: RecordedRequest): MockResponse {
            val path = request.path
            if (path == "/desc") return MockResponse().setBody("<root>${renderer(av + audio)}</root>")
            if (path == "/render.xml") {
                if (missingScpd) return MockResponse().setResponseCode(404)
                val set = if (readOnlyScpd) "" else "<action><name>SetVolume</name></action>"
                return MockResponse().setBody("""<scpd><actionList><action><name>GetVolume</name></action>$set</actionList>
                    <serviceStateTable><stateVariable><name>Volume</name><dataType>ui2</dataType>
                    <allowedValueRange><minimum>$declaredMin</minimum><maximum>$declaredMax</maximum><step>$declaredStep</step></allowedValueRange>
                    </stateVariable></serviceStateTable></scpd>""")
            }
            val action = request.getHeader("SOAPACTION")?.removeSurrounding("\"") ?: return MockResponse().setResponseCode(400)
            val (type, name) = action.split('#', limit = 2)
            val body = DlnaProtocol.xml(request.body.readUtf8()).documentElement
            if (body.field("InstanceID") != "0") return MockResponse().setResponseCode(400)
            val data = when {
                path == "/av" && type == transportType && name == "GetTransportInfo" ->
                    "<CurrentTransportState>PLAYING</CurrentTransportState>"
                path != "/rc" || type != renderingType || body.field("Channel") != "Master" ->
                    return MockResponse().setResponseCode(400)
                name == "GetVolume" -> {
                    if (!ignoreWrites && requested != null && waitingReads-- <= 0) {
                        volume = checkNotNull(requested)
                        requested = null
                    }
                    "<CurrentVolume>${if (invalidLevel) -1 else volume}</CurrentVolume>"
                }
                name == "SetVolume" -> {
                    if (setFault) return MockResponse().setResponseCode(500)
                        .setBody("<Fault><detail><UPnPError><errorCode>401</errorCode></UPnPError></detail></Fault>")
                    val target = body.field("DesiredVolume").toInt()
                    requested = target
                    targets.add(target)
                    waitingReads = readsBeforeApply
                    changes++
                    ""
                }
                name == "SetMute" -> {
                    if (muteFault) return MockResponse().setResponseCode(500)
                        .setBody("<Fault><detail><UPnPError><errorCode>501</errorCode></UPnPError></detail></Fault>")
                    val desired = body.field("DesiredMute")
                    if (desired != "0" && desired != "1") return MockResponse().setResponseCode(400)
                    lastMute = desired == "1"
                    muteCalls++
                    ""
                }
                else -> return MockResponse().setResponseCode(404)
            }
            return MockResponse().setChunkedBody(
                """<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/"><s:Body><u:${name}Response xmlns:u="$type">$data</u:${name}Response></s:Body></s:Envelope>""", 24,
            )
        }
    }

    private suspend fun testTv(test: suspend (Tv, Renderer, DlnaVolume) -> Unit) {
        MockWebServer().use { server ->
            val tv = Tv()
            server.dispatcher = tv
            server.start(ip, 0)
            val device = requireNotNull(transport.describe(URI("http://127.0.0.1:${server.port}/desc"), ip))
            test(tv, device, DlnaVolume(device, transport))
        }
    }

    @Test fun rangePercentTruncatesLikeBilibili() {
        val range = TvVolume(13, 25, 1, 1)
        assertEquals(15, range.next(1))
        assertEquals(11, range.next(-1))
    }

    @Test fun adjustsByTenPercentAndKeepsOptimisticCacheWhenReadbackIsStale() = runBlocking {
        testTv { tv, _, volume ->
            tv.volume = 13
            tv.declaredMax = "100"
            tv.ignoreWrites = true
            assertEquals(TvVolume(13, 100), volume.read())
            assertEquals(TvVolumeChange(TvVolume(23, 100), VolumeChangeOutcome.CHANGED), volume.adjust(1))
            assertEquals(listOf(23), tv.targets)
            assertEquals(1, tv.muteCalls)
            assertEquals(false, tv.lastMute)
            // 读回仍是 13；下一按必须从 23 继续，而不是每次重新从 13 算出 23。
            assertEquals(TvVolumeChange(TvVolume(33, 100), VolumeChangeOutcome.CHANGED), volume.adjust(1))
            assertEquals(TvVolumeChange(TvVolume(23, 100), VolumeChangeOutcome.CHANGED), volume.adjust(-1))
            assertEquals(listOf(23, 33, 23), tv.targets)
            assertEquals(13, tv.volume)
            // 显式重新读回时，以设备报告值重新作为缓存起点。
            assertEquals(13, volume.read().level)
            assertEquals(TvVolumeChange(TvVolume(23, 100), VolumeChangeOutcome.CHANGED), volume.adjust(1))
        }
    }

    @Test fun staleObservationDoesNotResetRapidWritesAndAcceptedExternalValueDoes() = runBlocking {
        testTv { tv, _, volume ->
            tv.volume = 13
            tv.declaredMax = "100"
            tv.ignoreWrites = true
            val fence = CastVolumeReadFence()
            fence.setVisible(true)
            assertEquals(13, volume.read().level)
            fence.writeStarted()
            assertEquals(23, volume.adjust(1).volume.level)
            fence.writeAccepted(23, 500)
            val stale = volume.observe()
            assertEquals(13, stale.level)
            assertFalse(fence.accepts(fence.generation, stale.level, 700))
            assertEquals(33, volume.adjust(1).volume.level)
            fence.writeStarted()
            fence.writeAccepted(33, 800)
            tv.volume = 47
            val external = volume.observe()
            assertEquals(47, external.level)
            assertTrue(fence.accepts(fence.generation, external.level, 2_601))
            volume.acceptObserved(external)
            assertEquals(57, volume.adjust(1).volume.level)
            assertEquals(listOf(23, 33, 57), tv.targets)
            assertEquals(3, tv.muteCalls)
            assertEquals(false, tv.lastMute)
        }
    }

    @Test fun clampsAtRangeEndsAndReportsAtLimit() = runBlocking {
        testTv { tv, _, volume ->
            tv.volume = 18
            tv.declaredMax = "20"
            tv.ignoreWrites = true
            assertEquals(TvVolume(18, 20), volume.read())
            assertEquals(TvVolumeChange(TvVolume(20, 20), VolumeChangeOutcome.CHANGED), volume.adjust(1))
            assertEquals(VolumeChangeOutcome.AT_LIMIT, volume.adjust(1).outcome)
            assertEquals(TvVolume(18, 20), volume.adjust(-1).volume)
            assertEquals(listOf(20, 18), tv.targets)
        }
    }

    @Test fun zeroTargetSendsMuteAndNextPressUnmutes() = runBlocking {
        testTv { tv, _, volume ->
            tv.volume = 5
            tv.declaredMax = "100"
            tv.ignoreWrites = true
            assertEquals(TvVolume(5, 100), volume.read())
            assertEquals(TvVolumeChange(TvVolume(0, 100), VolumeChangeOutcome.CHANGED), volume.adjust(-1))
            assertEquals(true, tv.lastMute)
            assertEquals(TvVolumeChange(TvVolume(10, 100), VolumeChangeOutcome.CHANGED), volume.adjust(1))
            assertEquals(false, tv.lastMute)
            assertEquals(2, tv.muteCalls)
            assertEquals(listOf(0, 10), tv.targets)
        }
    }

    @Test fun ignoresDeclaredStepAndUsesRangePercent() = runBlocking {
        testTv { tv, _, volume ->
            tv.volume = 13
            tv.declaredStep = "4"
            tv.declaredMax = "100"
            tv.ignoreWrites = true
            assertEquals(TvVolume(13, 100, 0, 4), volume.read())
            assertEquals(TvVolumeChange(TvVolume(23, 100, 0, 4), VolumeChangeOutcome.CHANGED), volume.adjust(1))
            assertEquals(listOf(23), tv.targets)
        }
    }

    @Test fun missingScpdFallsBackToZeroToHundred() = runBlocking {
        testTv { tv, _, volume ->
            tv.missingScpd = true
            tv.volume = 13
            tv.ignoreWrites = true
            assertEquals(TvVolume(13, 100), volume.read())
            assertEquals(TvVolumeChange(TvVolume(23, 100), VolumeChangeOutcome.CHANGED), volume.adjust(1))
            assertEquals(listOf(23), tv.targets)
        }
    }

    @Test fun muteFailureDoesNotFailVolumeWrite() = runBlocking {
        testTv { tv, _, volume ->
            tv.volume = 13
            tv.declaredMax = "100"
            tv.ignoreWrites = true
            tv.muteFault = true
            assertEquals(TvVolumeChange(TvVolume(23, 100), VolumeChangeOutcome.CHANGED), volume.adjust(1))
            assertEquals(1, tv.changes)
        }
    }

    @Test fun readOnlyOrUnimplementedDoesNotStopPlayback() = runBlocking {
        testTv { tv, device, volume ->
            tv.readOnlyScpd = true
            assertTrue(runCatching { volume.read() }.exceptionOrNull() is TvVolumeUnsupported)
            tv.readOnlyScpd = false
            val control = DlnaVolume(device, transport)
            assertEquals(10, control.read().level)
            tv.setFault = true
            assertTrue(runCatching { control.adjust(1) }.exceptionOrNull() is TvVolumeUnsupported)
            assertEquals("PLAYING", transport.call(device, "GetTransportInfo").field("CurrentTransportState"))
            assertEquals(0, tv.changes)
        }
    }

    @Test fun invalidAdvertisedRangeAndOutOfRangeReadingsDoNotGenerateWrites() = runBlocking {
        testTv { tv, device, volume ->
            tv.declaredStep = "0"
            assertFalse(volume.read().adjustable)
            assertEquals(VolumeChangeOutcome.AT_LIMIT, volume.adjust(1).outcome)
            tv.declaredStep = "1"
            tv.declaredMax = "6"
            val limited = DlnaVolume(device, transport)
            assertFalse(limited.read().adjustable)
            assertEquals(VolumeChangeOutcome.AT_LIMIT, limited.adjust(-1).outcome)
            assertEquals(0, tv.changes)
        }
    }

    @Test fun malformedLevelCannotCauseAnAbsoluteSet() = runBlocking {
        testTv { tv, _, volume ->
            tv.invalidLevel = true
            assertTrue(runCatching { volume.adjust(1) }.exceptionOrNull() is IOException)
            assertEquals(0, tv.changes)
        }
    }
}
