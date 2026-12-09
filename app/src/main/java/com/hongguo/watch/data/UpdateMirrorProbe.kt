package com.hongguo.watch.data

import com.hongguo.watch.BuildConfig
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit
import kotlin.math.max

/**
 * 手表端镜像探测：对齐 git.hiwiki.org「选择镜像源」思路——
 * 先测可达/延迟，再 Range 拉一小段测吞吐；不整包下载。
 */
object UpdateMirrorProbe {
    /** 延迟探测超时。 */
    const val LATENCY_TIMEOUT_MS = 4_000L

    /** 吞吐探测超时。 */
    const val SPEED_TIMEOUT_MS = 5_000L

    /** 最多读取的探测字节（≈ hiwiki 256KiB 的轻量版）。 */
    const val MAX_PROBE_BYTES = 64 * 1024

    /** 至少读到这么多且已过 [EARLY_STOP_MS] 可提前结束。 */
    const val EARLY_BYTES = 32 * 1024

    const val EARLY_STOP_MS = 250L

    /** 吞吐采样硬上限。 */
    const val SPEED_SAMPLE_MS = 1_500L

    data class Result(
        val key: String,
        val reachable: Boolean,
        val latencyMs: Long? = null,
        val speedMbps: Double? = null,
    )

    fun probe(
        key: String,
        officialApkUrl: String,
        expectedSize: Long = 0L,
        http: OkHttpClient = defaultHttp(),
    ): Result {
        val mirrorBase = "https://$key/"
        val url = UpdateMirrorPolicy.rewrite(officialApkUrl, mirrorBase)
        if (url == officialApkUrl.trim() && !key.equals("github.com", ignoreCase = true)) {
            // rewrite 拒绝非法主机时不探测
            return Result(key = key, reachable = false)
        }
        val latency = measureLatency(url, http) ?: return Result(key = key, reachable = false)
        val speed = measureSpeed(url, expectedSize, http)
        return Result(
            key = key,
            reachable = true,
            latencyMs = latency,
            speedMbps = speed,
        )
    }

    /**
     * 按吞吐降序；吞吐缺失时按延迟升序。不可达排最后并剔除。
     */
    fun rank(results: List<Result>): List<String> {
        val reachable = results.filter { it.reachable }
        if (reachable.isEmpty()) return emptyList()
        return reachable.sortedWith(
            compareByDescending<Result> { it.speedMbps ?: Double.NEGATIVE_INFINITY }
                .thenBy { it.latencyMs ?: Long.MAX_VALUE },
        ).map { it.key }
    }

    private fun measureLatency(url: String, http: OkHttpClient): Long? {
        val request = Request.Builder()
            .url(cacheBust(url))
            .header("User-Agent", userAgent())
            .header("Accept", "*/*")
            .get()
            .build()
        val started = System.nanoTime()
        return try {
            http.newCall(request).execute().use { response ->
                val ms = (System.nanoTime() - started) / 1_000_000L
                // 丢掉响应体，只要握手 + 首包可达
                response.body?.close()
                if (!response.isSuccessful && response.code !in 300..399) return null
                ms
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun measureSpeed(
        url: String,
        expectedSize: Long,
        http: OkHttpClient,
    ): Double? {
        val end = MAX_PROBE_BYTES - 1
        val request = Request.Builder()
            .url(cacheBust(url))
            .header("User-Agent", userAgent())
            .header("Accept", "application/octet-stream")
            .header("Range", "bytes=0-$end")
            .get()
            .build()
        return try {
            http.newCall(request).execute().use { response ->
                if (!response.isSuccessful && response.code != 206) return null
                val body = response.body ?: return null
                val declared = body.contentLength()
                // 非 Range 的整包响应：若声明长度与发布资产不符（短包），直接判失败
                if (response.code == 200 &&
                    expectedSize > 0L &&
                    declared > 0L &&
                    declared != expectedSize &&
                    declared < MAX_PROBE_BYTES
                ) {
                    return null
                }
                val input = body.byteStream()
                val buf = ByteArray(8 * 1024)
                var complete = 0
                val started = System.nanoTime()
                while (complete < MAX_PROBE_BYTES) {
                    val elapsedMs = (System.nanoTime() - started) / 1_000_000L
                    if (complete >= EARLY_BYTES && elapsedMs >= EARLY_STOP_MS) break
                    if (elapsedMs >= SPEED_SAMPLE_MS) break
                    val n = input.read(buf, 0, minOf(buf.size, MAX_PROBE_BYTES - complete))
                    if (n < 0) break
                    complete += n
                }
                input.close()
                if (complete <= 0) return null
                val seconds = max((System.nanoTime() - started) / 1_000_000_000.0, 0.02)
                // Mbps = bits / 1e6 / s
                complete * 8.0 / 1_000_000.0 / seconds
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun cacheBust(url: String): String {
        val sep = if (url.contains('?')) '&' else '?'
        return "$url${sep}_hg_probe=${System.currentTimeMillis()}"
    }

    private fun userAgent(): String = "HongguoWatch/${BuildConfig.VERSION_NAME}"

    fun defaultHttp(): OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(LATENCY_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .readTimeout(SPEED_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .callTimeout(SPEED_TIMEOUT_MS + 1_000L, TimeUnit.MILLISECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()
}
