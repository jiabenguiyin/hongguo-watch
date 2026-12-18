// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.cast

import java.io.IOException
import java.io.StringReader
import java.net.Inet4Address
import java.net.URI
import java.util.Locale
import javax.xml.parsers.DocumentBuilderFactory
import org.w3c.dom.Document
import org.w3c.dom.Element
import org.xml.sax.InputSource
import org.xml.sax.SAXException

internal data class DlnaService(val type: String, val control: URI, val scpd: URI?)

internal data class Renderer(
    val name: String,
    val address: Inet4Address,
    val control: URI,
    val service: String,
    val rendering: DlnaService? = null,
)

internal class DlnaFault(val code: Int) : IOException("DLNA $code")

/** DLNA 设备的描述与控制端口可以不同，但地址必须与本地 SSDP 应答者完全一致。 */
internal object DlnaProtocol {
    private const val RENDERER = "urn:schemas-upnp-org:device:MediaRenderer:"
    private const val TRANSPORT = "urn:schemas-upnp-org:service:AVTransport:"
    private const val RENDERING = "urn:schemas-upnp-org:service:RenderingControl:"
    val searches = listOf(RENDERER + "1", TRANSPORT + "1")

    fun search(target: String) = (
        "M-SEARCH * HTTP/1.1\r\nHOST: 239.255.255.250:1900\r\n" +
            "MAN: \"ssdp:discover\"\r\nMX: 2\r\nST: $target\r\n\r\n"
        ).toByteArray(Charsets.US_ASCII)

    fun sameLan(local: Inet4Address, peer: Inet4Address, bits: Int): Boolean {
        if (bits !in 8..30 || peer == local || !(peer.isSiteLocalAddress || peer.isLinkLocalAddress)) return false
        fun ip(address: Inet4Address) = address.address.fold(0) { n, byte -> (n shl 8) or (byte.toInt() and 255) }
        val host = ip(peer)
        val mask = -1 shl (32 - bits)
        return (ip(local) and mask) == (host and mask) && (host and mask.inv()) != 0 &&
            (host and mask.inv()) != mask.inv()
    }

    fun allowed(uri: URI, peer: Inet4Address): Boolean =
        uri.scheme.equals("http", true) && uri.host == peer.hostAddress &&
            uri.rawUserInfo == null && uri.rawFragment == null && (uri.port == -1 || uri.port in 1..65535)

    fun location(response: String, peer: Inet4Address): URI? {
        if (!response.startsWith("HTTP/1.1 200 ", true) && !response.startsWith("HTTP/1.0 200 ", true)) return null
        val fields = response.lineSequence().drop(1).takeWhile { it.isNotBlank() }
            .associate { it.substringBefore(':').trim().lowercase(Locale.ROOT) to it.substringAfter(':', "").trim() }
        val type = fields["st"] ?: return null
        if (!type.startsWith(RENDERER, true) && !type.startsWith(TRANSPORT, true)) return null
        return runCatching { URI(fields.getValue("location")) }.getOrNull()?.takeIf { allowed(it, peer) }
    }

    fun xml(text: String): Document {
        if (text.length > 128 * 1024 || text.contains("<!DOCTYPE", true) || text.contains("<!ENTITY", true)) {
            throw IOException("Unsupported device XML")
        }
        val parser = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true
            isExpandEntityReferences = false
        }.newDocumentBuilder()
        parser.setEntityResolver { _, _ -> throw SAXException("External XML disabled") }
        return parser.parse(InputSource(StringReader(text)))
    }

    fun Element.field(name: String): String = getElementsByTagNameNS("*", name).item(0)?.textContent.orEmpty().trim()

    fun Element.children(name: String): Sequence<Element> = sequence {
        var node = firstChild
        while (node != null) {
            if (node is Element && (node.localName ?: node.tagName) == name) yield(node)
            node = node.nextSibling
        }
    }

    fun Element.childText(name: String): String = children(name).firstOrNull()?.textContent.orEmpty().trim()

    fun renderer(location: URI, peer: Inet4Address, text: String): Renderer? {
        if (!allowed(location, peer)) return null
        val root = xml(text).documentElement
        val base = root.field("URLBase").takeIf { it.isNotBlank() }?.let { URI(it) } ?: location
        if (!allowed(base, peer)) return null
        val devices = root.getElementsByTagNameNS("*", "device")
        for (i in 0 until devices.length) {
            val device = devices.item(i) as Element
            if (!device.childText("deviceType").startsWith(RENDERER)) continue
            fun endpoint(path: String): URI? = path.takeIf { it.isNotBlank() }
                ?.let { runCatching { base.resolve(it) }.getOrNull() }?.takeIf { allowed(it, peer) }
            // 不把同一描述中另一台嵌入式设备的音量端点配给当前电视。
            val services = device.children("serviceList").flatMap { it.children("service") }
                .mapNotNull { entry ->
                    val type = entry.childText("serviceType")
                    val control = endpoint(entry.childText("controlURL")) ?: return@mapNotNull null
                    DlnaService(type, control, endpoint(entry.childText("SCPDURL")))
                }.toList()
            val av = services.firstOrNull { it.type in listOf(TRANSPORT + "1", TRANSPORT + "2", TRANSPORT + "3") }
                ?: continue
            val rendering = services.firstOrNull { it.type in listOf(RENDERING + "1", RENDERING + "2", RENDERING + "3") }
            val name = device.childText("friendlyName").filterNot { it.isISOControl() }.take(64)
            return Renderer(name.ifBlank { "DLNA" }, peer, av.control, av.type, rendering)
        }
        return null
    }

    private fun escape(text: String) = text.filterNot { it.isISOControl() }
        .replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
        .replace("\"", "&quot;").replace("'", "&apos;")

    fun metadata(url: String, title: String, size: Long): String =
        """<DIDL-Lite xmlns="urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/" xmlns:dc="http://purl.org/dc/elements/1.1/" xmlns:upnp="urn:schemas-upnp-org:metadata-1-0/upnp/"><item id="1" parentID="0" restricted="1"><dc:title>${escape(title.take(140))}</dc:title><upnp:class>object.item.videoItem</upnp:class><res protocolInfo="http-get:*:video/mp4:*" size="$size">${escape(url)}</res></item></DIDL-Lite>"""

    fun envelope(service: String, command: String, args: Map<String, String>): String {
        val fields = args.entries.joinToString("") { (name, value) -> "<$name>${escape(value)}</$name>" }
        return """<?xml version="1.0" encoding="utf-8"?><s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/"><s:Body><u:$command xmlns:u="$service"><InstanceID>0</InstanceID>$fields</u:$command></s:Body></s:Envelope>"""
    }

    fun time(ms: Long): String {
        val sec = ms.coerceAtLeast(0) / 1000
        return String.format(Locale.ROOT, "%02d:%02d:%02d", sec / 3600, (sec / 60) % 60, sec % 60)
    }

    fun millis(value: String): Long? {
        val fields = value.trim().split(':')
        if (fields.size != 3) return null
        val hours = fields[0].toIntOrNull()?.takeIf { it in 0..999 } ?: return null
        val minutes = fields[1].toIntOrNull()?.takeIf { it in 0..59 } ?: return null
        val seconds = fields[2].toDoubleOrNull()?.takeIf { it >= 0 && it < 60 } ?: return null
        return (hours * 3600L + minutes * 60L) * 1000 + (seconds * 1000).toLong()
    }
}
