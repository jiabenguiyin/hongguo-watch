// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.data.redfruit

import com.hongguo.watch.data.Audience
import com.hongguo.watch.data.InterestGroup
import com.hongguo.watch.data.ViewingInterests
import com.hongguo.watch.upstream.VendorConstants
import com.hongguo.watch.upstream.XiaoguoRoute
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** In-memory responses only. The interceptor never forwards a request. */
class CloudViewingInterestsTest {
    private val credentials = RedfruitCredentials("sessionid=fixture", "token-fixture")
    private val owner = "7000000000000000001"
    private val original = ViewingInterests(Audience.BOYS, mapOf("悬疑" to InterestGroup.THEME), setOf("动作"))
    private val target = original.toggle("喜剧", InterestGroup.THEME)
    private val calls = mutableListOf<Request>()
    private fun library(
        account: String = owner,
        afterWrite: Boolean = false,
        failPost: Boolean = false,
        stale: Boolean = false,
        v2: Boolean = false,
    ): RedfruitCloudLibrary {
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            calls.add(req)
            val posted = calls.any { it.method == "POST" }
            val comedy = if (stale || posted && afterWrite) 1 else 0
            val data = when (req.url.encodedPath) {
                "/reading/user/info/v1/" -> """{"biz_user_id":"$account","gender":1}"""
                "/reading/user/preference/info/" -> """
                    {"common_data_list":[{"title":"主题情节","content_type":"${if (v2) "category_v2" else "category"}","content":[
                        {"content":"悬疑","id":11,"status":1},
                        {"content":"动作","id":13,"status":2},
                        {"content":"喜剧","id":15,"status":$comedy,"unrelated":"ignored"}
                    ]}]}
                """
                "/reading/user/preference/set/" -> "{}"
                else -> error("Unexpected path ${req.url.encodedPath}")
            }
            val code = if (posted && failPost) 42 else 0
            Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("fixture")
                .body("""{"code":$code,"data":$data}""".toResponseBody()).build()
        }.build()
        return RedfruitCloudLibrary(client) { VendorConstants.device + mapOf(
            "device_id" to "1905892595378490", "iid" to "1905892595382586",
        ) }
    }

    @Test fun oneExplicitWriteIsConfirmedByReadingTheSameAccount() = runBlocking {
        val cloud = library(afterWrite = true)
        assertEquals(original, cloud.viewingInterests(credentials, owner))
        assertTrue(calls.all { it.method == "GET" })
        assertEquals(target, cloud.saveViewingInterests(credentials, owner, original, target) { true })
        val post = calls.single { it.method == "POST" }
        val payload = JSONObject(Buffer().also { post.body!!.writeTo(it) }.readUtf8())
        assertEquals(2, payload.getJSONArray("content").length())
        assertEquals(15, payload.getJSONArray("content").getJSONObject(1).getInt("id"))
        assertFalse(payload.toString().contains("unrelated"))
        assertEquals("动作", payload.getJSONArray("black_content").getJSONObject(0).getString("content"))
        assertEquals("/reading/user/preference/info/", calls.last().url.encodedPath)
        assertEquals(1, calls.map { it.url.host }.distinct().size)
        assertTrue(calls.all { it.url.isHttps })
    }

    @Test fun conflictOrDifferentAccountPreventsAnyWrite() = runBlocking {
        for (test in listOf(library(stale = true), library(account = "7000000000000000002"))) {
            val error = runCatching { test.saveViewingInterests(credentials, owner, original, target) { true } }.exceptionOrNull()
            assertTrue(error is RedfruitCloudException)
        }
        assertTrue(calls.none { it.method == "POST" })
    }

    @Test fun failedResponseIsNeverReplayed() = runBlocking {
        val error = runCatching {
            library(failPost = true).saveViewingInterests(credentials, owner, original, target) { true }
        }.exceptionOrNull()
        assertNotNull(error)
        assertEquals(1, calls.count { it.method == "POST" })
    }

    @Test fun unconfirmedWriteIsNotReportedAsSuccess() = runBlocking {
        val error = runCatching {
            library().saveViewingInterests(credentials, owner, original, target) { true }
        }.exceptionOrNull()
        assertTrue(error is RedfruitCloudException)
        assertEquals(1, calls.count { it.method == "POST" })
        assertEquals(4, calls.count { it.url.encodedPath == "/reading/user/preference/info/" })
    }

    @Test fun switchingWhileReadingOrChoosingUnknownOptionsBlocksTheWrite() = runBlocking {
        val cloud = library()
        var checks = 0
        val switched = runCatching {
            cloud.saveViewingInterests(credentials, owner, original, target) { ++checks == 1 }
        }.exceptionOrNull()
        assertTrue(switched is CancellationException)
        val missing = runCatching {
            cloud.saveViewingInterests(credentials, owner, original, target.toggle("未知", InterestGroup.ERA)) { true }
        }.exceptionOrNull()
        assertTrue(missing is RedfruitCloudException)
        assertTrue(calls.none { it.method == "POST" })
    }

    @Test fun assistantRequestsStayOnTheAccountOriginAndOnlyUseDeclaredMethods() = runBlocking {
        val cloud = library()
        for (route in XiaoguoRoute.entries) {
            val body = if (route.post) "{}".toByteArray() else null
            val request = cloud.assistantRequest(credentials, route, emptyMap(), body)
            assertEquals("https", request.url.scheme)
            assertEquals(RedfruitCloudLibrary.API_HOST, request.url.host)
            assertEquals(route.path, request.url.encodedPath)
            assertEquals("75132", request.url.queryParameter("version_code"))
            assertEquals("7.5.1.32", request.url.queryParameter("version_name"))
            assertEquals("8662", request.header("X-SS-DP"))
            assertEquals(if (route.post) "POST" else "GET", request.method)
            assertTrue(request.header("Cookie").orEmpty().contains("sessionid=fixture"))
            val bad = if (route.post) null else "{}".toByteArray()
            assertTrue(runCatching { cloud.assistantRequest(credentials, route, emptyMap(), bad) }.isFailure)
        }
        assertTrue(calls.isEmpty())
    }

    @Test fun clearKeepsDislikesAndNeverInfersLikesFromAudienceAlone() {
        val info = JSONObject("""{"common_data":{"content":[{"id":99,"content":"动作","status":2}]}}""")
        val payload = CloudViewingInterests.contentBody(info, ViewingInterests(avoided = setOf("动作")))
        assertEquals(0, payload.getJSONArray("content").length())
        assertEquals(2, payload.getJSONArray("black_content").getJSONObject(0).getInt("status"))
        assertNull(CloudViewingInterests.parse(JSONObject("""{"is_double_gender":true}"""), null))
        assertTrue(CloudViewingInterests.channelBody(Audience.ALL).getBoolean("is_double_gender"))
        assertEquals(0, CloudViewingInterests.channelBody(Audience.GIRLS).getInt("gender"))
    }

    @Test fun editorV2ReadsCategoryButSubmitsTheNewContractAndVerifiesTheResult() = runBlocking {
        val cloud = library(afterWrite = true, v2 = true)
        val result = cloud.saveViewingInterests(credentials, owner, original, target) { true }
        assertEquals(target, result)
        val reads = calls.filter { it.url.encodedPath == "/reading/user/preference/info/" }
        assertEquals(2, reads.size)
        assertTrue(reads.all { it.url.queryParameter("content_type") == "category" })
        val post = calls.single { it.method == "POST" }
        assertEquals("72232", post.url.queryParameter("version_code"))
        val body = JSONObject(Buffer().also { post.body!!.writeTo(it) }.readUtf8())
        assertEquals("category_v2", body.getString("content_type"))
        assertFalse(body.has("black_content"))
        assertEquals(2, body.getJSONArray("content").length())
        assertEquals(0, body.getJSONArray("content").getJSONObject(1).getInt("status"))
    }

    @Test fun modernThreeSectionEditorDoesNotLeakOldOptionsOrInventAStatus() {
        val data = JSONObject("""{
            "common_data":{"content":[{"content":"旧偏好","status":1}]},
            "common_data_list":[
              {"title":"主题情节","content_type":"category_v2","content":[
                {"content":"悬疑","id":15,"status":1},{"content":"喜剧","id":16,"recommend_group_id":12}]},
              {"title":"角色设定","content_type":"category_v2","content":[{"content":"小人物","status":1}]},
              {"title":"时代背景","content_type":"category_v2","content":[{"content":"校园","status":1}]}
            ]}""")
        val base = requireNotNull(CloudViewingInterests.parse(data, 1))
        assertEquals(mapOf(
            InterestGroup.THEME to listOf("悬疑", "喜剧"),
            InterestGroup.ROLE to listOf("小人物"),
            InterestGroup.ERA to listOf("校园"),
        ), CloudViewingInterests.options(data))
        assertEquals(setOf("悬疑","小人物","校园"), base.labels.keys)
        val draft = base.toggle("喜剧", InterestGroup.THEME)
        val content = CloudViewingInterests.contentBody(data, draft).getJSONArray("content")
        assertEquals(4, content.length())
        assertFalse(content.getJSONObject(3).has("status"))
        assertEquals(12, content.getJSONObject(3).getInt("recommend_group_id"))
        assertEquals(3, CloudViewingInterests.contentBody(data, base).getJSONArray("content").length())
        assertEquals(0, CloudViewingInterests.contentBody(data, ViewingInterests()).getJSONArray("content").length())
        assertThrows(RedfruitCloudException::class.java) {
            CloudViewingInterests.contentBody(data, base.toggle("旧偏好", InterestGroup.THEME))
        }
    }

    @Test fun availableTagsAndSelectedTagsAreReadTogetherWithoutAnExtraNetworkRequest() = runBlocking {
        val result = library(v2 = true).viewingInterestPage(credentials, owner)
        assertEquals(original, result.value)
        assertEquals(listOf("悬疑","动作","喜剧"), result.options.getValue(InterestGroup.THEME))
        assertEquals(2, calls.size)
        assertTrue(calls.all { it.method == "GET" })
    }

    @Test fun officialGroupOrderingAndNamesWinOverUnrelatedSections() {
        val data = JSONObject("""{"common_data_list":[
            {"content_type":"category_v2","title":"时代背景","content":[
                {"content":"新世界"},{"content":"校园","status":1},{"content":"新世界"},{"content":"https://invalid"}]},
            {"content_type":"category","title":"旧分类","content":[{"content":"旧偏好","status":1}]}
        ]}""")
        assertEquals(mapOf(InterestGroup.ERA to listOf("新世界","校园")),CloudViewingInterests.options(data))
        assertEquals(setOf("校园"),CloudViewingInterests.parse(data,null)?.labels?.keys)
        val selected = requireNotNull(CloudViewingInterests.parse(data, null)).toggle("新世界", InterestGroup.ERA)
        assertEquals(2, CloudViewingInterests.contentBody(data, selected).getJSONArray("content").length())
        assertTrue(CloudViewingInterests.options(JSONObject("""{"common_data":{"content":[]}}""")).isEmpty())
    }

    @Test fun neverReplaceACloudSelectionThatCannotBeRepresentedInTheEditor() {
        val rows = org.json.JSONArray()
        val group = JSONObject().put("content_type", "category_v2").put("content", rows)
        val data = JSONObject().put("common_data_list", org.json.JSONArray().put(group))
        fun blocked() = assertThrows(RedfruitCloudException::class.java) {
            CloudViewingInterests.contentBody(data, ViewingInterests())
        }
        rows.put(JSONObject().put("content", "不支持").put("status", 99))
        blocked()
        rows.remove(0)
        repeat(ViewingInterests.MAX_LABELS + 1) {
            rows.put(JSONObject().put("content","标签$it").put("status", 1))
        }
        blocked()
    }
}
