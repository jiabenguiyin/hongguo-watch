package com.hongguo.watch.data

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** Supports an HTTPS base (including a path prefix) or the full upload endpoint. */
internal object DiagUploadEndpoint {
    const val PATH = "/terminal/upload/diagnostics"

    fun resolve(configured: String): String? {
        val raw = configured.trim()
        if (!raw.startsWith("https://", ignoreCase = true) || '\\' in raw) return null
        val url = raw.toHttpUrlOrNull() ?: return null
        if (!url.isHttps || url.username.isNotEmpty() || url.password.isNotEmpty() ||
            url.query != null || url.fragment != null
        ) return null
        val path = url.encodedPath.trimEnd('/')
        return url.newBuilder().encodedPath(if (path.endsWith(PATH)) path else path + PATH).build().toString()
    }
}
