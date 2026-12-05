package com.hongguo.watch.upstream

import java.util.UUID
import java.util.concurrent.TimeUnit
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Test

/**
 * Live probe：登记身份 + Signer → `comment_source=4` 分集评论分页。
 *
 * `HONGGUO_LIVE_PROBE=1 ./gradlew :app:testDebugUnitTest --tests '*.LiveEpisodeCommentsProbe'`
 */
class LiveEpisodeCommentsProbe {
    @Test
    fun probeEpisodeCommentList() {
        val enabled =
            System.getenv("HONGGUO_LIVE_PROBE") == "1" ||
                System.getProperty("hongguo.liveProbe") == "1"
        Assume.assumeTrue("Set HONGGUO_LIVE_PROBE=1 to run live comment probe", enabled)

        val seriesId =
            System.getenv("HONGGUO_PROBE_SERIES")
                ?: System.getProperty("hongguo.probeSeries", "7123208854133746712")
        val episodeId =
            System.getenv("HONGGUO_PROBE_EPISODE")
                ?: System.getProperty("hongguo.probeEpisode", "7123209016408017975")

        val http =
            OkHttpClient.Builder()
                .connectTimeout(12, TimeUnit.SECONDS)
                .readTimeout(12, TimeUnit.SECONDS)
                .callTimeout(25, TimeUnit.SECONDS)
                .build()

        println("PROBE comments comment_source=${EpisodeComments.COMMENT_SOURCE} channel=${EpisodeComments.SERVER_CHANNEL}")
        println("PROBE series=$seriesId episode=$episodeId")

        val seed = VendorConstants.device + mapOf("cdid" to UUID.randomUUID().toString())
        val body = DeviceRegister.payload(seed)
        val registerReq = Request.Builder().url(DeviceRegister.url())
        DeviceRegister.headers(body, seed).forEach { (k, v) -> registerReq.header(k, v) }
        registerReq.post(body.toRequestBody("application/octet-stream".toMediaType()))

        val registered =
            try {
                http.newCall(registerReq.build()).execute().use { response ->
                    val text = response.body?.string().orEmpty()
                    println(
                        "PROBE register http=${response.code} bytes=${text.length} " +
                            "setCookie=${response.headers("Set-Cookie").size}",
                    )
                    DeviceRegister.parse(text, response.headers("Set-Cookie"))
                }
            } catch (e: Exception) {
                println("PROBE register FAIL ${e.javaClass.simpleName}: ${e.message}")
                null
            }

        Assume.assumeTrue("device register required for comment signer", registered != null)
        val identity =
            RegisteredCommentIdentity(
                deviceId = registered!!.deviceId,
                installId = registered.installId,
                cookies = registered.cookies,
            )
        println("PROBE register OK device_id=${identity.deviceId} iid=${identity.installId}")

        val signer = Signer()
        val client =
            EpisodeComments(
                identityProvider = { identity },
                transport = { ep, payload, id ->
                    postSigned(http, signer, ep, payload, id)
                },
            )

        val page =
            try {
                client.read(seriesId, episodeId, "")
            } catch (e: Exception) {
                println("PROBE comments FAIL ${e.javaClass.simpleName}: ${e.message}")
                throw e
            }

        println(
            "PROBE comments OK total=${page.total} items=${page.items.size} " +
                "hasMore=${page.hasMore} nextCursorLen=${page.nextCursor.length}",
        )
        if (page.items.isNotEmpty()) {
            val sample = page.items.first()
            println(
                "PROBE sample author=${sample.author.take(24)} " +
                    "textLen=${sample.content.length} created=${sample.createdEpochSec}",
            )
        }
        assertTrue("page parse should succeed even if empty", page.total >= 0)
    }

    private fun postSigned(
        http: OkHttpClient,
        signer: Signer,
        episodeId: String,
        payload: JSONObject,
        identity: RegisteredCommentIdentity,
    ): JSONObject {
        val bytes = payload.toString().toByteArray(Charsets.UTF_8)
        val values = VendorConstants.device.toMutableMap()
        for (k in listOf("version_code", "manifest_version_code", "update_version_code", "pv_player")) {
            values[k] = identity.versionCode
        }
        values["version_name"] = identity.versionName
        values["device_id"] = identity.deviceId
        values["iid"] = identity.installId
        values["cdid"] = UUID.randomUUID().toString()
        val base =
            "https://api5-normal-sinfonlineb.fqnovel.com/novel/commentapi/comment/list/$episodeId/v1/"
        val signed = signer.sign(base, values, body = bytes, identity = values)
        val builder =
            Request.Builder()
                .url(signed.url)
                .header("Accept", "application/json")
                .header("Comment-Source", EpisodeComments.COMMENT_SOURCE.toString())
                .header("Server-Channel", EpisodeComments.SERVER_CHANNEL.toString())
                .header(
                    "User-Agent",
                    "com.phoenix.read/${identity.versionCode} (Linux; U; Android 16; zh_CN; 25053RT47C; Build/BP2A.250605.031.A3)",
                )
        signed.headers.forEach { (k, v) -> builder.header(k, v) }
        if (identity.cookies.isNotEmpty()) {
            builder.header(
                "Cookie",
                identity.cookies.entries.joinToString("; ") { "${it.key}=${it.value}" },
            )
        }
        builder.post(bytes.toRequestBody("application/json; charset=utf-8".toMediaType()))
        return http.newCall(builder.build()).execute().use { response ->
            val text = response.body?.string().orEmpty()
            println("PROBE comments http=${response.code} bytes=${text.length}")
            require(response.isSuccessful) { "HTTP ${response.code}" }
            require(text.isNotBlank()) { "empty body" }
            JSONObject(text)
        }
    }
}
