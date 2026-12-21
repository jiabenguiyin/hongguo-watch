package com.hongguo.watch.upstream

import com.hongguo.watch.data.RankFeed
import com.hongguo.watch.data.RankUnavailable
import com.hongguo.watch.data.model.CatalogPage
import com.hongguo.watch.data.model.RankCatalog
import com.hongguo.watch.data.model.RankQuery
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.UUID
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.delay
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.util.concurrent.TimeUnit

/** Optional smoke test. Never log response bodies, request headers or device/account identifiers. */
class LiveRankCatalogProbe {
    @Test fun ranking() = runBlocking {
        assumeTrue(System.getenv("HG_RANK_LIVE") == "1")
        val http = OkHttpClient.Builder().callTimeout(12, TimeUnit.SECONDS).build()
        val client = Signer()
        val seed = VendorConstants.device + mapOf("cdid" to UUID.randomUUID().toString())
        val payload = DeviceRegister.payload(seed)
        val registration = Request.Builder().url(DeviceRegister.url())
        DeviceRegister.headers(payload, seed).forEach { (key, value) -> registration.header(key, value) }
        registration.post(payload.toRequestBody("application/octet-stream".toMediaType()))
        val visitor = http.newCall(registration.build()).execute().use {
            requireNotNull(DeviceRegister.parse(it.body?.string().orEmpty(), it.headers("Set-Cookie")))
        }
        val normal = seed + mapOf("device_id" to visitor.deviceId, "iid" to visitor.installId)
        fun get(q: RankQuery, prev: CatalogPage? = null): CatalogPage {
            val offset = prev?.nextOffset ?: 0
            val session = prev?.sessionId.orEmpty()
            val version = prev?.rankPage?.version.orEmpty()
            val args = RankFeed.arguments(q, offset, session, version)
            for (path in listOf(RankFeed.PATH, RankFeed.ALTERNATE_PATH)) {
                val req = client.sign("https://api5-normal-sinfonlinea.fqnovel.com" + path, normal + args)
                val builder = Request.Builder().url(req.url).header("User-Agent", VendorConstants.VIDEO_UA)
                    .header("Accept-Language", "zh-CN,zh;q=0.9")
                req.headers.forEach { (k,v) -> builder.header(k,v) }
                val data = http.newCall(builder.build()).execute().use {
                    check(it.isSuccessful)
                    val root = JSONObject(it.body!!.string())
                    check(root.optInt("code", -1) == 0)
                    root.getJSONObject("data")
                }
                try {
                    return RankFeed.parse(data, q, (prev?.page ?: 0) + 1, offset, session, version)
                } catch (e: RankUnavailable) {
                    if (path == RankFeed.ALTERNATE_PATH) throw e
                }
            }
            error("Missing rank")
        }
        val first = get(RankQuery())
        val live = requireNotNull(first.rankPage?.catalog)
        val catalog = live
        check(catalog.groups.size >= 5 && catalog.groups.sumOf { it.boards.size } >= 29)
        val missing = mutableListOf<String>()
        var checked = 0
        println("RANK directory " + live.groups.joinToString { it.id + "=" + it.boards.size })
        for (group in catalog.groups) {
            for (board in group.boards) {
                val query = RankQuery(group.id, board.id)
                delay(450)
                try {
                    val page = if (query == RankQuery()) first else get(query)
                    val resolved = requireNotNull(page.rankPage).query
                    check(resolved.board == query.board && resolved.group == query.group)
                    val entries = page.items
                    check(entries.isNotEmpty()) { "empty" }
                    check(entries.distinctBy { it.id }.size == entries.size)
                    if (query.isReservation) check(entries.any { it.rankReservation != null })
                    println("RANK " + board.id + " " + entries.size + " " + resolved.period +
                        " metrics=" + entries.count { it.rankMetric.isNotEmpty() })
                    checked++
                } catch (e: Exception) {
                    println("RANK failed " + board.id + " " + e.javaClass.simpleName)
                    missing += board.id
                }
            }
        }
        val followed = RankQuery("all", "ranklist_followed")
        val periods = requireNotNull(catalog.board(followed)).periods.flatMap { it.options }
        val earlier = periods.filter { it.id != "date_all" }.getOrNull(1) ?: error("no month")
        val historic = get(followed.copy(period = earlier.id))
        check(historic.rankPage?.query?.period == earlier.id && historic.items.isNotEmpty())
        val next = get(requireNotNull(historic.rankPage).query, historic)
        check(next.nextOffset > historic.nextOffset && next.items.any { item -> historic.items.none { it.id == item.id } })
        println("RANK paging " + earlier.id + " " + historic.nextOffset + " -> " + next.nextOffset)
        val allTime = get(followed.copy(period = "date_all"))
        check(allTime.items.isNotEmpty() && allTime.rankPage?.query?.period == "date_all")
        val filter = get(RankQuery(filter = "gender_female"))
        check(filter.items.isNotEmpty() && filter.rankPage?.query?.filter == "gender_female")
        val comicHot = RankQuery("comic_series_rank", "comic_series_hot_play")
        val style = catalog.board(comicHot)?.filters?.firstOrNull { it.key == "painting_style" }
            ?.options?.firstOrNull()?.id
        if (style != null) {
            val result = get(comicHot.copy(filter = style))
            check(result.items.isNotEmpty() && result.rankPage?.query?.filter == style)
        }
        println("RANK passed " + checked + " failed " + missing.size)
        check(missing.isEmpty()) { "Failed ranks: " + missing.joinToString() }
    }
}
