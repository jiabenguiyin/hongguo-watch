// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.data

import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AppNoticeTest {
    private val id = "0123456789abcdef0123456789abcdef"
    private val notice = AppNotice(id, "终端测试", "第一行\n第二行", false, 86400)
    private fun json(vararg changes: Pair<String, Any>): String {
        val item = JSONObject().put("id", id).put("title", notice.title).put("message", notice.message)
            .put("audience", "all").put("expires_in", 86400)
        for ((key, value) in changes) item.put(key, value)
        return JSONObject().put("notice", item).toString()
    }

    @Test
    fun onlyHttpsOriginIsUsedForTheAnonymousRead() {
        assertEquals("https://example.org:18768/terminal/notice", NoticeClient.endpoint("https://example.org:18768/").toString())
        for (origin in listOf("", "http://example.org", "https://a:b@example.org/", "https://example.org/?q=1",
            "https://example.org/text", "https://example.org/#one")
        ) assertNull(NoticeClient.endpoint(origin))
    }

    @Test
    fun newAndExistingInstallationsConfirmEachNoticeOnce() {
        assertTrue(notice.shouldShow(true, null))
        assertTrue(notice.shouldShow(false, null))
        assertFalse(notice.shouldShow(false, id))
        assertFalse(notice.shouldShow(true, id))
        assertTrue(notice.shouldShow(false, "older"))
        assertFalse(notice.copy(firstRunOnly = true).shouldShow(false, null))
        assertTrue(notice.copy(firstRunOnly = true).shouldShow(true, null))
    }

    @Test
    fun emptyInvalidExpiredOrOversizeAnnouncementsNeverReachTheUi() {
        assertNull(NoticeClient.parse("""{"notice":null}"""))
        assertEquals(notice, NoticeClient.parse(json()))
        assertTrue(NoticeClient.parse(json("audience" to "first_run"))!!.firstRunOnly)
        assertEquals("🌙".repeat(20), NoticeClient.parse(json("title" to "🌙".repeat(20)))!!.title)
        for (body in listOf("[]", "{}", "not json", json("id" to 12), json("id" to "bad"),
            json("title" to "a\nb"), json("title" to "   "), json("message" to "字".repeat(401)),
            json("message" to "abc\u202e"), json("message" to JSONObject.NULL), json("audience" to "everyone"),
            json("expires_in" to "1"), json("expires_in" to 0), json("expires_in" to 2592001))
        ) assertTrue(body, runCatching { NoticeClient.parse(body) }.isFailure)
    }

    @Test(timeout = 8_000)
    fun noIdentifiersNoRedirectsAndNoUnboundedRead() {
        MockWebServer().use { server ->
            server.start()
            val url = server.url("/terminal/notice")
            fun response() = MockResponse().setHeader("Content-Type", "application/json; charset=utf-8")
            server.enqueue(response().setBody(json()))
            assertEquals(notice, NoticeClient.read(url))
            val request = server.takeRequest()
            assertEquals("GET", request.method)
            assertEquals("/terminal/notice", request.path)
            assertEquals(0L, request.bodySize)
            for (key in listOf("Authorization", "Cookie", "X-Device-Id", "X-Install-Id")) assertNull(request.getHeader(key))
            for (invalid in listOf(
                response().setResponseCode(302).setHeader("Location", "/auth/login"),
                response().setResponseCode(503), MockResponse().setBody("<html>login</html>"),
                response().setChunkedBody(" ".repeat(8300) + json(), 173),
            )) {
                server.enqueue(invalid)
                assertTrue(runCatching { NoticeClient.read(url) }.isFailure)
            }
            assertEquals(5, server.requestCount)
        }
    }

    @Test(timeout = 4_000)
    fun manualReadSucceedsAfterTheServerClosedTheStartupConnection() {
        MockWebServer().use { server ->
            server.start()
            repeat(2) {
                server.enqueue(
                    MockResponse().setHeader("Content-Type", "application/json")
                        .setSocketPolicy(SocketPolicy.DISCONNECT_AT_END).setBody(json()),
                )
                assertEquals(notice, NoticeClient.read(server.url("/terminal/notice")))
            }
            assertEquals(2, server.requestCount)
        }
    }

    @Test(timeout = 4_000)
    fun oneRequestIsSharedAcrossRecreationAndStaleResultsAreNotShown() = runBlocking {
        var now = 0L
        var requests = 0
        val response = CompletableDeferred<AppNotice?>()
        val session = AppNoticeSession(this, { now }) { requests++; response.await() }
        val initial = async(start = CoroutineStart.UNDISPATCHED) { session.takeStartupNotice() }
        initial.cancelAndJoin()
        response.complete(notice)
        assertEquals(notice, session.takeStartupNotice())
        assertNull(session.takeStartupNotice())
        val stale = AppNoticeSession(this, { now }) { notice }
        now = 16_000L
        assertNull(stale.takeStartupNotice())
        assertEquals(1, requests)
    }

    @Test
    fun noStaleNoticeWhenReturningFromBackgroundOrServerIsUnavailable() = runBlocking {
        var now = 300L
        val session = AppNoticeSession(this, { now }) { notice.copy(expiresInSeconds = 1) }
        now += 1000L
        assertNull(session.takeStartupNotice())
        assertNull(AppNoticeSession(this, { now }) { throw IOException("offline") }.takeStartupNotice())
        assertNull(AppNoticeSession(this, { now }) { null }.takeStartupNotice())
    }
}
