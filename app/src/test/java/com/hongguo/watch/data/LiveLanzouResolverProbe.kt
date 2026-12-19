package com.hongguo.watch.data

import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/** Opt-in live probe for Lanzou auto download; skipped unless env is set. */
class LiveLanzouResolverProbe {
    @Test
    fun resolvesAndDownloadsRealShare() {
        val shareUrl = System.getenv("HONGGUO_LIVE_LANZOU_URL")?.trim().orEmpty()
        assumeTrue("set HONGGUO_LIVE_LANZOU_URL to run", shareUrl.isNotEmpty())
        val password = System.getenv("HONGGUO_LIVE_LANZOU_PWD")?.trim()?.takeIf { it.isNotEmpty() }
        val expectedSize = System.getenv("HONGGUO_LIVE_LANZOU_SIZE")?.trim()?.toLongOrNull() ?: 0L
        val expectedSha = System.getenv("HONGGUO_LIVE_LANZOU_SHA256")?.trim()?.lowercase().orEmpty()

        val resolved = LanzouResolver.resolve(LanzouShare(shareUrl, password))
        println("LANZOU_RESOLVED host=${resolved.url.substringBefore('/').substringAfter("://")} headers=${resolved.headers.keys}")

        val client = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .callTimeout(240, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()
        val request = Request.Builder().url(resolved.url).get().apply {
            resolved.headers.forEach { (name, value) -> header(name, value) }
        }.build()
        val bytes = client.newCall(request).execute().use { response ->
            assertTrue("HTTP ${response.code}", response.isSuccessful)
            response.body?.bytes() ?: error("空响应")
        }
        val sha = MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it) }
        println("LANZOU_DOWNLOADED bytes=${bytes.size} sha256=$sha first=${bytes.take(4).joinToString("") { "%02x".format(it) }}")
        assertTrue("download too small: ${bytes.size}", bytes.size > 100)
        if (expectedSize > 0L) assertEquals("size", expectedSize, bytes.size.toLong())
        if (expectedSha.isNotEmpty()) assertEquals("sha256", expectedSha, sha)
    }
}
