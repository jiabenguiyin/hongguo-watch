package com.hongguo.watch.upstream

import java.util.UUID
import java.util.concurrent.TimeUnit
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import org.junit.Assume
import org.junit.Test

/**
 * Live：整剧剧评 contour 冒烟（默认跳过）。
 *
 * `HONGGUO_LIVE_PROBE=1 ./gradlew :app:testDebugUnitTest --tests '*.LiveSeriesReviewsProbe'`
 */
class LiveSeriesReviewsProbe {
    @Test
    fun seriesReviewContourSmoke() {
        val enabled =
            System.getenv("HONGGUO_LIVE_PROBE") == "1" ||
                System.getProperty("hongguo.liveProbe") == "1"
        Assume.assumeTrue("Set HONGGUO_LIVE_PROBE=1 to probe series reviews", enabled)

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
                DeviceRegister.parse(response.body?.string().orEmpty(), response.headers("Set-Cookie"))
            }
        Assume.assumeTrue(registered != null)
        val identity =
            RegisteredCommentIdentity(
                deviceId = registered!!.deviceId,
                installId = registered.installId,
                cookies = registered.cookies,
            )
        val seriesId = "7705475195665910809"
        val payload = SeriesReviews.buildPayload(seriesId)
        val bytes = payload.toString().toByteArray(Charsets.UTF_8)
        val values = VendorConstants.device.toMutableMap()
        for (k in listOf("version_code", "manifest_version_code", "update_version_code", "pv_player")) {
            values[k] = identity.versionCode
        }
        values["version_name"] = identity.versionName
        values["device_id"] = identity.deviceId
        values["iid"] = identity.installId
        values["cdid"] = UUID.randomUUID().toString()
        val signer = Signer()
        val signed =
            signer.sign(
                "https://api5-normal-sinfonlineb.fqnovel.com/novel/commentapi/comment/list/$seriesId/v1/",
                values,
                body = bytes,
                identity = values,
            )
        val builder =
            Request.Builder()
                .url(signed.url)
                .header("Accept", "application/json")
                .header("Comment-Source", SeriesReviews.COMMENT_SOURCE.toString())
                .header("Server-Channel", SeriesReviews.SERVER_CHANNEL.toString())
        signed.headers.forEach { (k, v) -> builder.header(k, v) }
        if (identity.cookies.isNotEmpty()) {
            builder.header(
                "Cookie",
                identity.cookies.entries.joinToString("; ") { "${it.key}=${it.value}" },
            )
        }
        builder.post(bytes.toRequestBody("application/json; charset=utf-8".toMediaType()))
        val root =
            http.newCall(builder.build()).execute().use { response ->
                JSONObject(response.body?.string().orEmpty())
            }
        val page = SeriesReviews.parse(root, seriesId, "")
        println(
            "PROBE seriesReviews code=${root.optInt("code")} total=${page.total} " +
                "items=${page.items.size} hasMore=${page.hasMore}",
        )
    }
}
