package com.hongguo.watch.cast

import com.hongguo.watch.cast.DlnaProtocol.field
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.URI
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class DlnaProtocolTest {
    private fun ip(value: String) = InetAddress.getByName(value) as Inet4Address
    private val tv = ip("192.168.5.12")
    private val description = URI("http://192.168.5.12:1400/desc/device.xml")
    private val type = "urn:schemas-upnp-org:service:AVTransport:1"
    private fun response(uri: String) = "HTTP/1.1 200 OK\r\nST: $type\r\nlOcAtIoN: $uri\r\n\r\n"
    private fun device(path: String, base: String = "") =
        """<root xmlns="urn:schemas-upnp-org:device-1-0">$base<device>
        <deviceType>urn:schemas-upnp-org:device:MediaRenderer:2</deviceType>
        <friendlyName>客厅 &amp; TV</friendlyName>
        <serviceList><service><serviceType>$type</serviceType><controlURL>$path</controlURL>
        </service></serviceList></device></root>"""

    @Test fun searchStaysOnSelectedLan() {
        val watch = ip("192.168.5.9")
        assertTrue(DlnaProtocol.sameLan(watch, tv, 24))
        listOf("192.168.5.0","192.168.5.9","192.168.5.255","192.168.6.12","127.0.0.1","239.255.255.250").forEach {
            assertFalse(DlnaProtocol.sameLan(watch, ip(it), 24))
        }
        assertFalse(DlnaProtocol.sameLan(watch, tv, 0))
        for (target in DlnaProtocol.searches) {
            val packet = DlnaProtocol.search(target).toString(Charsets.US_ASCII)
            assertTrue(packet.startsWith("M-SEARCH * HTTP/1.1\r\n"))
            assertTrue(packet.endsWith("ST: $target\r\n\r\n"))
        }
    }

    @Test fun addressesMustMatchDiscoveryPeerThroughout() {
        assertEquals(description, DlnaProtocol.location(response(description.toString()), tv))
        assertNull(DlnaProtocol.location(response(description.toString()).replace(type, "upnp:rootdevice"), tv))
        listOf("http://example.org/", "http://192.168.5.13/", "http://user@192.168.5.12/",
            "file:///path", "http://127.0.0.1/", "http://192.168.5.12:90000/").forEach {
            assertNull(DlnaProtocol.location(response(it), tv))
            assertNull(DlnaProtocol.renderer(description, tv, device(it)))
        }
        assertNull(DlnaProtocol.renderer(description, tv, device("/av", "<URLBase>http://192.168.5.11</URLBase>")))
        assertNull(DlnaProtocol.renderer(description, tv, device("//192.168.5.11/av")))
        assertNull(DlnaProtocol.renderer(description, tv, device("/av").replace("MediaRenderer", "MediaServer")))
    }

    @Test fun acceptsRelativeServiceAndDifferentPortOnSameTv() {
        val renderer = requireNotNull(DlnaProtocol.renderer(description, tv, device("av")))
        assertEquals("客厅 & TV", renderer.name)
        assertEquals(URI("http://192.168.5.12:1400/desc/av"), renderer.control)
        val absolute = DlnaProtocol.renderer(description, tv, device("/action", "<URLBase>http://192.168.5.12:8123/</URLBase>"))
        assertEquals(URI("http://192.168.5.12:8123/action"), absolute?.control)
    }

    @Test fun metadataEscapesTitleAndOnlyContainsRelayUri() {
        val url = "http://192.168.5.9:36451/sample.mp4"
        val title = "A&B <标签> “测试”"
        val didl = DlnaProtocol.metadata(url, title, 123L)
        val soap = DlnaProtocol.envelope(type, "SetAVTransportURI", mapOf("CurrentURI" to url, "CurrentURIMetaData" to didl))
        val request = DlnaProtocol.xml(soap).documentElement
        assertEquals(url, request.field("CurrentURI"))
        val metadata = DlnaProtocol.xml(request.field("CurrentURIMetaData")).documentElement
        assertEquals(title, metadata.field("title"))
        assertEquals(url, metadata.field("res"))
        assertThrows(IOException::class.java) { DlnaProtocol.xml("<!DOCTYPE root><root/>") }
        assertThrows(IOException::class.java) { DlnaProtocol.xml("a".repeat(128 * 1024 + 1)) }
    }

    @Test fun timesHandleHourBoundariesAndMissingValues() {
        assertEquals("01:00:01", DlnaProtocol.time(3_601_999L))
        assertEquals("00:00:00", DlnaProtocol.time(-1L))
        assertEquals(3_602_500L, DlnaProtocol.millis("1:00:02.500"))
        for (bad in listOf("NOT_IMPLEMENTED", "00:61:10", "00:00:NaN", "bad", "-1:00:00")) {
            assertNull(DlnaProtocol.millis(bad))
        }
    }
}
