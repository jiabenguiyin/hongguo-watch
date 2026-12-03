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
 * Global empty-upstream diag for detail pages.
 *
 * `HONGGUO_LIVE_PROBE=1 ./gradlew :app:testDebugUnitTest --tests '*.LiveEmptyUpstreamDiagProbe'`
 */
class LiveEmptyUpstreamDiagProbe {
    private val http = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .callTimeout(40, TimeUnit.SECONDS)
        .build()
    private val signer = Signer()

    private val seriesIds = listOf(
        // user report / search hit（乱世边军：儒骨人屠）
        "7702682740923042841",
        // known prior live-probe series（灵葫仙缘）
        "7703596559572667454",
        // prior collect-count probe series
        "7669722675098438681",
    )
    private val episodeId = "7703596567508290584" // 灵葫 ep4

    private val detailHosts = listOf(
        "api5-normal-sinfonlineb.fqnovel.com",
        "api5-normal-sinfonlinea.fqnovel.com",
        "api5-normal-hl.fqnovel.com",
        "api5-normal-lf.fqnovel.com",
        "api5-normal-sinfonlinec.fqnovel.com",
        "reading.snssdk.com",
    )

    @Test
    fun diagnoseGlobalEmptyDetail() {
        val enabled =
            System.getenv("HONGGUO_LIVE_PROBE") == "1" ||
                System.getProperty("hongguo.liveProbe") == "1"
        Assume.assumeTrue("Set HONGGUO_LIVE_PROBE=1", enabled)

        val seed = VendorConstants.device + mapOf("cdid" to UUID.randomUUID().toString())
        val registerBody = DeviceRegister.payload(seed)
        val registerReq = Request.Builder().url(DeviceRegister.url())
        DeviceRegister.headers(registerBody, seed).forEach { (k, v) -> registerReq.header(k, v) }
        registerReq.post(registerBody.toRequestBody("application/octet-stream".toMediaType()))

        val registered = http.newCall(registerReq.build()).execute().use { response ->
            val text = response.body?.string().orEmpty()
            println("PROBE register http=${response.code} bytes=${text.length} setCookie=${response.headers("Set-Cookie").size}")
            DeviceRegister.parse(text, response.headers("Set-Cookie"))
        }
        requireNotNull(registered) { "device_register failed" }
        println(
            "PROBE register OK device_id=${registered.deviceId} iid=${registered.installId} " +
                "cookies=${registered.cookies.keys.sorted()}",
        )

        val identity = VendorConstants.device.toMutableMap()
        identity["device_id"] = registered.deviceId
        identity["iid"] = registered.installId
        identity["cdid"] = seed.getValue("cdid")
        val cookies = registered.cookies

        probeSearch(identity, cookies, "乱世邀军：儒骨人屠")
        probeSearch(identity, cookies, "灵葫仙缘")
        probeHomeTab(identity, cookies)
        probeRank(identity, cookies)

        for (sid in seriesIds) {
            for (host in detailHosts) {
                probeDetail(identity, cookies, sid, host, withCookies = true, v5 = false)
            }
            // watch AppSourceClient.execute does NOT attach register cookies for detail
            probeDetail(
                identity,
                emptyMap(),
                sid,
                "api5-normal-sinfonlineb.fqnovel.com",
                withCookies = false,
                v5 = false,
            )
        }

        // Contrast: detail currently uses Signer(mobileV5=false); playback uses V5.
        val sid = seriesIds.first()
        probeDetail(
            identity,
            cookies,
            sid,
            "api5-normal-sinfonlineb.fqnovel.com",
            withCookies = true,
            v5 = true,
        )
        probeDetail(
            identity,
            cookies,
            sid,
            "api5-normal-sinfonlinea.fqnovel.com",
            withCookies = true,
            v5 = true,
        )
        probeDetail(
            identity,
            cookies,
            sid,
            "reading.snssdk.com",
            withCookies = true,
            v5 = true,
        )


        probeBookapiAlts(identity, cookies, seriesIds.first())
        probePlayback(identity, cookies)
        println("PROBE done")
    }

    private fun probeSearch(
        identity: Map<String, String>,
        cookies: Map<String, String>,
        query: String,
    ) {
        val values = identity.toMutableMap()
        for (k in listOf("version_code", "manifest_version_code", "update_version_code", "pv_player")) {
            values[k] = "72232"
        }
        values["version_name"] = "7.2.2.32"
        values.putAll(
            mapOf(
                "query" to query,
                "count" to "10",
                "offset" to "0",
                "tab_type" to "11",
                "bookshelf_search_plan" to "4",
                "use_correct" to "true",
                "user_is_login" to "0",
            ),
        )
        val signed = signer.sign(
            "https://api5-normal-sinfonlinea.fqnovel.com/reading/bookapi/search/tab/v",
            values,
        )
        call("search[$query]", signed, cookies, method = "GET")
    }

    private fun probeHomeTab(identity: Map<String, String>, cookies: Map<String, String>) {
        val values = identity.toMutableMap()
        values.putAll(
            mapOf(
                "tab_type" to "3",
                "offset" to "0",
                "limit" to "10",
            ),
        )
        val signed = signer.sign(
            "https://api5-normal-sinfonlinea.fqnovel.com/reading/bookapi/bookmall/tab/v1/",
            values,
        )
        call("home-tab", signed, cookies, method = "GET")
    }

    private fun probeRank(identity: Map<String, String>, cookies: Map<String, String>) {
        val values = identity.toMutableMap()
        values.putAll(
            mapOf(
                "cell_id" to "7470092475068071998",
                "offset" to "0",
                "limit" to "10",
                "selected_items" to "genre:all,category_dim_theme:ranklist_hot_play_sc",
            ),
        )
        for (path in listOf(
            "/reading/bookapi/bookmall/cell/change/v",
            "/reading/bookapi/bookmall/cell/change/v1/",
        )) {
            val signed = signer.sign("https://api5-normal-sinfonlinea.fqnovel.com$path", values)
            call("rank$path", signed, cookies, method = "GET")
        }
    }

    private fun probeDetail(
        identity: Map<String, String>,
        cookies: Map<String, String>,
        seriesId: String,
        host: String,
        withCookies: Boolean,
        v5: Boolean,
    ) {
        val body = JSONObject()
            .put(
                "biz_param",
                JSONObject()
                    .put("detail_page_version", 0)
                    .put("disable_digg_stat", false)
                    .put("need_all_video_definition", false)
                    .put("need_mp4_align", false)
                    .put("source", 7)
                    .put("use_os_player", false)
                    .put("use_server_dns", false),
            )
            .put("dr_scene", "preload")
            .put("series_id", seriesId)
            .toString()
            .toByteArray(Charsets.UTF_8)
        val active = if (v5) Signer(mobileV5 = true) else signer
        val signed = active.sign(
            "https://$host/novel/player/multi_video_detail/preload/v1",
            identity,
            body = body,
        )
        val tag = "detail host=$host series=$seriesId cookies=$withCookies v5=$v5"
        call(tag, signed, if (withCookies) cookies else emptyMap(), method = "POST", body = body)
    }


    private fun probeBookapiAlts(
        identity: Map<String, String>,
        cookies: Map<String, String>,
        seriesId: String,
    ) {
        val values = identity.toMutableMap()
        values["book_id"] = seriesId
        values["series_id"] = seriesId
        val signed = signer.sign(
            "https://api5-normal-sinfonlinea.fqnovel.com/reading/bookapi/multi-detail/v1/",
            values,
        )
        http.newCall(Request.Builder().url(signed.url).also { b ->
            signed.headers.forEach { (k, v) -> b.header(k, v) }
            cookies.forEach { (k, v) -> b.addHeader("Cookie", "$k=$v") }
            b.header("User-Agent", VendorConstants.VIDEO_UA).get()
        }.build()).execute().use { response ->
            val text = response.body?.string().orEmpty()
            println("PROBE bookapi-multi-detail series=$seriesId http=${response.code} bytes=${text.length}")
            if (text.isNotBlank() && text.trimStart().startsWith("{")) {
                val root = JSONObject(text)
                val data = root.optJSONArray("data")
                println("PROBE bookapi-multi-detail dataLen=${data?.length() ?: -1}")
                val first = data?.optJSONObject(0)
                if (first != null) {
                    val keys = first.keys().asSequence().toList().sorted()
                    println("PROBE bookapi-multi-detail[0] keys=$keys")
                    for (k in listOf("book_id","series_id","book_name","title","chapter_number","serial_count","episode_cnt","audio_thumb_uri","thumb_url","video_url")) {
                        if (first.has(k)) println("PROBE bookapi-multi-detail[0].$k=${first.opt(k)}")
                    }
                    // nested video-ish
                    for (k in keys) {
                        val lk = k.lowercase()
                        if (lk.contains("video") || lk.contains("episode") || lk.contains("chapter") || lk.contains("serial") || lk.contains("catalog") || lk.contains("directory") || lk.contains("item")) {
                            println("PROBE bookapi-multi-detail[0].$k=${first.opt(k).toString().take(200)}")
                        }
                    }
                }
            }
        }
        for (path in listOf(
            "/reading/bookapi/directory/all_items/v/",
            "/reading/bookapi/book/detail/v/",
            "/reading/bookapi/novel/book/detail/v/",
        )) {
            val signedAlt = signer.sign("https://api5-normal-sinfonlinea.fqnovel.com$path", values)
            http.newCall(Request.Builder().url(signedAlt.url).also { b ->
                signedAlt.headers.forEach { (k, v) -> b.header(k, v) }
                cookies.forEach { (k, v) -> b.addHeader("Cookie", "$k=$v") }
                b.header("User-Agent", VendorConstants.VIDEO_UA).get()
            }.build()).execute().use { response ->
                val text = response.body?.string().orEmpty()
                println("PROBE bookapi-alt$path series=$seriesId http=${response.code} bytes=${text.length}")
                if (text.isNotBlank() && text.trimStart().startsWith("{")) {
                    val root = JSONObject(text)
                    val data = root.optJSONObject("data")
                    val items = data?.optJSONArray("item_list")
                    val itemData = data?.optJSONArray("item_data_list")
                    val catalog = data?.optJSONArray("catalog_data")
                    println(
                        "PROBE bookapi-alt$path item_list=${items?.length() ?: -1} " +
                            "item_data_list=${itemData?.length() ?: -1} catalog_data=${catalog?.length() ?: -1} " +
                            "dataKeys=${data?.keys()?.asSequence()?.toList()?.sorted()}",
                    )
                    val sample = itemData?.optJSONObject(0) ?: catalog?.optJSONObject(0)
                    if (sample != null) {
                        println("PROBE bookapi-alt$path sample0 keys=${sample.keys().asSequence().toList().sorted()}")
                        for (k in listOf("item_id", "vid", "chapter_id", "title", "order", "index", "item_type")) {
                            if (sample.has(k)) println("PROBE bookapi-alt$path sample0.$k=${sample.opt(k)}")
                        }
                    }
                    val book = data?.optJSONObject("book_info")
                    if (book != null) {
                        println("PROBE bookapi-alt$path book_info keys sample video/episode=" + book.keys().asSequence().filter { k ->
                            val lk = k.lowercase()
                            lk.contains("video") || lk.contains("episode") || lk.contains("serial") || lk.contains("chapter") || lk.contains("cnt")
                        }.sorted().toList())
                    }
                } else {
                    println("PROBE bookapi-alt$path preview=${text.take(80)}")
                }
            }
        }
    }

    private fun probePlayback(identity: Map<String, String>, cookies: Map<String, String>) {
        println("PROBE playback episode=$episodeId metasec=${MetaSecPlayback.isAvailable()}")
        try {
            RequestScope.withDeadline(System.nanoTime() + TimeUnit.SECONDS.toNanos(32)) {
                val ladder = MobilePlayback.ladder(
                    episodeId,
                    identity,
                    http,
                    MobilePlayback.signer,
                    System.currentTimeMillis(),
                    registerCookies = cookies,
                    onAttempt = { a ->
                        println(
                            "PROBE playback attempt route=${a.route} outcome=${a.outcome} " +
                                "code=${a.code} elapsedMs=${a.elapsedMs} modelIssue=${a.modelIssue}",
                        )
                    },
                    onRoute = { tag -> println("PROBE playback success_route=$tag") },
                )
                println(
                    "PROBE playback OK renditions=${ladder.renditions.size} " +
                        "qualities=${ladder.offeredQualities()}",
                )
            }
        } catch (e: Exception) {
            println("PROBE playback FAIL ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    private fun call(
        tag: String,
        signed: Signer.Request,
        cookies: Map<String, String>,
        method: String,
        body: ByteArray? = signed.body,
    ) {
        val req = Request.Builder().url(signed.url)
        signed.headers.forEach { (k, v) -> req.header(k, v) }
        cookies.forEach { (k, v) -> req.addHeader("Cookie", "$k=$v") }
        req.header("User-Agent", VendorConstants.VIDEO_UA)
        when (method) {
            "GET" -> req.get()
            else -> req.post(
                (body ?: ByteArray(0)).toRequestBody("application/json; charset=utf-8".toMediaType()),
            )
        }
        try {
            http.newCall(req.build()).execute().use { response ->
                val text = response.body?.string().orEmpty()
                val preview = text.take(120).replace('\n', ' ')
                val code = runCatching { JSONObject(text).optInt("code", -999) }.getOrDefault(-999)
                val msg = runCatching { JSONObject(text).optString("message") }.getOrDefault("")
                println(
                    "PROBE $tag http=${response.code} bytes=${text.length} " +
                        "jsonCode=$code message=$msg preview=$preview",
                )
            }
        } catch (e: Exception) {
            println("PROBE $tag FAIL ${e.javaClass.simpleName}: ${e.message}")
        }
    }
}
