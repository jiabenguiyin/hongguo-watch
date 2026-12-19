package com.hongguo.watch.data

import android.net.Network
import com.hongguo.watch.BuildConfig
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.util.concurrent.atomic.AtomicInteger
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Dns
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okio.ByteString
import okio.ByteString.Companion.decodeHex
import okio.ByteString.Companion.toByteString
import org.json.JSONException
import org.json.JSONObject
import java.io.EOFException
import java.io.IOException
import java.io.InterruptedIOException
import java.net.InetAddress
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/** 根据同一公开发行 APK 的限量片段，在当前网络上比较更新下载线路。 */
object UpdateMirrorSpeedTest {
    const val SAMPLE_BYTES = 128 * 1024
    const val WIFI_SAMPLE_BYTES = 1_000_000

    private const val METERED_APK_BUDGET_BYTES = 1_250_000
    private const val MAX_METADATA_REQUESTS = 6
    private const val MAX_METADATA_BYTES = 32L * 1024L
    private const val PARALLEL_REQUESTS = 4
    private const val MAX_READ_IDLE_SECONDS = 4L
    private const val DIGEST_BUFFER_BYTES = 8 * 1024
    private val APK_MAGIC = "504b0304".decodeHex()

    enum class Profile(internal val timeoutSeconds: Long) {
        METERED(5),
        WIFI(10),
        QUICK(3),
    }

    enum class Failure { TIMEOUT, UNAVAILABLE, INVALID_RESPONSE }

    data class Result(
        val base: String,
        val elapsedMs: Long?,
        val failure: Failure?,
        val firstByteMs: Long? = null,
        val sampleBytes: Int = 0,
    ) {
        val effectiveBytesPerSecond: Long?
            get() = elapsedMs?.let { sampleBytes * 1000L / it.coerceAtLeast(1L) }
    }

    data class Target(val tag: String, val url: String, val name: String, val size: Long)
    private data class Sample(val result: Result, val sha256: ByteString? = null)
    internal data class ApkSample(val size: Int, val sha256: ByteString)

    fun targetFrom(result: UpdateChecker.Result): Target? =
        Target(result.tagName, result.apkUrl.orEmpty(), result.apkName.orEmpty(), result.apkSize)
            .takeIf(::isProbeAsset)

    suspend fun measure(
        network: Network,
        target: Target? = null,
        profile: Profile,
        onProgress: (completed: Int, total: Int) -> Unit = { _, _ -> },
        onResult: (Result) -> Unit = {},
    ): List<Result> = coroutineScope {
        val bases = listOf(UpdateMirrorPolicy.GITHUB_HOME) + UpdateMirrorPolicy.BUILT_IN_NODES.map { it.base }
        val candidates = if (profile == Profile.QUICK) bases.take(PARALLEL_REQUESTS) else bases
        val total = candidates.size
        val sampleLimit = sampleLimit(profile, total)
        onProgress(0, total)

        // 固定测速开始时的网络，Wi-Fi 中断后也不会切到未确认的移动流量。
        val readTimeoutSeconds = minOf(profile.timeoutSeconds, MAX_READ_IDLE_SECONDS)
        val http = SharedHttpClients.newBuilder()
            .connectionPool(okhttp3.ConnectionPool(0, 1, TimeUnit.SECONDS))
            .socketFactory(network.socketFactory)
            .dns(object : Dns {
                override fun lookup(hostname: String): List<InetAddress> =
                    network.getAllByName(hostname).toList()
            })
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .connectTimeout(2, TimeUnit.SECONDS)
            .callTimeout(profile.timeoutSeconds, TimeUnit.SECONDS)
            .readTimeout(readTimeoutSeconds, TimeUnit.SECONDS)
            .build()
        val apk = if (target == null) {
            findProbeApk(http.newBuilder().callTimeout(4, TimeUnit.SECONDS).build())
        } else {
            target.takeIf(::isProbeAsset) ?: throw IOException("No valid release APK metadata")
        }
        // 滑动窗口并发：单个卡死节点不会阻塞整批，每测完一条立刻刷新进度与单条结果。
        val semaphore = Semaphore(PARALLEL_REQUESTS)
        val completed = AtomicInteger(0)
        val samples = candidates.map { base ->
            async {
                val sample = semaphore.withPermit {
                    measureSource(http, base, apk, sampleLimit)
                }
                val done = completed.incrementAndGet()
                onProgress(done, total)
                onResult(sample.result)
                sample
            }
        }.awaitAll()
        val officialDigest = samples.first().sha256
        samples.map { sample ->
            if (officialDigest != null && sample.sha256 != null && sample.sha256 != officialDigest) {
                Result(sample.result.base, null, Failure.INVALID_RESPONSE)
            } else {
                sample.result
            }
        }.sortedBy { it.elapsedMs ?: Long.MAX_VALUE }
    }

    internal fun sampleLimit(profile: Profile, candidateCount: Int): Int = when (profile) {
        Profile.METERED -> minOf(SAMPLE_BYTES, METERED_APK_BUDGET_BYTES / candidateCount)
        Profile.WIFI -> WIFI_SAMPLE_BYTES
        Profile.QUICK -> SAMPLE_BYTES
    }

    private suspend fun findProbeApk(http: OkHttpClient): Target = coroutineScope {
        val official = UpdateChecker.latestApiUrl()
        val preference = UpdateMirrorPolicy.Preference(UpdateMirrorPolicy.Mode.AUTO, UpdateMirrorPolicy.DEFAULT_MIRROR_BASE)
        val ordered = if (UpdateMirrorPolicy.isLikelyMainlandChina()) {
            UpdateMirrorPolicy.apiCandidateUrls(preference, official) + official
        } else {
            listOf(official) + UpdateMirrorPolicy.apiCandidateUrls(preference, official)
        }
        val urls = ordered.distinct().take(MAX_METADATA_REQUESTS)
        val preferredAbi = UpdateChecker.preferredAbi()
        // 并发竞速：任意镜像或官方率先返回有效 APK 元数据即立刻开始测速，避免死等直连超时。
        val channel = Channel<Target?>(urls.size)
        val jobs = urls.map { url ->
            launch {
                val found = fetchReleaseApk(http, url, preferredAbi)
                channel.trySend(found)
            }
        }
        try {
            repeat(urls.size) {
                val candidate = channel.receive()
                if (candidate != null) {
                    jobs.forEach { it.cancel() }
                    return@coroutineScope candidate
                }
            }
        } finally {
            jobs.forEach { it.cancel() }
            channel.close()
        }
        throw IOException("No valid release APK metadata")
    }

    private suspend fun fetchReleaseApk(http: OkHttpClient, url: String, preferredAbi: String): Target? {
        val request = requestBuilder(url, "application/vnd.github+json").build()
        return try {
            http.newCall(request).readBoundedResponse { response ->
                if (!response.isSuccessful) return@readBoundedResponse null
                val body = response.body ?: return@readBoundedResponse null
                val source = body.source()
                if (body.contentLength() > MAX_METADATA_BYTES || source.request(MAX_METADATA_BYTES + 1)) {
                    return@readBoundedResponse null
                }
                parseProbeApk(JSONObject(source.readUtf8()), preferredAbi)
            }
        } catch (_: IOException) {
            null
        } catch (_: JSONException) {
            null
        }
    }

    private fun parseProbeApk(root: JSONObject, preferredAbi: String): Target? {
        if (root.optBoolean("draft") || root.optBoolean("prerelease")) return null
        val tag = root.optString("tag_name").trim().takeIf { it.isNotEmpty() } ?: return null
        val assets = UpdateChecker.parseApkAssets(root.optJSONArray("assets")).filter {
            isProbeAsset(Target(tag, it.url, it.name, it.size))
        }
        return UpdateChecker.pickApkAsset(assets, preferredAbi)?.let { Target(tag, it.url, it.name, it.size) }
    }

    private fun isProbeAsset(apk: Target): Boolean {
        if (apk.tag.isBlank() || !apk.name.endsWith(".apk", ignoreCase = true) || apk.size < APK_MAGIC.size) return false
        val url = apk.url.toHttpUrlOrNull() ?: return false
        return url.isHttps && url.host == "github.com" && url.port == 443 &&
            url.username.isEmpty() && url.password.isEmpty() && url.query == null && url.fragment == null &&
            url.pathSegments == listOf("jiabenguiyin", "hongguo-watch", "releases", "download", apk.tag, apk.name)
    }

    private suspend fun measureSource(
        http: OkHttpClient,
        base: String,
        apk: Target,
        sampleLimit: Int,
    ): Sample {
        val url = if (base == UpdateMirrorPolicy.GITHUB_HOME) apk.url else UpdateMirrorPolicy.rewrite(apk.url, base)
        val bytes = minOf(apk.size, sampleLimit.toLong())
        val request = requestBuilder(url, "application/octet-stream")
            .header("Range", "bytes=0-${bytes - 1}")
            .build()
        val startedAt = System.nanoTime()
        return try {
            http.newCall(request).readBoundedResponse { response ->
                if (!response.isSuccessful) return@readBoundedResponse Sample(Result(base, null, Failure.UNAVAILABLE))
                var firstByteAt = startedAt
                val data = readApkSample(response, apk.size, sampleLimit) { firstByteAt = it }
                    ?: return@readBoundedResponse Sample(Result(base, null, Failure.INVALID_RESPONSE))
                val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt).coerceAtLeast(1L)
                val firstByteMs = TimeUnit.NANOSECONDS.toMillis(firstByteAt - startedAt).coerceAtLeast(1L)
                Sample(
                    Result(base, elapsedMs, null, firstByteMs = firstByteMs, sampleBytes = data.size),
                    data.sha256,
                )
            }
        } catch (_: InterruptedIOException) {
            Sample(Result(base, null, Failure.TIMEOUT))
        } catch (_: EOFException) {
            Sample(Result(base, null, Failure.INVALID_RESPONSE))
        } catch (_: IOException) {
            Sample(Result(base, null, Failure.UNAVAILABLE))
        }
    }

    internal fun readApkSample(
        response: Response,
        apkSize: Long,
        sampleLimit: Int = SAMPLE_BYTES,
        onFirstByte: (atNanos: Long) -> Unit = {},
    ): ApkSample? {
        val body = response.body ?: return null
        val bytes = minOf(apkSize, sampleLimit.toLong())
        val length = body.contentLength()
        when (response.code) {
            200 -> if (length != apkSize) return null
            206 -> {
                val expected = "bytes 0-${bytes - 1}/$apkSize"
                if (!expected.equals(response.header("Content-Range"), ignoreCase = true)) return null
                if (length >= 0 && length != bytes) return null
            }
            else -> return null
        }
        if (bytes < APK_MAGIC.size) return null
        val source = body.source()
        source.require(1)
        val firstByteAt = System.nanoTime()
        val prefix = source.peek().readByteString(APK_MAGIC.size.toLong())
        if (prefix != APK_MAGIC) return null
        onFirstByte(firstByteAt)

        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(minOf(bytes, DIGEST_BUFFER_BYTES.toLong()).toInt())
        var remaining = bytes
        while (remaining > 0) {
            val count = source.read(buffer, 0, minOf(remaining, buffer.size.toLong()).toInt())
            if (count == -1) throw EOFException("Truncated APK sample")
            digest.update(buffer, 0, count)
            remaining -= count
        }
        return ApkSample(bytes.toInt(), digest.digest().toByteString())
    }

    private fun requestBuilder(url: String, accept: String): Request.Builder = Request.Builder()
        .url(url)
        .header("Accept", accept)
        .header("Accept-Encoding", "identity")
        .header("User-Agent", "HongguoWatch/${BuildConfig.VERSION_NAME}")

    private suspend fun <T> Call.readBoundedResponse(read: (Response) -> T): T =
        suspendCancellableCoroutine { continuation ->
            continuation.invokeOnCancellation { cancel() }
            enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    continuation.resumeWith(kotlin.Result.failure(e))
                }

                override fun onResponse(call: Call, response: Response) {
                    val result = runCatching {
                        try {
                            read(response)
                        } finally {
                            // Range 被忽略时，主动断开，避免关闭响应体时连接池为复用而继续读大文件。
                            call.cancel()
                            response.close()
                        }
                    }
                    continuation.resumeWith(result)
                }
            })
        }
}
