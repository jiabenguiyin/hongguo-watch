package com.hongguo.watch.upstream

import com.hongguo.watch.data.VideoDetailParser
import com.hongguo.watch.data.reader.NovelCatalog
import com.hongguo.watch.data.reader.OfficialNovelReader
import com.hongguo.watch.data.reader.OfficialNovelTransport
import com.hongguo.watch.data.redfruit.RedfruitCloudLibrary
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.util.UUID
import java.util.concurrent.TimeUnit

/** Optional smoke test. Never log response bodies, request headers or device/account identifiers. */
class LiveReadingCatalogProbe {
    @Test fun readerCatalog() = runBlocking {
        assumeTrue(System.getenv("HG_READER_LIVE") == "1")
        val http = OkHttpClient.Builder().callTimeout(15, TimeUnit.SECONDS).build()
        val client = Signer()
        val seed = VendorConstants.device + mapOf("cdid" to UUID.randomUUID().toString())
        val payload = DeviceRegister.payload(seed)
        val registration = Request.Builder().url(DeviceRegister.url())
        DeviceRegister.headers(payload, seed).forEach { (key, value) -> registration.header(key, value) }
        registration.post(payload.toRequestBody("application/octet-stream".toMediaType()))
        val visitor = http.newCall(registration.build()).execute().use {
            requireNotNull(DeviceRegister.parse(it.body?.string().orEmpty(), it.headers("Set-Cookie")))
        }
        val identity = seed + mapOf("device_id" to visitor.deviceId, "iid" to visitor.installId)
        val cookieHeader = visitor.cookies.entries.joinToString("; ") { it.key + "=" + it.value }

        fun getJson(path: String, args: Map<String, String>, profile: Map<String, String> = identity): JSONObject {
            val signer = Signer(device = profile)
            val req = signer.sign("https://api5-normal-sinfonlinea.fqnovel.com$path", profile + args, identity = profile)
            val builder = Request.Builder().url(req.url).header("User-Agent", VendorConstants.VIDEO_UA)
            if (cookieHeader.isNotBlank()) builder.header("Cookie", cookieHeader)
            req.headers.forEach { (key, value) -> builder.header(key, value) }
            return http.newCall(builder.build()).execute().use { response ->
                check(response.isSuccessful)
                JSONObject(response.body?.string().orEmpty())
            }
        }

        fun postJson(path: String, body: JSONObject, profile: Map<String, String> = identity): JSONObject {
            val bytes = body.toString().toByteArray(Charsets.UTF_8)
            val signer = Signer(device = profile)
            val req = signer.sign("https://api5-normal-sinfonlinea.fqnovel.com$path", profile, body = bytes, identity = profile)
            val builder = Request.Builder().url(req.url).header("User-Agent", VendorConstants.VIDEO_UA)
            if (cookieHeader.isNotBlank()) builder.header("Cookie", cookieHeader)
            req.headers.forEach { (key, value) -> builder.header(key, value) }
            builder.post(bytes.toRequestBody("application/json; charset=utf-8".toMediaType()))
            return http.newCall(builder.build()).execute().use { response ->
                check(response.isSuccessful)
                JSONObject(response.body?.string().orEmpty())
            }
        }

        val catalog = NovelCatalog({ path, args -> getJson("/reading/bookapi/$path", args) }, { it })
        val officialReader = OfficialNovelReader(object : OfficialNovelTransport {
            override suspend fun deviceId() = visitor.deviceId
            override suspend fun userId() = "0"
            override suspend fun registerKey(body: JSONObject) = postJson("/reading/crypt/registerkey", body)
            override suspend fun fetchFullChapter(params: Map<String, String>) = getJson("/reading/reader/full/v", params)
        })

        // Also verify the 72232 Redfruit account profile works identically on /registerkey + /reader/full/v.
        val accountProfile = identity + RedfruitCloudLibrary.ACCOUNT_VERSION
        val accountVersionReader = OfficialNovelReader(object : OfficialNovelTransport {
            override suspend fun deviceId() = visitor.deviceId
            override suspend fun userId() = "0"
            override suspend fun registerKey(body: JSONObject) =
                postJson("/reading/crypt/registerkey", body, accountProfile)
            override suspend fun fetchFullChapter(params: Map<String, String>) =
                getJson("/reading/reader/full/v", params, accountProfile)
        })

        val books = catalog.list("", 0, "")
        val search = catalog.list("十日终焉", 0, "")
        println("reader feed count=" + books.books.size + " search count=" + search.books.size)
        check(books.books.isNotEmpty())
        val target = search.books.first { it.title == "十日终焉" }
        val dir = catalog.directory(target)
        println("reader catalog count=" + dir.chapters.size)
        check(dir.chapters.size > 200)

        val ch1 = officialReader.read(target.id, dir.chapters.first().id)
        val ch200 = officialReader.read(target.id, dir.chapters[199].id)
        val chLast = officialReader.read(target.id, dir.chapters.last().id)
        val ch200AccProfile = accountVersionReader.read(target.id, dir.chapters[199].id)
        for ((label, ch) in listOf("ch1" to ch1, "ch200" to ch200, "chLast" to chLast, "ch200_72232" to ch200AccProfile)) {
            println("official $label lines=${ch.paragraphs.lines().size} chars=${ch.paragraphs.length} preview=${ch.preview}")
            check(ch.paragraphs.length > 500)
            check(!ch.preview)
            check(ch.typeface == null)
            check(!ch.paragraphs.contains("<blk") && !ch.paragraphs.contains("<p ") && !ch.paragraphs.contains("<style"))
        }

        // The source novel has a different title from the adaptation. Only follow the publisher's ID.
        val sid = "7715787143934643262"
        val body = JSONObject().put("series_id", sid).put("biz_param", JSONObject()
            .put("caller_scene", "single_col").put("detail_page_version", 0).put("from_video_id", "")
            .put("need_all_video_definition", false).put("need_mp4_align", false)
            .put("source", 4).put("video_id_type", 1)).toString().toByteArray()
        val video = listOf("sinfonlinea", "hl", "lf", "sinfonlineb").firstNotNullOfOrNull { host ->
            val detail = client.sign("https://api5-normal-$host.fqnovel.com/novel/player/video_detail/v1/",
                identity, body = body)
            val request = Request.Builder().url(detail.url).header("User-Agent", VendorConstants.VIDEO_UA)
            detail.headers.forEach { (key, value) -> request.header(key, value) }
            http.newCall(request.post(body.toRequestBody("application/json; charset=utf-8".toMediaType())).build())
                .execute().use { response ->
                val parsed = runCatching { JSONObject(response.body?.string().orEmpty()) }.getOrNull() ?: return@use null
                if (parsed.optInt("code",-1)!=0) return@use null
                VideoDetailParser.parseSingle(parsed, sid)
            }
        } ?: error("文字原著样本没有详情")
        val original = requireNotNull(video.originalNovel)
        check(original.id == "7629730131036081176")
        val originalDir = catalog.directory(original)
        val origFirst = officialReader.read(original.id, originalDir.chapters.first().id)
        val origLast = officialReader.read(original.id, originalDir.chapters.last().id)
        println("official adaptation chapters=${originalDir.chapters.size} firstChars=${origFirst.paragraphs.length} lastChars=${origLast.paragraphs.length} firstPreview=${origFirst.preview} lastPreview=${origLast.preview}")
        check(origFirst.paragraphs.length > 500 && !origFirst.preview)
        check(origLast.paragraphs.length > 500 && !origLast.preview)
    }
}
