// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.data

import android.content.Context
import android.util.Log
import com.hongguo.watch.BuildConfig
import com.hongguo.watch.upstream.UpstreamManifest
import com.hongguo.watch.upstream.UpstreamRoutes
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 远程接口清单：冷启动异步拉取一次，按 app VERSION_CODE 选择 variant。
 * 6 小时 TTL；失败或清单非法时保留上次有效结果，最终兜底是 APK 内置默认值。
 * 只读匿名 GET，不带账号、Cookie 或设备标识。
 */
internal class UpstreamConfigStore(
    context: Context,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val prefs = context.applicationContext
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    init {
        applyCached()
    }

    private fun applyCached(): Boolean {
        val raw = prefs.getString(KEY_RAW, null)
        if (raw.isNullOrBlank()) {
            UpstreamRoutes.install(null, BuildConfig.VERSION_CODE, now() / 1000L)
            return false
        }
        val manifest = UpstreamManifest.parse(raw)
        return UpstreamRoutes.install(manifest, BuildConfig.VERSION_CODE, now() / 1000L)
    }

    suspend fun refreshIfStale(force: Boolean = false) {
        val url = BuildConfig.UPSTREAM_CONFIG_URL
        if (url.isBlank()) return
        val fetchedAt = prefs.getLong(KEY_FETCHED_AT, 0L)
        if (!UpstreamConfigPolicy.shouldFetch(now(), fetchedAt, UpstreamRoutes.revision().isNotEmpty(), force)) {
            return
        }
        val raw = try {
            withContext(Dispatchers.IO) { UpstreamConfigClient.fetch(url) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return
        }
        val manifest = UpstreamManifest.parse(raw) ?: return
        val applied = UpstreamRoutes.install(manifest, BuildConfig.VERSION_CODE, now() / 1000L)
        Log.i(TAG, "remote routes revision=${manifest.revision} version=${BuildConfig.VERSION_CODE} applied=$applied")
        prefs.edit()
            .putString(KEY_RAW, raw)
            .putLong(KEY_FETCHED_AT, now())
            .apply()
        if (!applied) {
            // 没有匹配当前版本的 variant：继续保留内置默认线路，下次冷启动再拉。
            prefs.edit().remove(KEY_FETCHED_AT).apply()
        }
    }

    private companion object {
        const val TAG = "UpstreamRoutes"
        const val PREFS_NAME = "upstream_routes"
        const val KEY_RAW = "manifest_v1"
        const val KEY_FETCHED_AT = "fetched_at_v1"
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
        return age !in 0 until TTL_MS
    }
}
