package com.hongguo.watch.upstream

import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPOutputStream
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import org.junit.Assume
import org.junit.Test

/**
 * Live A/B against the current-app protocol: 7.4.7.32, flat single-episode
 * video_model/v1, in addition to the legacy 0.16.14 batch routes.
 */
class LiveCurrentAppProbe {
    private val http = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(12, TimeUnit.SECONDS)
        .callTimeout(25, TimeUnit.SECONDS)
        .build()

    @Test
    fun probeCurrentAppProtocol() {
        val enabled = System.getenv("HONGGUO_LIVE_PROBE") == "1" ||
            System.getProperty("hongguo.liveProbe") == "1"
        Assume.assumeTrue("Set HONGGUO_LIVE_PROBE=1", enabled)

        val cdid = UUID.randomUUID().toString()
        val seed = VendorConstants.device + mapOf("cdid" to cdid)
        val registerBody = DeviceRegister.payload(seed)
        val registerReq = Request.Builder().url(DeviceRegister.url())
        DeviceRegister.headers(registerBody, seed).forEach { (k, v) -> registerReq.header(k, v) }
        registerReq.post(registerBody.toRequestBody("application/octet-stream".toMediaType()))
        val registered = http.newCall(registerReq.build()).execute().use { response ->
            val text = response.body?.string().orEmpty()
            println("PROBE current register http=${response.code} bytes=${text.length}")
            DeviceRegister.parse(text, response.headers("Set-Cookie"))
        }
        requireNotNull(registered) { "device_register failed" }

        val device = VendorConstants.device + mapOf(
            "device_id" to registered.deviceId,
            "iid" to registered.installId,
            "cdid" to cdid,
        )
        val cookies = registered.cookies
        val episodeIds = (System.getenv("HONGGUO_PROBE_EPISODE") ?: "7675413202804411416")
            .split(',').map { it.trim() }.filter { it.isNotEmpty() }

        for (episode in episodeIds) {
            println("PROBE current episode=$episode field21=${V5Constants.field21} version=74932")
            for (host in listOf(
                "reading.snssdk.com",
                "api5-normal-sinfonlinea.fqnovel.com",
                "api5-normal-sinfonlineb.fqnovel.com",
                "api5-normal-hl.fqnovel.com",
                "api5-normal-lf.fqnovel.com",
            )) {
                probePost(episode, host, device, cookies, payloadCurrent(episode), "new-dl4-src4")
                probePost(episode, host, device, emptyMap(), payloadCurrent(episode), "new-dl4-src4-nocookie")
            }
            for (host in listOf(
                "reading.snssdk.com",
                "api5-normal-sinfonlineb.fqnovel.com",
                "api5-normal-hl.fqnovel.com",
            )) {
                probeTab(episode, host, device, cookies)
                probeTab(episode, host, device, emptyMap())
            }
        }
        println("PROBE current done")
    }

    private fun query(device: Map<String, String>): LinkedHashMap<String, String> = linkedMapOf(
        "aid" to "8662",
        "app_name" to "novelread",
        "version_code" to "74932",
        "version_name" to "7.4.9.32",
        "update_version_code" to "74932",
        "manifest_version_code" to "74932",
        "os" to "android",
        "ssmix" to "a",
        "channel" to "update_64",
        "device_platform" to "android",
        "device_type" to "25053RT47C",
        "device_brand" to "Redmi",
        "os_version" to "16",
        "os_api" to "36",
        "ac" to "wifi",
        "language" to "zh",
        "host_abi" to "arm64-v8a",
        "iid" to device.getValue("iid"),
        "cdid" to device.getValue("cdid"),
        "device_id" to device.getValue("device_id"),
    )

    private fun payloadCurrent(episode: String): ByteArray {
        val payload = JSONObject()
            .put("video_id", episode)
            .put("video_id_type", 0)
            .put("device_level", 4)
            .put("need_all_video_definition", true)
            .put("need_mp4_align", false)
            .put("use_os_player", false)
            .put("video_platform", 1024)
            .put("source", 4)
            .put("from_video_id", "")
        val output = ByteArrayOutputStream()
        GZIPOutputStream(output).use { it.write(payload.toString().toByteArray(Charsets.UTF_8)) }
        return output.toByteArray()
    }

    private fun probePost(
        episode: String,
        host: String,
        device: Map<String, String>,
        cookies: Map<String, String>,
        body: ByteArray,
        label: String,
    ) {
        val values = query(device)
        val base = "https://$host/novel/player/video_model/v1/"
        val signed = Signer(mobileV5 = true).signPlayback(base, values, body, System.currentTimeMillis())
        val builder = Request.Builder().url(signed.url)
            .header("Accept", "application/json")
            .header("Content-Encoding", "gzip")
        signed.headers.forEach { (k, v) -> builder.header(k, v) }
        if (cookies.isNotEmpty()) {
            builder.header("Cookie", cookies.entries.joinToString("; ") { "${it.key}=${it.value}" })
            cookies["store-region"]?.let { builder.header("x-tt-store-region", it) }
        }
        builder.post(body.toRequestBody("application/json; charset=utf-8".toMediaType()))
        execute("POST [$label] episode=$episode host=$host", builder)
    }

    private fun probeTab(
        episode: String,
        host: String,
        device: Map<String, String>,
        cookies: Map<String, String>,
    ) {
        val values = query(device) + linkedMapOf(
            "video_id" to episode,
            "video_id_type" to "0",
            "device_level" to "1",
            "need_all_video_definition" to "1",
            "need_mp4_align" to "0",
            "use_os_player" to "0",
            "video_platform" to "1024",
            "source" to "0",
            "from_video_id" to "",
        )
        val base = "https://$host/reading/bookapi/video_tab/multi_video_model/v1/"
        val signed = Signer(mobileV5 = true).signPlayback(base, values, ByteArray(0), System.currentTimeMillis())
        val builder = Request.Builder().url(signed.url)
            .header("Accept", "application/json; charset=utf-8")
            .header("Accept-Language", "zh-CN,zh;q=0.9")
        signed.headers.forEach { (k, v) -> builder.header(k, v) }
        builder.removeHeader("x-ss-stub")
        builder.removeHeader("Content-Type")
        builder.removeHeader("Content-Encoding")
        if (cookies.isNotEmpty()) {
            builder.header("Cookie", cookies.entries.joinToString("; ") { "${it.key}=${it.value}" })
        }
        builder.get()
        execute("GET video_tab episode=$episode host=$host cookies=${cookies.isNotEmpty()}", builder)
    }

    private fun execute(label: String, builder: Request.Builder) {
        try {
            http.newCall(builder.build()).execute().use { response ->
                val bytes = response.body?.bytes() ?: ByteArray(0)
                val text = String(bytes, Charsets.UTF_8)
                val code = runCatching { JSONObject(text as String).optInt("code", -999) }.getOrDefault(-999)
                val msg = runCatching { JSONObject(text as String).optString("message") }.getOrDefault("")
                val preview = text.take(100).replace('\n', ' ')
                println("PROBE $label http=${response.code} bytes=${bytes.size} jsonCode=$code msg=$msg preview=$preview")
            }
        } catch (e: Exception) {
            println("PROBE $label FAIL ${e.javaClass.simpleName}: ${e.message}")
        }
    }
}
