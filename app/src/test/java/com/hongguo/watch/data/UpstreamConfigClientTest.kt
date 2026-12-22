// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.data

import java.io.IOException
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class UpstreamConfigClientTest {
    @Test
    fun fetchIsAnonymousGetWithAppAndBucket() {
        MockWebServer().use { server ->
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setHeader("Content-Type", "application/json")
                    .setHeader("ETag", "\"g1-abc\"")
                    .setBody("""{"schema":1,"revision":"r1"}"""),
            )
            val result = UpstreamConfigClient.fetch(
                url = server.url("/upstream-config").toString(),
                appVersionCode = 87,
                bucket = 42,
            )
            assertEquals(
                UpstreamFetchResult.Body(
                    raw = """{"schema":1,"revision":"r1"}""",
                    etag = "\"g1-abc\"",
                ),
                result,
            )
            val request = server.takeRequest()
            assertEquals("GET", request.method)
            assertEquals("/upstream-config?app=87&b=42", request.path)
            assertEquals("application/json", request.getHeader("Accept"))
            assertNull(request.getHeader("Cookie"))
            assertNull(request.getHeader("Authorization"))
        }
    }

    @Test
    fun conditionalGetReturnsNotModified() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(304))
            val result = UpstreamConfigClient.fetch(
                url = server.url("/upstream-config").toString(),
                appVersionCode = 86,
                bucket = 5,
                ifNoneMatch = "\"g3-xyz\"",
            )
            assertEquals(UpstreamFetchResult.NotModified, result)
            val request = server.takeRequest()
            assertEquals("\"g3-xyz\"", request.getHeader("If-None-Match"))
            assertEquals("/upstream-config?app=86&b=5", request.path)
        }
    }

    @Test
    fun rejectsErrorsRedirectsAndOversizedBodies() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(404).setBody("missing"))
            assertFails { UpstreamConfigClient.fetch(server.url("/missing").toString(), 87, 0) }

            server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "/elsewhere"))
            assertFails { UpstreamConfigClient.fetch(server.url("/redirect").toString(), 87, 0) }

            server.enqueue(
                MockResponse().setResponseCode(200).setHeader("Content-Type", "text/html").setBody("{}"),
            )
            assertFails { UpstreamConfigClient.fetch(server.url("/html").toString(), 87, 0) }

            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setHeader("Content-Type", "application/json")
                    .setHeader("ETag", "\"g1-large\"")
                    .setBody("{\"pad\":\"" + "x".repeat(40_000) + "\"}"),
            )
            assertFails { UpstreamConfigClient.fetch(server.url("/large").toString(), 87, 0) }
        }
    }

    private fun assertFails(block: () -> Unit) {
        try {
            block()
            fail("expected IOException")
        } catch (e: IOException) {
            assertTrue(e.message.orEmpty().isNotEmpty())
        }
    }
}
