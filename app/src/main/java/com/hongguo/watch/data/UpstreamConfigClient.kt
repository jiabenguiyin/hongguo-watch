// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.data

import com.hongguo.watch.upstream.UpstreamManifest
import java.io.IOException
import java.util.concurrent.TimeUnit
import okhttp3.ConnectionPool
import okhttp3.OkHttpClient
import okhttp3.Request

/** 拉取远程接口清单的匿名只读 GET。不携带 Cookie、账号或设备标识，不跟随重定向。 */
internal object UpstreamConfigClient {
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

    fun fetch(url: String): String {
        val request = Request.Builder()
            .url(url)
            .header("Accept", "application/json")
            .build()
        http.newCall(request).execute().use { response ->
            val body = response.body ?: throw IOException("No upstream config response")
            if (response.code != 200 || body.contentType()?.subtype != "json" ||
                body.contentLength() > UpstreamManifest.MAX_BYTES ||
                body.source().request(UpstreamManifest.MAX_BYTES + 1L)
            ) {
                throw IOException("Invalid upstream config response")
            }
            return body.string()
        }
    }
}
