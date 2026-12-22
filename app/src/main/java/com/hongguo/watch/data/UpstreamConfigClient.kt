// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.data

import java.io.IOException
import java.util.concurrent.TimeUnit
import okhttp3.ConnectionPool
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request

internal sealed interface UpstreamFetchResult {
    data class Body(val raw: String, val etag: String?) : UpstreamFetchResult
    data object NotModified : UpstreamFetchResult
}

/** 拉取远程接口清单的匿名只读 GET。不携带 Cookie、账号或设备标识，不跟随重定向。 */
internal object UpstreamConfigClient {
    const val MAX_RESPONSE_BYTES = 30 * 1024

    private val http: OkHttpClient by lazy {
        SharedHttpClients.newBuilder()
            .connectTimeout(1200, TimeUnit.MILLISECONDS)
            .callTimeout(1800, TimeUnit.MILLISECONDS)
            .connectionPool(ConnectionPool(0, 1, TimeUnit.SECONDS))
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .build()
    }

    fun fetch(
        url: String,
        appVersionCode: Int,
        bucket: Int,
        ifNoneMatch: String? = null,
    ): UpstreamFetchResult {
        require(bucket in 0..99)
        val base = url.toHttpUrlOrNull() ?: throw IOException("Invalid upstream config URL")
        val target = base.newBuilder()
            .addQueryParameter("app", appVersionCode.toString())
            .addQueryParameter("b", bucket.toString())
            .build()
        val builder = Request.Builder()
            .url(target)
            .header("Accept", "application/json")
        val etag = ifNoneMatch?.trim().orEmpty()
        if (etag.isNotEmpty()) builder.header("If-None-Match", etag)
        http.newCall(builder.build()).execute().use { response ->
            if (response.code == 304) return UpstreamFetchResult.NotModified
            val body = response.body ?: throw IOException("No upstream config response")
            if (response.code != 200 || body.contentType()?.subtype != "json" ||
                body.contentLength() > MAX_RESPONSE_BYTES ||
                body.source().request(MAX_RESPONSE_BYTES + 1L)
            ) {
                throw IOException("Invalid upstream config response")
            }
            return UpstreamFetchResult.Body(
                raw = body.string(),
                etag = response.header("ETag")?.trim()?.takeIf { it.isNotEmpty() },
            )
        }
    }
}
