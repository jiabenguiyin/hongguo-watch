package com.hongguo.watch.player

import com.hongguo.watch.data.DiagUploader
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DiagUploadTest {
    @get:Rule val temp = TemporaryFolder()

    private fun event(name: String, msg: String = "") =
        JSONObject().put("time", 1).put("name", name)
            .put("details", JSONObject().put("message", msg).put("account", "sensitive"))
            .toString()

    private val header = listOf(
        """{"time":100,"name":"device_profile","details":{"abi":"armeabi-v7a"}}""",
        """{"time":100,"name":"manual_upload","details":{"reason":"manual_settings"}}""",
    )

    private fun withTlsServer(
        matchingHost: Boolean = true,
        test: (MockWebServer, OkHttpClient) -> Unit,
    ) {
        val cert = HeldCertificate.Builder().apply {
            if (matchingHost) {
                addSubjectAlternativeName("localhost")
                addSubjectAlternativeName("127.0.0.1")
            } else {
                addSubjectAlternativeName("other.example.test")
            }
        }.build()
        val serverTls = HandshakeCertificates.Builder().heldCertificate(cert).build()
        val clientTls = HandshakeCertificates.Builder().addTrustedCertificate(cert.certificate).build()
        val client = OkHttpClient.Builder()
            .sslSocketFactory(clientTls.sslSocketFactory(), clientTls.trustManager)
            .callTimeout(4, TimeUnit.SECONDS)
            .build()
        MockWebServer().use { server ->
            server.useHttps(serverTls.sslSocketFactory(), false)
            test(server, client)
        }
    }

    @Test(timeout = 10_000)
    fun rejectsUntrustedAndMismatchedCertificatesBeforeAnyHttpRequest() {
        for (matchingHost in listOf(true, false)) {
            withTlsServer(matchingHost) { server, trusted ->
                server.enqueue(MockResponse().setBody("""{"code":200}"""))
                server.start()
                val client = if (matchingHost) OkHttpClient() else trusted
                val failure = assertThrows(DiagUploader.UploadFailedException::class.java) {
                    DiagUploader.uploadEvents("test", header, baseUrl = server.url("/").toString(), client = client) {
                        error("certificate failure must not consume events")
                    }
                }
                assertTrue(failure.cause is javax.net.ssl.SSLException)
                assertEquals(0, server.requestCount)
            }
        }
    }

    @Test(timeout = 10_000)
    fun rejectsPlainHttpAndNeverFollowsAnHttpsDowngrade() {
        MockWebServer().use { plain ->
            plain.start()
            plain.enqueue(MockResponse().setBody("""{"code":200}"""))
            val unsafe = plain.url("/").toString()
            assertThrows(DiagUploader.UploadFailedException::class.java) {
                DiagUploader.uploadEvents("test", header, baseUrl = unsafe)
            }
            withTlsServer { server, client ->
                server.enqueue(MockResponse().setResponseCode(307).setHeader("Location", unsafe))
                server.start()
                assertThrows(DiagUploader.UploadFailedException::class.java) {
                    DiagUploader.uploadEvents("test", header, baseUrl = server.url("/").toString(), client = client) {
                        error("manual upload must stay pending")
                    }
                }
                assertEquals(1, server.requestCount)
            }
            assertEquals(0, plain.requestCount)
        }
    }

    @Test(timeout = 10_000)
    fun castEventTravelsThroughExistingManualUploadToLocalTlsFixture() {
        val details = JSONObject().put("receiver_kind", "dlna").put("operation", "volume")
            .put("phase", "readback").put("outcome", "not_confirmed").put("read_before", 6)
            .put("requested", 10).put("read_after", 6).put("ip", "192.168.0.5")
            .put("url", "https://example.invalid/private").put("media_title", "private-test-title")
        val cast = JSONObject().put("time", 2).put("name", "cast_control").put("details", details).toString()
        val plan = DiagUploadPlan(header, listOf(cast))
        withTlsServer { server, client ->
            server.enqueue(MockResponse().setBody("""{"code":200}"""))
            server.start()
            DiagUploader.uploadEvents("test", plan.events, baseUrl = server.url("/").toString(), client = client) {}
            val request = server.takeRequest()
            assertEquals("/terminal/upload/diagnostics", request.path)
            val sent = JSONObject(request.body.readUtf8()).getJSONArray("events").getJSONObject(2)
            assertEquals("cast_control", sent.getString("name"))
            val safe = sent.getJSONObject("details")
            assertEquals(6, safe.getInt("read_before"))
            assertEquals(10, safe.getInt("requested"))
            assertEquals(6, safe.getInt("read_after"))
            assertEquals("not_confirmed", safe.getString("outcome"))
            assertFalse(safe.has("ip"))
            assertFalse(safe.has("url"))
            assertFalse(safe.has("media_title"))
        }
    }

    @Test(timeout = 10_000)
    fun manualTouchUploadOnlySendsTypedFieldsToLocalTlsFixture() {
        val pending = listOf(
            PanelTouchTrace.Entry(110, PanelTouchTrace.Panel.DOWNLOAD_TASK, PanelTouchTrace.Event.DOWN,
                true, null, PanelTouchTrace.Region.TOP),
            PanelTouchTrace.Entry(120, PanelTouchTrace.Panel.APP_NOTICE, PanelTouchTrace.Event.CLICK,
                true, PanelTouchTrace.Button.ACKNOWLEDGE, null),
        )
        val plan = DiagUploadPlan(header + PlayerDiagLog.touchEventLines(pending), emptyList())
        withTlsServer { server, client ->
            server.enqueue(MockResponse().setBody("""{"code":200}"""))
            server.start()
            assertEquals(0, server.requestCount)
            DiagUploader.uploadEvents("test", plan.events, baseUrl = server.url("/").toString(), client = client) {}
            val request = server.takeRequest(3, TimeUnit.SECONDS) ?: error("no manual upload")
            assertEquals("/terminal/upload/diagnostics", request.path)
            val sent = JSONObject(request.body.readUtf8()).getJSONArray("events")
            assertEquals(4, sent.length())
            assertEquals("manual_upload", sent.getJSONObject(1).getString("name"))
            for ((index, model) in pending.withIndex()) {
                val evt = sent.getJSONObject(index + 2)
                assertEquals(setOf("time", "name", "details"), evt.keys().asSequence().toSet())
                assertEquals(model.time, evt.getLong("time"))
                assertEquals("ui_touch", evt.getString("name"))
                val details = evt.getJSONObject("details")
                val optional = if (model.button != null) "button" else "region"
                assertEquals(setOf("panel", "event", "focused", optional), details.keys().asSequence().toSet())
                assertEquals(model.panel.name, details.getString("panel"))
                assertEquals(model.event.name, details.getString("event"))
                assertEquals(model.focused, details.getBoolean("focused"))
                assertEquals(model.button?.name ?: model.region!!.name, details.getString(optional))
            }
            assertEquals(0, plan.rawThrough(4)) // Process-memory touch events never prune disk rows.
        }
    }


    @Test
    fun neverReplaysLegacyTouchGeometryFromDisk() {
        val legacy = """{"time":1,"name":"ui_touch","details":{"panel":"DOWNLOAD_TASK","event":"DOWN","geometry":{"x_px":10,"y_px":20}}}"""
        val plan = DiagUploadPlan(header, listOf(legacy))
        assertEquals(header, plan.events)
        assertEquals(0, plan.rawThrough(header.size))
    }

    @Test
    fun redactsBeforeTruncationAndCleansOlderEntries() {
        val cases = listOf(
            "seriesId=123456 episode_id:456789 vid=987654" to listOf("123456", "456789", "987654"),
            "https://example.test/path/abc?secret=yes" to listOf("example", "abc", "yes"),
            "old.example.test/path/raw" to listOf("example", "raw"),
            "Authorization: Bearer test.key; Cookie: x=unwanted" to listOf("test.key", "unwanted"),
            "Cookie: a=foo; b=bar" to listOf("foo", "bar"),
            "id=1234567890123456789" to listOf("1234567890"),
            "request data={\"series_id\":123456}" to listOf("123456"),
        )
        for ((text, privateValues) in cases) {
            val cleaned = DiagPrivacy.pendingEvent(event("debug_log", text))!!
            assertFalse(cleaned.contains("sensitive"))
            privateValues.forEach { assertFalse(cleaned.contains(it)) }
        }
        assertEquals("first frame after 1701ms", DiagPrivacy.message("first frame after 1701ms"))
        assertEquals(240, DiagPrivacy.message("z".repeat(600)).length)
    }

    @Test
    fun concurrentAndFailedUploadsReleaseLockWithoutOverlapping() {
        val ready = CountDownLatch(1)
        val release = CountDownLatch(1)
        val worker = thread {
            PlayerDiagLog.withUploadLock {
                ready.countDown()
                release.await(5, TimeUnit.SECONDS)
            }
        }
        try {
            assertTrue(ready.await(5, TimeUnit.SECONDS))
            assertThrows(DiagUploader.UploadFailedException::class.java) {
                PlayerDiagLog.withUploadLock { error("must not enter") }
            }
        } finally {
            release.countDown()
            worker.join()
        }
        assertThrows(IllegalArgumentException::class.java) {
            PlayerDiagLog.withUploadLock { throw IllegalArgumentException() }
        }
        assertTrue(PlayerDiagLog.withUploadLock { true })
    }

    @Test
    fun partialAcceptanceSendsMetadataFirstAndRetainsUnsentAndConcurrentEvents() {
        val disk = DiagLogStore(temp.newFile())
        val sent = event("debug_log", "seriesId=123456 first frame")
        val unsent = event("debug_log", "second frame")
        val recent = event("app_start")
        listOf("not json", sent, unsent).forEach(disk::appendLine)
        val snapshot = disk.snapshot()
        val plan = DiagUploadPlan(header, snapshot.lines)
        assertEquals(0, plan.rawThrough(2))
        withTlsServer { server, client ->
            server.enqueue(MockResponse().setBody("""{"code":200}"""))
            server.enqueue(MockResponse().setResponseCode(503))
            server.start()
            var accepted = 0
            assertThrows(DiagUploader.UploadFailedException::class.java) {
                DiagUploader.uploadEvents("test", plan.events, 3, server.url("/").toString(), client) { count ->
                    disk.appendLine(recent)
                    accepted += count
                    assertTrue(disk.acknowledge(snapshot, plan.rawThrough(accepted)))
                }
            }
            assertEquals(3, accepted)
            assertEquals(2, server.requestCount)
            val first = server.takeRequest()
            assertEquals("POST", first.method)
            assertEquals("/terminal/upload/diagnostics", first.path)
            assertTrue(first.handshake != null)
            val payload = first.body.readUtf8()
            assertFalse(payload.contains("123456"))
            assertFalse(payload.contains("sensitive"))
            val events = JSONObject(payload).getJSONArray("events")
            assertEquals("device_profile", events.getJSONObject(0).getString("name"))
            assertEquals("manual_upload", events.getJSONObject(1).getString("name"))
            assertEquals("debug_log", events.getJSONObject(2).getString("name"))
            assertEquals(64, first.getHeader("Idempotency-Key")?.length)
            assertNotEquals(first.getHeader("Idempotency-Key"), server.takeRequest().getHeader("Idempotency-Key"))
        }
        assertEquals(listOf(unsent, recent), disk.readAllLines())
    }

    @Test
    fun rejectionsRedirectsAndMalformedResponsesDoNotConsumeOrReplayEvents() {
        withTlsServer { server, client ->
            server.start()
            val url = server.url("/").toString()
            server.enqueue(MockResponse().setResponseCode(307).setHeader("Location", url + "other"))
            server.enqueue(MockResponse().setBody("""{"code":200.5}"""))
            server.enqueue(MockResponse().setBody("""{"code":403}"""))
            server.enqueue(MockResponse().setBody("""{"code":"200"}"""))
            var ack = 0
            repeat(3) {
                assertThrows(DiagUploader.UploadFailedException::class.java) {
                    DiagUploader.uploadEvents("test", header, baseUrl = url, client = client) { ack += it }
                }
                assertEquals(0, ack)
                assertEquals(it + 1, server.requestCount)
            }
            DiagUploader.uploadEvents("test", header, baseUrl = url, client = client) { ack += it }
            assertEquals(2, ack)
            val keys = List(4) { server.takeRequest().getHeader("Idempotency-Key") }
            assertEquals(1, keys.distinct().size)
        }
    }
}
