// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.upstream

import org.json.JSONArray
import org.json.JSONObject

/**
 * 服务端下发的远程接口清单（schema 1）。
 *
 * 只允许覆盖 host 池、host 相对路径和功能开关；拒绝任意 URL、脚本和未知字段。
 * 客户端按自己的 VERSION_CODE 选中一个 variant；找不到匹配、过期或清单非法时整份忽略，
 * 回退到编译进 APK 的默认值。远程清单不能重写响应 schema；那仍需要客户端 Adapter 升级。
 */
internal data class UpstreamRouteOverlay(
    val hosts: Map<String, List<String>> = emptyMap(),
    val paths: Map<String, String> = emptyMap(),
    val disabled: Set<String> = emptySet(),
) {
    fun mergedWith(other: UpstreamRouteOverlay): UpstreamRouteOverlay =
        UpstreamRouteOverlay(
            hosts = hosts + other.hosts,
            paths = paths + other.paths,
            disabled = disabled + other.disabled,
        )

    val isEmpty: Boolean
        get() = hosts.isEmpty() && paths.isEmpty() && disabled.isEmpty()
}

internal data class UpstreamManifest(
    val schema: Int,
    val revision: String,
    val issuedAt: Long?,
    val expiresAt: Long?,
    val base: UpstreamRouteOverlay,
    val variants: List<Variant>,
) {
    data class Variant(
        val minVersionCode: Int,
        val maxVersionCode: Int,
        val overlay: UpstreamRouteOverlay,
    )

    fun select(
        versionCode: Int,
        nowSec: Long = System.currentTimeMillis() / 1000L,
    ): UpstreamRouteOverlay? {
        if (expiresAt != null && nowSec > expiresAt) return null
        if (variants.isEmpty()) return base.takeIf { !it.isEmpty }
        val variant = variants.firstOrNull { versionCode in it.minVersionCode..it.maxVersionCode }
            ?: return null
        return base.mergedWith(variant.overlay)
    }

    companion object {
        const val SCHEMA = 1
        const val MAX_BYTES = 32 * 1024
        private const val MAX_VARIANTS = 8
        private const val MAX_HOSTS = 8
        private const val MAX_PATHS = 64
        private const val MAX_DISABLED = 32
        private const val MAX_PATH_LENGTH = 180
        private val REVISION = Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,63}")
        private val GROUP = Regex("[a-z][a-z0-9_]{0,32}")
        private val FEATURE = Regex("[a-z][a-z0-9_.-]{0,48}")
        private val HOST = Regex("[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?(?:\\.[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?)+")
        private val ALLOWED_HOST_SUFFIXES = listOf(".fqnovel.com", ".snssdk.com")
        private val PATH = Regex("[A-Za-z0-9][A-Za-z0-9._~:/-]{0,180}")

        fun parse(raw: String): UpstreamManifest? {
            if (raw.isBlank() || raw.length > MAX_BYTES) return null
            return runCatching {
                val root = JSONObject(raw)
                require(root.optInt("schema", -1) == SCHEMA)
                val revision = root.optString("revision").trim()
                require(REVISION.matches(revision))
                val issuedAt = optionalLong(root, "issuedAt")
                val expiresAt = optionalLong(root, "expiresAt")
                if (issuedAt != null && expiresAt != null) require(expiresAt >= issuedAt)
                val base = parseOverlay(root)
                val variantsArray = root.optJSONArray("variants")
                val variants = mutableListOf<Variant>()
                if (variantsArray != null) {
                    require(variantsArray.length() <= MAX_VARIANTS)
                    for (index in 0 until variantsArray.length()) {
                        val item = variantsArray.optJSONObject(index) ?: error("variant")
                        val min = item.optInt("minVersionCode", -1)
                        val max = item.optInt("maxVersionCode", -1)
                        require(min in 0..999_999 && max in min..999_999)
                        variants += Variant(min, max, parseOverlay(item))
                    }
                    variants.forEachIndexed { i, a ->
                        variants.drop(i + 1).forEach { b ->
                            require(a.maxVersionCode < b.minVersionCode || b.maxVersionCode < a.minVersionCode)
                        }
                    }
                }
                require(variants.isNotEmpty() || !base.isEmpty)
                UpstreamManifest(SCHEMA, revision, issuedAt, expiresAt, base, variants)
            }.getOrNull()
        }

        private fun optionalLong(obj: JSONObject, key: String): Long? {
            if (!obj.has(key) || obj.isNull(key)) return null
            val value = obj.optLong(key, -1L)
            require(value in 0L..9_999_999_999L)
            return value
        }

        private fun parseOverlay(obj: JSONObject): UpstreamRouteOverlay {
            val hosts = parseHosts(obj.optJSONObject("hosts"))
            val paths = parsePaths(obj.optJSONObject("paths"))
            val disabled = parseDisabled(obj.optJSONArray("disabled"))
            return UpstreamRouteOverlay(hosts, paths, disabled)
        }

        private fun parseHosts(obj: JSONObject?): Map<String, List<String>> {
            if (obj == null) return emptyMap()
            require(obj.length() <= 20)
            val out = linkedMapOf<String, List<String>>()
            for (key in obj.keys()) {
                require(GROUP.matches(key))
                val array = obj.optJSONArray(key) ?: error("host list")
                require(array.length() in 1..MAX_HOSTS)
                val hosts = buildList {
                    for (i in 0 until array.length()) {
                        val host = array.optString(i).trim().lowercase()
                        require(validHost(host))
                        if (host !in this) add(host)
                    }
                }
                require(hosts.isNotEmpty())
                out[key] = hosts
            }
            return out
        }

        private fun parsePaths(obj: JSONObject?): Map<String, String> {
            if (obj == null) return emptyMap()
            require(obj.length() <= MAX_PATHS)
            val out = linkedMapOf<String, String>()
            for (key in obj.keys()) {
                val value = obj.optString(key).trim()
                require(validPath(key) && validPath(value))
                out[key] = value
            }
            return out
        }

        private fun parseDisabled(array: JSONArray?): Set<String> {
            if (array == null) return emptySet()
            require(array.length() <= MAX_DISABLED)
            return buildSet {
                for (i in 0 until array.length()) {
                    val feature = array.optString(i).trim()
                    require(FEATURE.matches(feature))
                    add(feature)
                }
            }
        }

        private fun validHost(host: String): Boolean =
            host.length in 4..253 &&
                HOST.matches(host) &&
                ALLOWED_HOST_SUFFIXES.any { host.endsWith(it) }

        private fun validPath(path: String): Boolean =
            path.length in 1..MAX_PATH_LENGTH &&
                PATH.matches(path) &&
                !path.startsWith("/") &&
                !path.contains("..") &&
                !path.contains("//")

    }
}

/** 当前进程生效的远程覆盖；未安装/安装失败时所有调用回退到内置值。 */
internal object UpstreamRoutes {
    private data class State(val overlay: UpstreamRouteOverlay, val revision: String)

    @Volatile private var state = State(UpstreamRouteOverlay(), "")

    fun install(
        manifest: UpstreamManifest?,
        versionCode: Int = com.hongguo.watch.BuildConfig.VERSION_CODE,
        nowSec: Long = System.currentTimeMillis() / 1000L,
    ): Boolean {
        val overlay = manifest?.select(versionCode, nowSec)
        if (overlay == null) {
            state = State(UpstreamRouteOverlay(), "")
            return false
        }
        state = State(overlay, manifest.revision)
        return true
    }

    fun reset() {
        state = State(UpstreamRouteOverlay(), "")
    }

    fun revision(): String = state.revision

    fun hosts(group: String, fallback: List<String>): List<String> {
        val configured = state.overlay.hosts[group]
        return if (configured.isNullOrEmpty()) fallback else configured
    }

    /** 返回不含前导斜杠的 host 相对路径；远程只允许覆盖已知 key。 */
    fun path(default: String): String {
        val key = default.trimStart('/')
        return state.overlay.paths[key] ?: key
    }

    fun isEnabled(feature: String): Boolean = feature !in state.overlay.disabled
}
