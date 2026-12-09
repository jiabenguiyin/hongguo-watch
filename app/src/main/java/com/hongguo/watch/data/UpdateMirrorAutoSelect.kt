package com.hongguo.watch.data

import android.content.Context
import android.util.Log
import okhttp3.OkHttpClient
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 大陆「自动镜像」：对本机探测 [UpdateMirrorPolicy.PROXY_NODE_KEYS]，
 * 按吞吐选最优，并短时缓存，避免每次下载都全量复测。
 *
 * 非大陆 / 官方模式不调用本类。手动钉选节点时也不强制复测。
 */
object UpdateMirrorAutoSelect {
    private const val TAG = "UpdateMirrorAuto"
    private const val PREFS = "update_mirror_auto_select"
    private const val KEY_RANKED = "ranked_keys"
    private const val KEY_PROBED_AT = "probed_at"
    private const val KEY_BEST = "best_key"

    /** 上次优胜结果缓存时长（避免手表每次下包都测 8 源）。 */
    const val CACHE_TTL_MS = 30L * 60L * 1000L

    /** 手表并发探测上限（低于 hiwiki 的 6）。 */
    const val PROBE_CONCURRENCY = 3

    data class Snapshot(
        val rankedKeys: List<String>,
        val bestKey: String?,
        val probedAtMs: Long,
        val fromCache: Boolean,
    )

    /**
     * 解析 APK 下载用的镜像主机顺序。
     * - 缓存未过期：直接返回
     * - 否则并发探测后写入缓存；全失败则返回空（调用方回落静态梯队）
     */
    fun resolveRankedKeys(
        context: Context,
        officialApkUrl: String,
        expectedSize: Long = 0L,
        forceRefresh: Boolean = false,
        cancel: AtomicBoolean = AtomicBoolean(false),
        nowMs: Long = System.currentTimeMillis(),
        http: OkHttpClient = UpdateMirrorProbe.defaultHttp(),
        keys: List<String> = UpdateMirrorPolicy.PROXY_NODE_KEYS,
    ): Snapshot {
        if (!forceRefresh) {
            cachedSnapshot(context, nowMs)?.let { return it }
        }
        if (cancel.get()) return Snapshot(emptyList(), null, nowMs, fromCache = false)

        val results = probeAll(
            keys = keys,
            officialApkUrl = officialApkUrl,
            expectedSize = expectedSize,
            cancel = cancel,
            http = http,
        )
        val ranked = UpdateMirrorProbe.rank(results)
        persist(context, ranked, nowMs)
        val best = ranked.firstOrNull()
        Log.i(
            TAG,
            "probe done best=${best ?: "-"} ranked=${ranked.joinToString(",")} " +
                "samples=${results.count { it.reachable }}/${results.size}",
        )
        return Snapshot(
            rankedKeys = ranked,
            bestKey = best,
            probedAtMs = nowMs,
            fromCache = false,
        )
    }

    fun cachedBestKey(context: Context, nowMs: Long = System.currentTimeMillis()): String? =
        cachedSnapshot(context, nowMs)?.bestKey

    fun clearCache(context: Context) {
        prefs(context).edit().clear().apply()
    }

    fun cachedSnapshot(
        context: Context,
        nowMs: Long = System.currentTimeMillis(),
    ): Snapshot? {
        val p = prefs(context)
        val probedAt = p.getLong(KEY_PROBED_AT, 0L)
        if (probedAt <= 0L || nowMs - probedAt > CACHE_TTL_MS) return null
        val ranked = p.getString(KEY_RANKED, null)
            ?.split(',')
            ?.map { it.trim() }
            ?.filter { it.isNotEmpty() }
            ?.filter { key -> UpdateMirrorPolicy.PROXY_NODE_KEYS.any { it.equals(key, true) } }
            .orEmpty()
        if (ranked.isEmpty()) return null
        val best = p.getString(KEY_BEST, null)?.takeIf { it.isNotBlank() } ?: ranked.first()
        return Snapshot(
            rankedKeys = ranked,
            bestKey = best,
            probedAtMs = probedAt,
            fromCache = true,
        )
    }

    private fun persist(context: Context, ranked: List<String>, nowMs: Long) {
        prefs(context).edit()
            .putString(KEY_RANKED, ranked.joinToString(","))
            .putString(KEY_BEST, ranked.firstOrNull().orEmpty())
            .putLong(KEY_PROBED_AT, if (ranked.isEmpty()) 0L else nowMs)
            .apply()
    }

    private fun probeAll(
        keys: List<String>,
        officialApkUrl: String,
        expectedSize: Long,
        cancel: AtomicBoolean,
        http: OkHttpClient,
    ): List<UpdateMirrorProbe.Result> {
        if (keys.isEmpty()) return emptyList()
        val pool = Executors.newFixedThreadPool(PROBE_CONCURRENCY.coerceAtMost(keys.size)) {
            Thread(it, "update-mirror-probe").apply { isDaemon = true }
        }
        return try {
            val futures = ArrayList<Future<UpdateMirrorProbe.Result>>(keys.size)
            for (key in keys) {
                futures += pool.submit(
                    Callable {
                        if (cancel.get()) {
                            UpdateMirrorProbe.Result(key = key, reachable = false)
                        } else {
                            UpdateMirrorProbe.probe(
                                key = key,
                                officialApkUrl = officialApkUrl,
                                expectedSize = expectedSize,
                                http = http,
                            )
                        }
                    },
                )
            }
            futures.map { future ->
                try {
                    future.get(UpdateMirrorProbe.SPEED_TIMEOUT_MS + 2_000L, TimeUnit.MILLISECONDS)
                } catch (_: Exception) {
                    future.cancel(true)
                    UpdateMirrorProbe.Result(key = "?", reachable = false)
                }
            }.mapIndexed { index, result ->
                if (result.key == "?") {
                    UpdateMirrorProbe.Result(key = keys[index], reachable = false)
                } else {
                    result
                }
            }
        } finally {
            pool.shutdownNow()
        }
    }

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
