// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.data

import android.os.SystemClock
import com.hongguo.watch.BuildConfig
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.ConnectionPool
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject

internal data class AppNotice(
    val id: String,
    val title: String,
    val message: String,
    val firstRunOnly: Boolean,
    val expiresInSeconds: Int,
) {
    fun shouldShow(firstRun: Boolean, lastRead: String?): Boolean =
        id != lastRead && (firstRun || !firstRunOnly)
}

/** 独立、匿名的只读 GET。无账号、Cookie、设备标识或已读回传。 */
internal object NoticeClient {
    private const val MAX_BYTES = 8192L
    private val noticeId = Regex("[0-9a-f]{32}")
    private val forbidden = Regex("""[\u0000-\u0009\u000b-\u001f\u007f-\u009f\u202a-\u202e\u2066-\u2069]""")
    private val http by lazy {
        SharedHttpClients.newBuilder()
            .connectTimeout(1200, TimeUnit.MILLISECONDS)
            .callTimeout(1800, TimeUnit.MILLISECONDS)
            // 冷启动和手动查询相隔很久，不在手表上保留空闲连接。
            .connectionPool(ConnectionPool(0, 1, TimeUnit.SECONDS))
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .build()
    }

    fun endpoint(origin: String): HttpUrl? {
        val base = origin.trim().toHttpUrlOrNull() ?: return null
        if (!base.isHttps || base.encodedPath != "/" || base.username.isNotEmpty() ||
            base.password.isNotEmpty() || base.query != null || base.fragment != null
        ) return null
        return base.newBuilder().encodedPath("/terminal/notice").build()
    }

    suspend fun latest(): AppNotice? = withContext(Dispatchers.IO) {
        val url = endpoint(BuildConfig.NOTICE_ORIGIN) ?: return@withContext null
        read(url)
    }

    internal fun read(url: HttpUrl): AppNotice? {
        val request = Request.Builder().url(url).header("Accept", "application/json").build()
        return http.newCall(request).execute().use { response ->
            val body = response.body ?: throw IOException("No notice response")
            if (response.code != 200 || body.contentType()?.subtype != "json" ||
                body.contentLength() > MAX_BYTES || body.source().request(MAX_BYTES + 1)
            ) throw IOException("Invalid notice response")
            parse(body.string())
        }
    }

    internal fun parse(raw: String): AppNotice? {
        val envelope = JSONObject(raw)
        require(envelope.has("notice"))
        if (envelope.isNull("notice")) return null
        val item = envelope.getJSONObject("notice")
        fun field(key: String, limit: Int): String {
            val text = (item.get(key) as? String)?.trim() ?: throw IOException("Invalid text")
            require(text.codePointCount(0, text.length) in 1..limit && !forbidden.containsMatchIn(text))
            return text
        }
        val id = field("id", 32)
        val title = field("title", 20)
        val message = field("message", 400)
        val audience = field("audience", 12)
        val remaining = item.get("expires_in")
        require(noticeId.matches(id) && '\n' !in title)
        require(audience == "all" || audience == "first_run")
        require(remaining is Int && remaining in 1..30 * 86_400)
        return AppNotice(id, title, message, audience == "first_run", remaining)
    }
}

/** 在开屏期间发起一次短请求，首页加载不等待它。热启动、切集和进入后台都不轮询。 */
internal class AppNoticeSession(
    scope: CoroutineScope,
    private val now: () -> Long = { SystemClock.elapsedRealtime() },
    fetch: suspend () -> AppNotice? = NoticeClient::latest,
) {
    private val startedAt = now()
    private var handled = false
    private val request = scope.async {
        try {
            fetch()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }
    }

    /** 只在冷启动的短窗口中展示。过期、延迟或撤回的内容不留到下一次前台。 */
    suspend fun takeStartupNotice(): AppNotice? {
        if (handled) return null
        val notice = withTimeoutOrNull(1800L) { request.await() }
        if (handled) return null
        handled = true
        val result = notice ?: return null
        val lifetime = minOf(result.expiresInSeconds * 1000L, 15_000L)
        return result.takeIf { now() - startedAt in 0 until lifetime }
    }
}
