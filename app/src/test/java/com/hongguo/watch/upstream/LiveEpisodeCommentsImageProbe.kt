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
 * Live probe：扫描 `content.image_data_list`，确认附图 URL 字段。
 *
 * `HONGGUO_LIVE_PROBE=1 ./gradlew :app:testDebugUnitTest --tests '*.LiveEpisodeCommentsImageProbe'`
 */
class LiveEpisodeCommentsImageProbe {
    @Test
    fun findsCommentWithAttachedImages() {
        val enabled =
            System.getenv("HONGGUO_LIVE_PROBE") == "1" ||
                System.getProperty("hongguo.liveProbe") == "1"
        Assume.assumeTrue("Set HONGGUO_LIVE_PROBE=1 to hunt comment images", enabled)

        val seriesId =
            System.getenv("HONGGUO_PROBE_SERIES")
                ?: System.getProperty("hongguo.probeSeries", "7705475195665910809")
        val episodeId =
            System.getenv("HONGGUO_PROBE_EPISODE")
                ?: System.getProperty("hongguo.probeEpisode", "7705475201248545816")

        val http =
            OkHttpClient.Builder()
                .connectTimeout(12, TimeUnit.SECONDS)
                .readTimeout(16, TimeUnit.SECONDS)
                .callTimeout(30, TimeUnit.SECONDS)
                .build()

        val seed = VendorConstants.device + mapOf("cdid" to UUID.randomUUID().toString())
        val body = DeviceRegister.payload(seed)
        val registerReq = Request.Builder().url(DeviceRegister.url())
        DeviceRegister.headers(body, seed).forEach { (k, v) -> registerReq.header(k, v) }
        registerReq.post(body.toRequestBody("application/octet-stream".toMediaType()))
        val registered =
            http.newCall(registerReq.build()).execute().use { response ->
                val text = response.body?.string().orEmpty()
                println("PROBE register http=${response.code} bytes=${text.length}")
                DeviceRegister.parse(text, response.headers("Set-Cookie"))
            }
        Assume.assumeTrue("device register required", registered != null)
        val identity =
            RegisteredCommentIdentity(
                deviceId = registered!!.deviceId,
                installId = registered.installId,
                cookies = registered.cookies,
            )

        val signer = Signer()
        var cursor = ""
        var pages = 0
        var withImages = 0
        var sampleThumb = ""
        var sampleFull = ""
        while (pages < 8) {
            pages++
            val payload = EpisodeComments.buildPayload(seriesId, episodeId, cursor)
            val root = postSigned(http, signer, episodeId, payload, identity)
            val page = EpisodeComments.parse(root, seriesId, episodeId, cursor)
            println(
                "PROBE page#$pages total=${page.total} items=${page.items.size} " +
                    "images=${page.items.count { it.images.isNotEmpty() }} hasMore=${page.hasMore}",
            )
            val rows = root.optJSONObject("data")?.optJSONArray("data_list")
            if (rows != null) {
                for (i in 0 until rows.length()) {
                    val content =
                        rows.optJSONObject(i)
                            ?.optJSONObject("comment")
                            ?.optJSONObject("common")
                            ?.optJSONObject("content")
                            ?: continue
                    val imageList = content.opt("image_data_list")
                    val text = content.optString("text")
                    val nonempty =
                        when (imageList) {
                            is org.json.JSONObject -> imageList.length() > 0
                            is org.json.JSONArray -> imageList.length() > 0
                            else -> false
                        }
                    if (!nonempty) continue
                    println(
                        "PROBE RAWIMG text=${text.take(40)} keys=${(imageList as? org.json.JSONObject)?.keys()?.asSequence()?.toList()} " +
                            "payload=${imageList.toString().take(800)}",
                    )
                    break
                }
            }
            for (item in page.items) {
                if (item.images.isEmpty()) continue
                withImages++
                if (sampleThumb.isEmpty()) {
                    sampleThumb = item.images.first().thumbUrl
                    sampleFull = item.images.first().fullUrl
                    println(
                        "PROBE IMAGE author=${item.author.take(24)} " +
                            "count=${item.images.size} thumb=${sampleThumb.take(120)} " +
                            "full=${sampleFull.take(120)}",
                    )
                }
            }
            if (!page.hasMore || page.nextCursor.isBlank()) break
            cursor = page.nextCursor
        }
        println("PROBE SUMMARY pages=$pages withImages=$withImages")
        assertTrue("parse should succeed", pages >= 1)
        // Soft: do not fail CI if this episode has no photos; dump is the value.
        if (withImages == 0) {
            println("PROBE NOTE no attached images in scanned pages for $seriesId/$episodeId")
        }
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
