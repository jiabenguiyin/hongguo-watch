// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.data

import android.util.Log
import com.hongguo.watch.BuildConfig
import com.hongguo.watch.player.PlayerDiagLog
import com.hongguo.watch.upstream.EmptyPlaybackResponseException
import com.hongguo.watch.upstream.PlaybackSourceException
import com.hongguo.watch.upstream.UpstreamRollout
import com.hongguo.watch.upstream.UpstreamRoutes
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.ConnectionPool
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject

/** 匿名接口健康事件；绝不包含 URL query、标题、剧集 ID、账号、Cookie 或 Token。 */
internal data class UpstreamTelemetryEvent(
    val module: String,
    val route: String,
    val host: String,
    val ok: Boolean,
    val error: String,
    val latencyMs: Int,
    val count: Int = 1,
    val generation: Int,
    val revision: String,
)

internal object UpstreamTelemetryRoutes {
    private const val MAX_ROUTE = 40

    fun forUrl(url: String): Pair<String, String> {
        val path = url.toHttpUrlOrNull()?.encodedPath.orEmpty()
        return when {
            path.contains("/reading/bookapi/search/tab/v") -> "search" to "search"
            path.contains("/reading/bookapi/bookmall/cell/change/") -> "category_rank" to "bookmall_cell"
            path.contains("/reading/bookapi/bookmall/tab/v1/") -> "home_feed" to "bookmall_tab"
            path.contains("/reading/distribution/category/landpage/") -> "category_rank" to "category_landpage"
            path.contains("/novel/player/video_detail/") -> "series_detail" to "video_detail"
            path.contains("/novel/player/multi_video_detail/preload/") -> "series_detail" to "preload"
            path.contains("/novel/player/multi_video_model/") -> "playback" to "video_model"
            path.contains("/reading/bookapi/video_tab/") -> "playback" to "video_tab"
            path.contains("/reading/bookapi/multi-detail/") -> "series_detail" to "multi_detail"
            path.contains("/reading/bookapi/detail/related_book/") -> "series_detail" to "related_book"
            path.contains("/reading/bookapi/plan/") -> "series_detail" to "plan"
            path.contains("/reading/bookapi/directory/all_items/") -> "series_detail" to "directory"
            path.contains("/reading/reader/full/") -> "novel_reading" to "chapter"
            path.contains("/reading/ugc/novel_comment/") -> "comments_reviews" to "novel_comment"
            path.contains("/novel/commentapi/comment/list/") -> "comments_reviews" to "comment_list"
            path.contains("/reading/reader/audio/playinfo/") -> "audiobook" to "audio_playinfo"
            path.contains("/reading/bookapi/audio/playurl/") -> "audiobook" to "audio_playurl"
            path.contains("/reading/bookapi/audio/detail/") -> "audiobook" to "audio_detail"
            path.contains("/reading/bookapi/audio/toneinfo/") -> "audiobook" to "audio_toneinfo"
            path.contains("/reading/ai_answer_card_stream/") -> "ai_search" to "ai_answer_stream"
            path.contains("/reading/crypt/registerkey") -> "device_register" to "registerkey"
            else -> "other" to "other"
        }.let { (module, route) -> module to route.take(MAX_ROUTE) }
    }
}

internal object UpstreamTelemetryError {
    /** Only validate known response shapes. Empty search results are legitimate. */
    fun content(route: String, root: JSONObject): String {
        if (root.has("code")) {
            val code = root.opt("code")?.toString()?.toIntOrNull() ?: return "schema_invalid"
            when (code) {
                0 -> Unit
                429 -> return "rate_limit"
                401, 403 -> return "auth"
                else -> return "rejected"
            }
        }
        val data = root.optJSONObject("data")
        return when (route) {
            "bookmall_tab" -> when {
                data?.optJSONArray("tab_item") != null -> "none"
                data?.has("tab_item") == true -> "schema_invalid"
                else -> "schema_missing"
            }
            "search" -> when {
                root.optJSONArray("search_tabs") != null || data?.optJSONArray("search_tabs") != null -> "none"
                root.has("search_tabs") || data?.has("search_tabs") == true -> "schema_invalid"
                else -> "schema_missing"
            }
            "category_landpage", "bookmall_cell" -> when {
                data != null -> "none"
                root.has("data") -> "schema_invalid"
                else -> "schema_missing"
            }
            else -> "none"
        }
    }

    fun classify(error: Throwable?): String {
        if (error == null) return "none"
        val message = error.message.orEmpty()
        if (error is SocketTimeoutException) return "timeout"
        if (error is UnknownHostException) return "network"
        if (error is java.util.concurrent.CancellationException) return "cancelled"
        if (error is IOException && (message == "请求已取消" || message.equals("Canceled", true))) return "cancelled"
        if (error is EmptyPlaybackResponseException) return "empty"
        if (error is java.io.InterruptedIOException && message.contains("timeout", true)) return "timeout"
        if (error is org.json.JSONException) return "schema_invalid"
        if (message.contains("数据格式已变化")) return "schema_missing"
        if (error is PlaybackSourceException) {
            when (error.modelIssue) {
                PlaybackSourceException.ModelIssue.MODEL_MISSING -> return "schema_missing"
                PlaybackSourceException.ModelIssue.MODEL_INVALID -> return "schema_invalid"
                else -> Unit
            }
            when (error.reason) {
                PlaybackSourceException.Reason.NO_CONTENT -> return "empty"
                PlaybackSourceException.Reason.INVALID_RESPONSE -> return "schema"
                PlaybackSourceException.Reason.HTTP_REJECTED,
                PlaybackSourceException.Reason.TEMPORARY_UNAVAILABLE -> return httpError(error.upstreamCode)
                PlaybackSourceException.Reason.REJECTED -> return if (error.upstreamCode == 429) "rate_limit" else "rejected"
                PlaybackSourceException.Reason.NO_PLAYABLE_SOURCE -> return "no_source"
            }
        }
        val code = Regex("\\bHTTP\\s+(\\d{3})\\b").find(message)?.groupValues?.getOrNull(1)?.toIntOrNull()
        if (code != null) return httpError(code)
        if (message.contains("空响应") || message.contains("empty", ignoreCase = true)) return "empty"
        if (message.contains("JSON", ignoreCase = true) ||
            message.contains("解析") ||
            message.contains("数据缺失") ||
            message.contains("字段")
        ) return "schema"
        return if (error is IOException) "network" else "other"
    }

    private fun httpError(code: Int?): String = when {
        code == null -> "other"
        code == 401 || code == 403 -> "auth"
        code == 429 -> "rate_limit"
        code in 400..499 -> "http_4xx"
        code in 500..599 -> "http_5xx"
        else -> "other"
    }
}

/**
 * 仅在成功应用远程清单（generation > 0）且用户未关闭匿名统计时上报。
 * 批次只保留最近数据，失败直接丢弃；不落盘、不重试、不阻塞请求。
 */
internal object UpstreamTelemetry {
    private const val TAG = "UpstreamTelemetry"
    private const val MAX_PENDING = 20
    private const val MAX_BATCH = 50
    private const val MAX_LATENCY_MS = 120_000

    private val lock = Any()
    private val pending = ArrayDeque<UpstreamTelemetryEvent>()
    private val enabled = AtomicBoolean(false)
    private val flushMutex = Mutex()
    private var scope: CoroutineScope? = null

    fun configure(scope: CoroutineScope, analyticsEnabled: Flow<Boolean>) {
        this.scope = scope
        scope.launch {
            analyticsEnabled.collect { on ->
                enabled.set(on)
                if (!on) synchronized(lock) { pending.clear() }
            }
        }
    }

    internal fun record(
        module: String,
        route: String,
        host: String,
        ok: Boolean,
        error: String,
        latencyMs: Int,
        count: Int = 1,
        requestGeneration: Int = UpstreamRoutes.generation(),
    ) {
        if (!enabled.get() || BuildConfig.UPSTREAM_EVENTS_URL.isBlank()) return
        val (generation, revision) = UpstreamRoutes.activeVersion()
        if (generation <= 0 || generation != requestGeneration || revision.isEmpty()) return
        val event = UpstreamTelemetryEvent(
            module = module.take(40),
            route = route.take(40),
            host = host.take(253),
            ok = ok,
            error = if (ok) "none" else error,
            latencyMs = latencyMs.coerceIn(0, MAX_LATENCY_MS),
            count = count.coerceIn(1, 100),
            generation = generation,
            revision = revision,
        )
        val shouldFlush = synchronized(lock) {
            if (!enabled.get()) return
            if (pending.size >= MAX_BATCH * 2) pending.removeFirst()
            pending.addLast(event)
            pending.size >= MAX_PENDING
        }
        if (shouldFlush) scope?.launch(Dispatchers.IO) { flush() }
    }

    fun recordUrl(url: String, startedAtNanos: Long, category: String, generation: Int) {
        if (!enabled.get()) return
        val (module, route) = UpstreamTelemetryRoutes.forUrl(url)
        val host = url.toHttpUrlOrNull()?.host.orEmpty()
        record(
            module = module,
            route = route,
            host = host,
            ok = category == "none",
            error = category,
            requestGeneration = generation,
            latencyMs = ((System.nanoTime() - startedAtNanos) / 1_000_000L).toInt(),
        )
    }

    suspend fun flush() = flushMutex.withLock {
        while (true) {
            val batch = synchronized(lock) {
                if (pending.isEmpty()) return@withLock
                buildList {
                    repeat(minOf(MAX_BATCH, pending.size)) { add(pending.removeFirst()) }
                }
            }
            sendBatch(batch)
        }
    }

    private suspend fun sendBatch(events: List<UpstreamTelemetryEvent>) {
        if (events.isEmpty() || !enabled.get() || BuildConfig.UPSTREAM_EVENTS_URL.isBlank()) return
        val installId = runCatching { PlayerDiagLog.installId() }.getOrDefault("")
        val bucket = UpstreamRollout.bucketFor(installId)
        val clientHash = UpstreamRollout.clientHash(installId)
        val groups = events.groupBy { it.generation to it.revision }
        for ((key, group) in groups) {
            if (!enabled.get()) return
            val body = JSONObject()
                .put("schema", 1)
                .put("versionCode", BuildConfig.VERSION_CODE)
                .put("versionName", BuildConfig.VERSION_NAME.substringBefore("-dev"))
                .put("bucket", bucket)
                .put("generation", key.first)
                .put("revision", key.second)
                .apply {
                    if (clientHash.isNotEmpty()) put("clientHash", clientHash)
                    put(
                        "events",
                        JSONArray().apply {
                            group.forEach { event ->
                                put(
                                    JSONObject()
                                        .put("module", event.module)
                                        .put("route", event.route)
                                        .put("host", event.host)
                                        .put("ok", event.ok)
                                        .put("error", event.error)
                                        .put("latencyMs", event.latencyMs)
                                        .put("count", event.count),
                                )
                            }
                        },
                    )
                }.toString()
            try {
                withContext(Dispatchers.IO) { UpstreamTelemetryClient.post(body) }
                if (BuildConfig.DEBUG) {
                    Log.d(TAG, "events sent count=${group.size} generation=${key.first}")
                }
            } catch (error: Exception) {
                if (BuildConfig.DEBUG) {
                    Log.d(TAG, "events send failed: ${error.javaClass.simpleName}")
                }
                // 健康数据可丢，不重复堆积，也不影响业务请求。
            }
        }
    }
}

internal object UpstreamTelemetryClient {
    private val http: OkHttpClient by lazy {
        SharedHttpClients.newBuilder()
            .connectTimeout(1000, TimeUnit.MILLISECONDS)
            .callTimeout(1500, TimeUnit.MILLISECONDS)
            .connectionPool(ConnectionPool(0, 1, TimeUnit.SECONDS))
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .build()
    }

    fun post(body: String) {
        val request = Request.Builder()
            .url(BuildConfig.UPSTREAM_EVENTS_URL)
            .header("Content-Type", "application/json; charset=utf-8")
            .post(body.toByteArray(Charsets.UTF_8).toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()
        http.newCall(request).execute().use { response ->
            if (response.code !in 200..299) throw IOException("upstream events HTTP ${response.code}")
        }
    }
}
