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
    fun fetchIsAnonymousGetWithoutRedirects() {
        MockWebServer().use { server ->
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setHeader("Content-Type", "application/json")
                    .setBody("""{"schema":1,"revision":"r1"}"""),
            )
            val body = UpstreamConfigClient.fetch(server.url("/upstream-routes.json").toString())
            assertEquals("""{"schema":1,"revision":"r1"}""", body)
            val request = server.takeRequest()
            assertEquals("GET", request.method)
            assertEquals("/upstream-routes.json", request.path)
            assertEquals("application/json", request.getHeader("Accept"))
            assertNull(request.getHeader("Cookie"))
            assertNull(request.getHeader("Authorization"))
        }
    }

    @Test
    fun rejectsErrorsRedirectsAndOversizedBodies() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(404).setBody("missing"))
            try {
                UpstreamConfigClient.fetch(server.url("/missing").toString())
                fail("404 should fail")
            } catch (_: IOException) {
                // expected
            }

            server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "/elsewhere"))
            try {
                UpstreamConfigClient.fetch(server.url("/redirect").toString())
                fail("redirect should fail")
            } catch (_: IOException) {
                // expected
            }

            server.enqueue(
                MockResponse().setResponseCode(200).setHeader("Content-Type", "text/html").setBody("{}"),
            )
            try {
                UpstreamConfigClient.fetch(server.url("/html").toString())
                fail("non-json should fail")
            } catch (_: IOException) {
                // expected
            }

            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setHeader("Content-Type", "application/json")
                    .setBody("{\"pad\":\"" + "x".repeat(40_000) + "\"}"),
            )
            try {
                UpstreamConfigClient.fetch(server.url("/large").toString())
                fail("oversized body should fail")
            } catch (e: IOException) {
                assertTrue(e.message.orEmpty().isNotEmpty())
            }
        }
    }
}
