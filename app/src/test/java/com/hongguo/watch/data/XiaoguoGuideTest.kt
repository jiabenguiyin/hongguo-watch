// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.data

import com.hongguo.watch.data.XiaoguoDiagnostics.Outcome
import com.hongguo.watch.upstream.XiaoguoRoute
import com.hongguo.watch.upstream.XiaoguoSession
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class XiaoguoGuideTest {
    private val plan = JSONObject("""{"data":[{"show_type":671,"cell_data":[
        {"cell_id_str":"12","cell_name":"猜你想问","show_type":672},
        {"cell_id_str":"34","cell_name":"好剧速递","show_type":672}
    ]}]}""")

    private fun card(label: String) = JSONObject(
        """{"data":{"cell_view":{"search_tag_data":[{"tag_title":"$label"}]}}}"""
    )

    @Test fun memberGuideUsesOnlyAuthenticatedReadsWithoutOpeningOrSendingAConversation() = runBlocking {
        val calls = mutableListOf<XiaoguoRoute>()
        val result = loadXiaoguoGuide(true, { error("Unexpected guest session") }) { route, params ->
            calls += route
            assertFalse(route.post)
            assertEquals("1", params["user_is_login"])
            assertEquals("sar_video_comment", params["ai_scene"])
            assertFalse(params.containsKey("ai_conv_user_id") || params.containsKey("ai_conversation_id"))
            when (route) {
                XiaoguoRoute.PLAN -> {
                    assertEquals("ai_guide_page", params["from"])
                    assertEquals("10", params["scene"])
                    plan
                }
                XiaoguoRoute.CARD -> card("问题" + params.getValue("cell_id"))
                else -> error("Unexpected route")
            }
        }
        assertEquals(listOf(XiaoguoRoute.PLAN, XiaoguoRoute.CARD, XiaoguoRoute.CARD), calls)
        assertEquals(listOf("问题12", "问题34"), result.flatMap { it.questions })
    }

    @Test fun visitorGuideReusesTheSameProviderSession() = runBlocking {
        var sessions = 0
        val info = JSONObject("""{"code":0,"conv_user_id":"visitor","conversation_infos":[
            {"conv_app_id":1000,"conversation_id":"thread"}]}""")
        loadXiaoguoGuide(false, { sessions++; XiaoguoSession.parse(info) }) { route, params ->
            assertFalse(params.containsKey("user_is_login"))
            assertEquals("visitor", params["ai_conv_user_id"])
            assertEquals("thread", params["ai_conversation_id"])
            if (route == XiaoguoRoute.PLAN) plan else card("推荐好剧")
        }
        assertEquals(1, sessions)
    }

    @Test fun anUnreadableCardDoesNotEraseOtherCards() = runBlocking {
        val result = loadXiaoguoGuide(true, { error("Unexpected guest session") }) { route, params ->
            when {
                route == XiaoguoRoute.PLAN -> plan
                params["cell_id"] == "12" -> throw XiaoguoFailure(Outcome.INVALID, route, 200)
                else -> card("最近好看")
            }
        }
        assertEquals("好剧速递", result.single().title)
        assertEquals("最近好看", result.single().questions.single())
    }

    @Test fun stopOnRateLimitAuthErrorOrAccountSwitchWithoutVisitorFallback() = runBlocking {
        for (error in listOf(XiaoguoFailure(Outcome.RATE_LIMIT, XiaoguoRoute.CARD, 429),
            XiaoguoFailure(Outcome.AUTH, XiaoguoRoute.CARD, 401), CancellationException())) {
            var requests = 0
            val failure = runCatching {
                loadXiaoguoGuide(true, { error("Unexpected guest session") }) { route, _ ->
                    requests++
                    if (route == XiaoguoRoute.PLAN) plan else throw error
                }
            }.exceptionOrNull()
            assertSame(error, failure)
            assertEquals(2, requests)
        }
    }
}
