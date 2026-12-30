// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.data

import com.hongguo.watch.data.XiaoguoDiagnostics.Outcome
import com.hongguo.watch.upstream.XiaoguoRoute
import com.hongguo.watch.upstream.XiaoguoSession
import java.net.SocketTimeoutException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class XiaoguoDiagnosticsTest {
    private fun response(body: String) = Response.Builder()
        .request(Request.Builder().url("https://example.invalid/").build())
        .protocol(Protocol.HTTP_1_1).code(200).message("fixture").body(body.toResponseBody()).build()

    private fun session(user: String, id: String) = XiaoguoSession.parse(
        JSONObject("""{"code":0,"conv_user_id":"$user","conversation_infos":[{"conv_app_id":1000,"conversation_id":"$id"}]}"""),
    )

    @Test fun sessionContainsNoPromptAndUsesTheTypedConversationPath() {
        val body = XiaoguoSession.initialize()
        assertEquals(1, body.length())
        assertEquals(1000, body.getInt("conv_app_id"))
        assertEquals("/reading/ai_search_stream/conversation_info/v:version/", XiaoguoRoute.SESSION.path)
        assertEquals("/reading/ai_search_stream/im_chat_event/v:version/", XiaoguoRoute.MESSAGE.path)
    }

    @Test fun onlyParameterRejection100103On200Or400MarksWebSessionRestriction() {
        for (route in XiaoguoRoute.entries) {
            for (http in listOf(200, 400, 401, 403, 408, 429, 503)) {
                for (code in listOf(null, 0, 401, 429, 100103, 101104)) {
                    val outcome = XiaoguoDiagnostics.status(http, code)
                    val failure = XiaoguoFailure(outcome, route, http, code)
                    val restricted = (http == 400 || http == 200) && code == 100103
                    assertEquals(restricted, failure.isWebSessionRestricted)
                    assertEquals(route == XiaoguoRoute.SESSION && restricted, failure.invalidSessionParameters)
                }
            }
        }
        assertTrue(XiaoguoDiagnostics.explanation(Outcome.PARAMETERS, XiaoguoRoute.SESSION, true).contains("尚未发送"))
        assertFalse(XiaoguoDiagnostics.explanation(Outcome.PARAMETERS, XiaoguoRoute.MESSAGE, true).contains("尚未发送"))
    }

    @Test fun nativeSignedInSessionSucceedsDirectlyWithoutVisitorFallback() = runBlocking {
        val member = session("member-u", "member-conv")
        var visitorCalls = 0
        val resolved = resolveXiaoguoSession(
            signedIn = true,
            cached = null,
            alreadyVisitorFallback = false,
            openMember = { member },
            openVisitor = { visitorCalls++; session("guest-u", "guest-conv") },
        )
        assertSame(member, resolved.session)
        assertFalse(resolved.visitorFallback)
        assertEquals(0, visitorCalls)
    }

    @Test fun webQr100103SessionFallsBackSeamlesslyToIsolatedVisitorDialogue() = runBlocking {
        val visitor = session("guest-u", "guest-conv")
        for (http in listOf(400, 200)) {
            var memberCalls = 0
            var visitorCalls = 0
            val resolved = resolveXiaoguoSession(
                signedIn = true,
                cached = null,
                alreadyVisitorFallback = false,
                openMember = {
                    memberCalls++
                    throw XiaoguoFailure(Outcome.PARAMETERS, XiaoguoRoute.SESSION, http, 100103)
                },
                openVisitor = {
                    visitorCalls++
                    visitor
                },
            )
            assertEquals(1, memberCalls)
            assertEquals(1, visitorCalls)
            assertSame(visitor, resolved.session)
            assertTrue(resolved.visitorFallback)
        }
    }

    @Test fun subsequentTurnReusesCachedOrFallbackVisitorWithoutRepeatingMember100103() = runBlocking {
        val visitor = session("guest-u", "guest-conv")
        val reused = resolveXiaoguoSession(
            signedIn = true,
            cached = visitor,
            alreadyVisitorFallback = true,
            openMember = { error("Should not call member when cached") },
            openVisitor = { error("Should not reopen visitor when cached") },
        )
        assertSame(visitor, reused.session)
        assertTrue(reused.visitorFallback)

        var visitorOpens = 0
        val reopened = resolveXiaoguoSession(
            signedIn = true,
            cached = null,
            alreadyVisitorFallback = true,
            openMember = { error("Should not retry 100103 member session in same dialogue") },
            openVisitor = { visitorOpens++; visitor },
        )
        assertEquals(1, visitorOpens)
        assertSame(visitor, reopened.session)
        assertTrue(reopened.visitorFallback)
    }

    @Test fun authRateLimitTimeoutAndOtherErrorsNeverDowngradeToVisitor() = runBlocking {
        val nonFallbackErrors = listOf(
            XiaoguoFailure(Outcome.AUTH, XiaoguoRoute.SESSION, 401, 401),
            XiaoguoFailure(Outcome.AUTH, XiaoguoRoute.SESSION, 403, 100103),
            XiaoguoFailure(Outcome.RATE_LIMIT, XiaoguoRoute.SESSION, 429, 429),
            XiaoguoFailure(Outcome.RATE_LIMIT, XiaoguoRoute.SESSION, 429, 100103),
            XiaoguoFailure(Outcome.TIMEOUT, XiaoguoRoute.SESSION, 504, null),
            XiaoguoFailure(Outcome.REJECTED, XiaoguoRoute.SESSION, 500, 101104),
            XiaoguoFailure(Outcome.NETWORK, XiaoguoRoute.SESSION),
            CancellationException("account switched"),
        )
        for (expected in nonFallbackErrors) {
            var visitorCalls = 0
            val actual = runCatching {
                resolveXiaoguoSession(
                    signedIn = true,
                    cached = null,
                    alreadyVisitorFallback = false,
                    openMember = { throw expected },
                    openVisitor = { visitorCalls++; session("guest-u", "guest-conv") },
                )
            }.exceptionOrNull()
            assertSame(expected, actual)
            assertEquals(0, visitorCalls)
        }
    }

    @Test fun guestAlwaysUsesVisitorWithoutMarkingFallback() = runBlocking {
        val visitor = session("guest-u", "guest-conv")
        val resolved = resolveXiaoguoSession(
            signedIn = false,
            cached = null,
            alreadyVisitorFallback = false,
            openMember = { error("Guest must never call member") },
            openVisitor = { visitor },
        )
        assertSame(visitor, resolved.session)
        assertFalse(resolved.visitorFallback)
    }

    @Test fun sanitizedDiagnosticsExposeNeitherContentNorServerMessages() {
        val failure = assertThrows(XiaoguoFailure::class.java) {
            response("""{"code":100103,"err_msg":"secret response","conv_user_id":"private"}""").use {
                parseAssistantResponse(XiaoguoRoute.SESSION, it)
            }
        }
        assertTrue(failure.invalidSessionParameters)
        assertEquals("PARAMETERS", failure.message)
        assertEquals("Xiaoguo op=session mode=member result=parameters http=200 code=100103 ms=880",
            XiaoguoDiagnostics.line(failure.route, true, failure.outcome, 880, failure.httpStatus, failure.businessCode))
        assertEquals("Xiaoguo op=message mode=guest result=ok cards=3 ms=120000",
            XiaoguoDiagnostics.line(XiaoguoRoute.MESSAGE, false, Outcome.OK, Long.MAX_VALUE, 1234, 99999999, 3))
        assertEquals("Xiaoguo op=pref_save mode=member result=timeout ms=0",
            XiaoguoDiagnostics.line(null, true, Outcome.TIMEOUT, -1, cards = -1, saving = true))
        assertEquals("Xiaoguo op=pref_read mode=member result=ok ms=0",
            XiaoguoDiagnostics.line(null, true, Outcome.OK, 0))
    }

    @Test fun malformedOrOversizedResponsesNeverLookLikeSuccess() {
        for ((input, expected) in listOf("" to Outcome.EMPTY, " " to Outcome.EMPTY, "{}" to Outcome.INVALID,
            """{"code":null}""" to Outcome.INVALID, """{"code":429}""" to Outcome.RATE_LIMIT,
            "X".repeat(4 * 1024 * 1024 + 1) to Outcome.INVALID, "<html>" to Outcome.INVALID)) {
            val error = runCatching {
                response(input).use { parseAssistantResponse(XiaoguoRoute.SESSION, it) }
            }.exceptionOrNull()
            assertEquals(expected, XiaoguoDiagnostics.kind(requireNotNull(error)))
        }
    }

    @Test fun deadlinesAndUserCancellationsAreDifferent() = runBlocking {
        assertEquals(Outcome.AUTH, XiaoguoDiagnostics.status(401, 100103))
        assertEquals(Outcome.RATE_LIMIT, XiaoguoDiagnostics.status(429, 100103))
        assertEquals(Outcome.NETWORK, XiaoguoDiagnostics.kind(java.net.SocketException()))
        assertEquals(Outcome.TIMEOUT, XiaoguoDiagnostics.kind(SocketTimeoutException()))
        assertEquals(Outcome.CANCELLED, XiaoguoDiagnostics.kind(CancellationException()))
        val expired = runCatching { withTimeout(1L) { delay(10000L) } }.exceptionOrNull()
        assertEquals(Outcome.TIMEOUT, XiaoguoDiagnostics.kind(requireNotNull(expired)))
    }

    @Test fun aStreamLineIsBoundedBeforeDecodingWhileAnUnterminatedTailIsAllowed() {
        val normal = okio.Buffer().writeUtf8("data: 小果\r\n\r\ndata: [DONE]")
        assertEquals("data: 小果", readXiaoguoLine(normal))
        assertEquals("", readXiaoguoLine(normal))
        assertEquals("data: [DONE]", readXiaoguoLine(normal))
        assertNull(readXiaoguoLine(normal))
        val tooLarge = okio.Buffer().writeUtf8("X".repeat(1_048_577) + "\n")
        val failure = assertThrows(XiaoguoFailure::class.java) { readXiaoguoLine(tooLarge) }
        assertEquals(Outcome.INVALID, failure.outcome)
        assertFalse(failure.invalidSessionParameters)
    }
}
