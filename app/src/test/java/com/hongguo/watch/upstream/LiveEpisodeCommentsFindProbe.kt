package com.hongguo.watch.upstream

import java.util.UUID
import java.util.concurrent.TimeUnit
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Test

/**
 * Live hunt：推荐流取剧 → 详情取分集 → `comment_source=4` 直到找到非空评论页。
 *
 * `HONGGUO_LIVE_PROBE=1 ./gradlew :app:testDebugUnitTest --tests '*.LiveEpisodeCommentsFindProbe'`
 */
class LiveEpisodeCommentsFindProbe {
    @Test
    fun findsNonEmptyEpisodeComments() {
        val enabled =
            System.getenv("HONGGUO_LIVE_PROBE") == "1" ||
                System.getProperty("hongguo.liveProbe") == "1"
        Assume.assumeTrue("Set HONGGUO_LIVE_PROBE=1 to hunt non-empty comments", enabled)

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
        println("PROBE register OK device_id=${identity.deviceId}")

        val signer = Signer()
        val values = identityQuery(seed, identity)
        val seriesIds = fetchRecommendSeries(http, signer, values).distinct().take(12)
        println("PROBE recommend series=${seriesIds.size} sample=${seriesIds.take(3)}")
        Assume.assumeTrue("need recommend series", seriesIds.isNotEmpty())

        var found: EpisodeCommentPage? = null
        var tried = 0
        outer@ for (seriesId in seriesIds) {
            val episodes = fetchEpisodeIds(http, signer, values, seriesId).take(4)
            println("PROBE series=$seriesId episodes=${episodes.size}")
            for (episodeId in episodes) {
                tried++
                val page =
                    try {
                        readComments(http, signer, identity, seriesId, episodeId)
                    } catch (e: Exception) {
                        println(
                            "PROBE miss series=$seriesId episode=$episodeId " +
                                "${e.javaClass.simpleName}: ${e.message}",
                        )
                        continue
                    }
                println(
                    "PROBE try#$tried series=$seriesId episode=$episodeId " +
                        "total=${page.total} items=${page.items.size} hasMore=${page.hasMore}",
                )
                if (page.items.isNotEmpty()) {
                    found = page
                    break@outer
                }
            }
        }

        assertTrue(
            "expected at least one non-empty comment page after $tried tries",
            found != null && found!!.items.isNotEmpty(),
        )
        val page = found!!
        val sample = page.items.first()
        println(
            "PROBE FOUND series=${page.seriesId} episode=${page.episodeId} " +
                "total=${page.total} items=${page.items.size} " +
                "author=${sample.author.take(32)} text=${sample.content.take(80)} " +
                "created=${sample.createdEpochSec}",
        )
        // Write IDs for emulator smoke
        val out = java.io.File("/tmp/comments-live-found.json")
        out.writeText(
            JSONObject()
                .put("seriesId", page.seriesId)
                .put("episodeId", page.episodeId)
                .put("total", page.total)
                .put("items", page.items.size)
                .put("author", sample.author)
                .put("text", sample.content.take(120))
                .toString(2),
        )
        println("PROBE wrote ${out.absolutePath}")
    }

    private fun identityQuery(
        seed: Map<String, String>,
        identity: RegisteredCommentIdentity,
    ): MutableMap<String, String> {
        val values = seed.toMutableMap()
        for (k in listOf("version_code", "manifest_version_code", "update_version_code", "pv_player")) {
            values[k] = identity.versionCode
        }
        values["version_name"] = identity.versionName
        values["device_id"] = identity.deviceId
        values["iid"] = identity.installId
        return values
    }

    private fun fetchRecommendSeries(
        http: OkHttpClient,
        signer: Signer,
        values: MutableMap<String, String>,
    ): List<String> {
        val q = values.toMutableMap()
        for (k in listOf("version_code", "manifest_version_code", "update_version_code", "pv_player")) {
            q[k] = "73532"
        }
        q["version_name"] = "7.3.5.32"
        q.putAll(
            mapOf(
                "tab_type" to "16",
                "bottom_tab_type" to "7",
                "offset" to "0",
                "limit" to "12",
                "session_id" to "",
            ),
        )
        val signed =
            signer.sign(
                "https://api5-normal-sinfonlinea.fqnovel.com/reading/bookapi/bookmall/tab/v1/",
                q,
            )
        val root = JSONObject(execute(http, signed, cookies = emptyMap()))
        val ids = mutableListOf<String>()
        val tab =
            root.optJSONObject("data")?.optJSONArray("tab_item") ?: return emptyList()
        for (i in 0 until tab.length()) {
            val cells = tab.optJSONObject(i)?.optJSONArray("cell_data") ?: continue
            for (j in 0 until cells.length()) {
                val inner = cells.optJSONObject(j)?.optJSONArray("cell_data") ?: continue
                for (k in 0 until inner.length()) {
                    val videos = inner.optJSONObject(k)?.optJSONArray("video_data") ?: continue
                    for (v in 0 until videos.length()) {
                        val detail =
                            videos.optJSONObject(v)?.optJSONObject("video_detail")
                                ?: videos.optJSONObject(v)
                        val id =
                            detail?.optString("book_id").orEmpty()
                                .ifBlank { detail?.optString("series_id").orEmpty() }
                        if (id.matches(Regex("^[1-9][0-9]{5,29}$"))) ids += id
                    }
                }
            }
        }
        return ids
    }

    private fun fetchEpisodeIds(
        http: OkHttpClient,
        signer: Signer,
        values: MutableMap<String, String>,
        seriesId: String,
    ): List<String> {
        // Prefer directory/all_items which is lighter
        val q = values.toMutableMap()
        q["book_id"] = seriesId
        q["item_count"] = "20"
        q["offset"] = "0"
        val signed =
            signer.sign(
                "https://api5-normal-sinfonlinea.fqnovel.com/reading/bookapi/directory/all_items/v/",
                q,
            )
        val text =
            try {
                execute(http, signed, cookies = emptyMap())
            } catch (_: Exception) {
                return emptyList()
            }
        val root = JSONObject(text)
        val list =
            root.optJSONObject("data")?.optJSONArray("item_data_list")
                ?: root.optJSONObject("data")?.optJSONArray("item_list")
                ?: JSONArray()
        val ids = mutableListOf<String>()
        for (i in 0 until minOf(list.length(), 30)) {
            val row = list.optJSONObject(i) ?: continue
            val id =
                row.optString("item_id").ifBlank { row.optString("video_id") }
                    .ifBlank { row.optString("episode_id") }
            if (id.matches(Regex("^[1-9][0-9]{5,29}$"))) ids += id
        }
        return ids
    }

    private fun readComments(
        http: OkHttpClient,
        signer: Signer,
        identity: RegisteredCommentIdentity,
        seriesId: String,
        episodeId: String,
    ): EpisodeCommentPage {
        val payload = EpisodeComments.buildPayload(seriesId, episodeId, "")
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
        val root =
            http.newCall(builder.build()).execute().use { response ->
                val text = response.body?.string().orEmpty()
                require(response.isSuccessful) { "HTTP ${response.code}" }
                JSONObject(text)
            }
        return EpisodeComments.parse(root, seriesId, episodeId, "")
    }

    private fun execute(
        http: OkHttpClient,
        signed: Signer.Request,
        cookies: Map<String, String>,
    ): String {
        val builder = Request.Builder().url(signed.url).get()
        signed.headers.forEach { (k, v) -> builder.header(k, v) }
        if (cookies.isNotEmpty()) {
            builder.header("Cookie", cookies.entries.joinToString("; ") { "${it.key}=${it.value}" })
        }
        return http.newCall(builder.build()).execute().use { response ->
            val text = response.body?.string().orEmpty()
            require(response.isSuccessful) { "HTTP ${response.code}" }
            text
        }
    }
}
