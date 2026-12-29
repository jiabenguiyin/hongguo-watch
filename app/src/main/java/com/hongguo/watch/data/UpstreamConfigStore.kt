// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.data

import android.content.Context
import android.util.Log
import com.hongguo.watch.BuildConfig
import com.hongguo.watch.player.PlayerDiagLog
import com.hongguo.watch.upstream.ContentProfile
import com.hongguo.watch.upstream.UpstreamConfigVerifier
import com.hongguo.watch.upstream.UpstreamManifest
import com.hongguo.watch.upstream.UpstreamRollout
import com.hongguo.watch.upstream.UpstreamRoutes
import com.hongguo.watch.upstream.UpstreamTrust
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.security.MessageDigest

/**
 * 远程接口清单：冷启动/回到首页异步拉取；按 app VERSION_CODE 选 variant，并用匿名安装标识做灰度分组。
 *
 * 三级保底：服务器最新已验签配置 → 本地最后一次已验签且未过期的配置 → APK 内置基线。
 * 默认 6 小时 TTL；失败或清单非法时保留上次有效结果；本地缓存也受 expiresAt 硬过期约束。
 * 只读匿名 GET，不携带 Cookie、账号或原始安装标识（只发灰度桶号）。
 */
internal class UpstreamConfigStore(
    context: Context,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val prefs = context.applicationContext
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val refreshMutex = Mutex()

    init {
        if (BuildConfig.ISOLATED_75132) {
            UpstreamRoutes.reset()
            val profiles = ContentProfile.entries.joinToString(" ") {
                "${it.key}=${it.current().versionCode}"
            }
            Log.i(TAG, "isolated content $profiles")
        } else {
            applyCached()
        }
    }

    private fun applyCached(): Boolean {
        val raw = prefs.getString(KEY_RAW, null)
        if (raw.isNullOrBlank()) {
            clearStoredConfig()
            UpstreamRoutes.reset()
            return false
        }
        val payload = UpstreamConfigVerifier.verify(raw, UpstreamTrust.keys) ?: run {
            Log.w(TAG, "cached config failed signature verification; using built-in baseline")
            clearStoredConfig()
            UpstreamRoutes.reset()
            return false
        }
        val manifest = UpstreamManifest.parse(payload) ?: run {
            clearStoredConfig()
            UpstreamRoutes.reset()
            return false
        }
        if (!UpstreamConfigPolicy.generationAccepted(manifest.generation, prefs.getInt(KEY_MAX_GENERATION, 0))) {
            Log.w(TAG, "cached config generation=${manifest.generation} is older than accepted; ignored")
            UpstreamRoutes.reset()
            return false
        }
        val digest = UpstreamConfigPolicy.payloadDigest(payload)
        val storedDigest = prefs.getString(KEY_GENERATION_DIGEST, null)
        if (manifest.generation == prefs.getInt(KEY_MAX_GENERATION, 0) &&
            storedDigest != null && storedDigest != digest
        ) {
            Log.w(TAG, "cached config generation=${manifest.generation} changed content; ignored")
            clearStoredConfig()
            UpstreamRoutes.reset()
            return false
        }
        return UpstreamRoutes.install(manifest, clock = { now() / 1000L })
    }

    suspend fun refreshIfStale(force: Boolean = false) = refreshMutex.withLock {
        refreshIfStaleLocked(force)
    }

    private suspend fun refreshIfStaleLocked(force: Boolean) {
        val url = BuildConfig.UPSTREAM_CONFIG_URL
        if (url.isBlank()) return
        val fetchedAt = prefs.getLong(KEY_FETCHED_AT, 0L)
        val hasActive = UpstreamRoutes.revision().isNotEmpty()
        if (!UpstreamConfigPolicy.shouldFetch(now(), fetchedAt, hasActive, force)) return
        val installId = runCatching { PlayerDiagLog.installId() }.getOrDefault("")
        val bucket = UpstreamRollout.bucketFor(installId)
        val result = try {
            withContext(Dispatchers.IO) {
                UpstreamConfigClient.fetch(
                    url = url,
                    appVersionCode = BuildConfig.VERSION_CODE,
                    bucket = bucket,
                    ifNoneMatch = if (hasActive) prefs.getString(KEY_ETAG, null) else null,
                )
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return
        }
        when (result) {
            UpstreamFetchResult.NotModified -> {
                if (UpstreamRoutes.generation() > 0) {
                    prefs.edit().putLong(KEY_FETCHED_AT, now()).apply()
                    Log.i(TAG, "remote config not modified; generation=${UpstreamRoutes.generation()}")
                } else {
                    // 304 但没有可用配置（例如本地配置已过期）：下次强制完整拉取。
                    prefs.edit().remove(KEY_ETAG).remove(KEY_FETCHED_AT).apply()
                }
                return
            }
            is UpstreamFetchResult.Body -> {
                val payload = UpstreamConfigVerifier.verify(result.raw, UpstreamTrust.keys) ?: run {
                    Log.w(TAG, "remote config signature verification failed; keeping previous config")
                    return
                }
                val manifest = UpstreamManifest.parse(payload) ?: run {
                    Log.w(TAG, "remote config schema invalid; keeping previous config")
                    return
                }
                val maxGeneration = prefs.getInt(KEY_MAX_GENERATION, 0)
                if (!UpstreamConfigPolicy.generationAccepted(manifest.generation, maxGeneration)) {
                    Log.w(TAG, "remote config generation=${manifest.generation} rejected (max=$maxGeneration)")
                    return
                }
                val digest = UpstreamConfigPolicy.payloadDigest(payload)
                val storedDigest = prefs.getString(KEY_GENERATION_DIGEST, null)
                if (manifest.generation == maxGeneration && storedDigest != null && storedDigest != digest) {
                    Log.w(TAG, "remote config generation=${manifest.generation} changed content; rejected")
                    return
                }
                val applied = UpstreamRoutes.install(manifest, clock = { now() / 1000L }, retainOnMiss = true)
                if (!applied) {
                    // 没有匹配当前版本/已过期：不覆盖最后可用缓存，也不推进 generation。
                    Log.w(TAG, "remote config revision=${manifest.revision} not applicable to version=${BuildConfig.VERSION_CODE}")
                    return
                }
                prefs.edit()
                    .putString(KEY_RAW, result.raw)
                    .putString(KEY_ETAG, result.etag)
                    .putLong(KEY_FETCHED_AT, now())
                    .putInt(KEY_MAX_GENERATION, maxOf(maxGeneration, manifest.generation))
                    .putString(KEY_GENERATION_DIGEST, digest)
                    .apply()
                Log.i(
                    TAG,
                    "remote routes generation=${manifest.generation} revision=${manifest.revision} " +
                        "version=${BuildConfig.VERSION_CODE} bucket=$bucket applied=true",
                )
            }
        }
    }

    private fun clearStoredConfig() {
        prefs.edit()
            .remove(KEY_RAW)
            .remove(KEY_ETAG)
            .remove(KEY_FETCHED_AT)
            .apply()
    }

    private companion object {
        const val TAG = "UpstreamRoutes"
        const val PREFS_NAME = "upstream_routes"
        const val KEY_RAW = "manifest_v1"
        const val KEY_FETCHED_AT = "fetched_at_v1"
        const val KEY_ETAG = "etag_v1"
        const val KEY_MAX_GENERATION = "max_generation_v1"
        const val KEY_GENERATION_DIGEST = "generation_digest_v1"
    }
}

internal object UpstreamConfigPolicy {
    const val TTL_MS = 6 * 60 * 60 * 1000L

    fun shouldFetch(
        nowMs: Long,
        fetchedAtMs: Long,
        hasActiveConfig: Boolean,
        force: Boolean = false,
    ): Boolean {
        if (force || !hasActiveConfig || fetchedAtMs <= 0L) return true
        val age = nowMs - fetchedAtMs
        return age !in 0 until (UpstreamRoutes.limit("configTtlSec", TTL_MS / 1000L) * 1000L)
    }

    /** generation 必须不小于本机已接受最大值；回滚也必须由服务器发布更大的 generation。 */
    fun generationAccepted(generation: Int, maxGeneration: Int): Boolean =
        generation >= 1 && generation >= maxGeneration

    fun payloadDigest(payload: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(payload.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
}
