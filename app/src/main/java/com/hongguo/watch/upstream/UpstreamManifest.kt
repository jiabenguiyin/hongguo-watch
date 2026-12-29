// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.upstream

import org.json.JSONArray
import org.json.JSONObject

/**
 * 服务端下发的远程接口清单（schema 1）。
 *
 * 只允许覆盖 host 池、host 相对路径、版本 profile、受限参数和功能开关；拒绝任意 URL、脚本和未知字段。
 * 客户端按自己的 VERSION_CODE 选中一个 variant；找不到匹配、过期或清单非法时整份忽略，
 * 回退到编译进 APK 的默认值。远程清单不能重写响应 schema；那仍需要客户端 Adapter 升级。
 */
internal data class UpstreamProfile(
    val versionCode: String,
    val versionName: String,
)

internal data class UpstreamRouteOverlay(
    val hosts: Map<String, List<String>> = emptyMap(),
    val paths: Map<String, String> = emptyMap(),
    val profiles: Map<String, UpstreamProfile> = emptyMap(),
    val disabled: Set<String> = emptySet(),
    val limits: Map<String, Long> = emptyMap(),
) {
    fun mergedWith(other: UpstreamRouteOverlay): UpstreamRouteOverlay =
        UpstreamRouteOverlay(
            hosts = hosts + other.hosts,
            paths = paths + other.paths,
            profiles = profiles + other.profiles,
            disabled = disabled + other.disabled,
            limits = limits + other.limits,
        )

    val isEmpty: Boolean
        get() = hosts.isEmpty() && paths.isEmpty() && profiles.isEmpty() && disabled.isEmpty() && limits.isEmpty()
}

internal data class UpstreamManifest(
    val schema: Int,
    /** 严格递增的发布代号；客户端用于拒绝旧配置重放。 */
    val generation: Int,
    val revision: String,
    val issuedAt: Long,
    val expiresAt: Long,
    val base: UpstreamRouteOverlay,
    val variants: List<Variant>,
) {
    data class Variant(
        val minVersionCode: Int,
        val maxVersionCode: Int,
        val adapter: Int,
        val overlay: UpstreamRouteOverlay,
    )

    fun select(
        versionCode: Int,
        nowSec: Long = System.currentTimeMillis() / 1000L,
    ): UpstreamRouteOverlay? {
        if (nowSec < issuedAt || nowSec >= expiresAt) return null
        if (variants.isEmpty()) return base.takeIf { !it.isEmpty }?.forClient(versionCode, null)
        val variant = variants.firstOrNull {
            versionCode in it.minVersionCode..it.maxVersionCode && it.adapter == SUPPORTED_ADAPTER
        }
            ?: return null
        return base.mergedWith(variant.overlay).forClient(versionCode, variant)
    }

    // Legacy server templates (including g4 and g6) cover future clients up to 999999.
    // Do not revert 0.8.2+ on cold start, cached install or renewal. A deliberate downgrade
    // must name this exact client and explicitly set the affected profile in its variant.
    private fun UpstreamRouteOverlay.forClient(code: Int, variant: Variant?): UpstreamRouteOverlay {
        if (code < ContentProfile.FIRST_CLIENT || profiles.isEmpty()) return this
        val targeted = variant?.takeIf { it.minVersionCode == code && it.maxVersionCode == code }
        return copy(profiles = profiles.mapValues { (key, profile) ->
            if (targeted?.overlay?.profiles?.containsKey(key) == true ||
                profile.versionCode.toInt() >= ContentProfile.VERSION_CODE.toInt() ||
                ContentProfile.entries.none { it.key == key }
            ) profile else ContentProfile.baseline
        })
    }

    companion object {
        const val SCHEMA = 1
        const val SUPPORTED_ADAPTER = 1
        const val MAX_PAYLOAD_BYTES = 24 * 1024
        private const val MAX_VARIANTS = 8
        private const val MAX_HOSTS = 8
        private const val MAX_PATHS = 64
        private const val MAX_PROFILES = 16
        private const val MAX_DISABLED = 32
        private const val MAX_PATH_LENGTH = 180
        private const val MAX_VALIDITY_SECONDS = 30L * 86_400L
        private val REVISION = Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,63}")
        private val GROUP = Regex("[a-z][a-z0-9_]{0,32}")
        private val PROFILE_KEY = Regex("[a-z][a-z0-9_]{0,20}")
        private val PROFILE_CODE = Regex("[0-9]{5,8}")
        private val PROFILE_NAME = Regex("[0-9]+\\.[0-9]+\\.[0-9]+\\.[0-9]+")
        private val FEATURE = Regex("[a-z][a-z0-9_.-]{0,48}")
        private val HOST = Regex("[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?(?:\\.[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?)+")
        private val ALLOWED_HOST_SUFFIXES = listOf(".fqnovel.com", ".snssdk.com")
        private val PATH = Regex("[A-Za-z0-9][A-Za-z0-9._~:/-]{0,180}")

        fun parse(raw: String): UpstreamManifest? {
            if (raw.isBlank() || raw.toByteArray(Charsets.UTF_8).size > MAX_PAYLOAD_BYTES) return null
            return runCatching {
                val root = JSONObject(raw)
                require(root.optInt("schema", -1) == SCHEMA)
                val generation = root.optInt("generation", -1)
                require(generation >= 1)
                val revision = root.optString("revision").trim()
                require(REVISION.matches(revision))
                val issuedAt = requiredLong(root, "issuedAt")
                val expiresAt = requiredLong(root, "expiresAt")
                require(expiresAt > issuedAt)
                require(expiresAt - issuedAt <= MAX_VALIDITY_SECONDS)
                val base = parseOverlay(root)
                val variantsArray = if (root.has("variants")) root.getJSONArray("variants") else null
                val variants = mutableListOf<Variant>()
                if (variantsArray != null) {
                    require(variantsArray.length() <= MAX_VARIANTS)
                    for (index in 0 until variantsArray.length()) {
                        val item = variantsArray.optJSONObject(index) ?: error("variant")
                        val min = item.optInt("minVersionCode", -1)
                        val max = item.optInt("maxVersionCode", -1)
                        require(min in 0..999_999 && max in min..999_999)
                        val adapter = item.optInt("adapter", -1)
                        require(adapter in 1..999)
                        variants += Variant(min, max, adapter, parseOverlay(item))
                    }
                    variants.forEachIndexed { i, a ->
                        variants.drop(i + 1).forEach { b ->
                            require(a.maxVersionCode < b.minVersionCode || b.maxVersionCode < a.minVersionCode)
                        }
                    }
                }
                require(variants.isNotEmpty() || !base.isEmpty)
                UpstreamManifest(SCHEMA, generation, revision, issuedAt, expiresAt, base, variants)
            }.getOrNull()
        }

        private fun requiredLong(obj: JSONObject, key: String): Long {
            require(obj.has(key) && !obj.isNull(key))
            val value = obj.optLong(key, -1L)
            require(value in 0L..9_999_999_999L)
            return value
        }

        private fun parseOverlay(obj: JSONObject): UpstreamRouteOverlay {
            val hosts = parseHosts(obj.optJSONObject("hosts"))
            val paths = parsePaths(obj.optJSONObject("paths"))
            val profiles = parseProfiles(obj.optJSONObject("profiles"))
            val disabled = parseDisabled(obj.optJSONArray("disabled"))
            val limits = if (obj.has("limits")) UpstreamLimits.parse(obj.getJSONObject("limits")) else emptyMap()
            return UpstreamRouteOverlay(hosts, paths, profiles, disabled, limits)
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

        private fun parseProfiles(obj: JSONObject?): Map<String, UpstreamProfile> {
            if (obj == null) return emptyMap()
            require(obj.length() <= MAX_PROFILES)
            val out = linkedMapOf<String, UpstreamProfile>()
            for (key in obj.keys()) {
                require(PROFILE_KEY.matches(key))
                val item = obj.optJSONObject(key) ?: error("profile")
                val code = item.optString("versionCode").trim()
                val name = item.optString("versionName").trim()
                require(PROFILE_CODE.matches(code) && PROFILE_NAME.matches(name))
                out[key] = UpstreamProfile(code, name)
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
    private data class State(
        val overlay: UpstreamRouteOverlay,
        val revision: String,
        val generation: Int,
        val expiresAt: Long = Long.MAX_VALUE,
        val clock: () -> Long = { System.currentTimeMillis() / 1000L },
    )

    private val builtin = State(UpstreamRouteOverlay(), "", 0)
    @Volatile private var installed = builtin
    private val state: State
        get() {
            val snapshot = installed
            return if (snapshot === builtin || snapshot.clock() < snapshot.expiresAt) snapshot else builtin
        }

    fun install(
        manifest: UpstreamManifest?,
        versionCode: Int = com.hongguo.watch.BuildConfig.VERSION_CODE,
        clock: () -> Long = { System.currentTimeMillis() / 1000L },
        retainOnMiss: Boolean = false,
    ): Boolean {
        val overlay = manifest?.select(versionCode, clock())
        if (overlay == null) {
            if (!retainOnMiss) reset()
            return false
        }
        installed = State(overlay, manifest.revision, manifest.generation, manifest.expiresAt, clock)
        return true
    }

    fun reset() {
        installed = builtin
    }

    fun activeVersion(): Pair<Int, String> = state.let { it.generation to it.revision }

    fun revision(): String = state.revision

    fun generation(): Int = state.generation

    fun hosts(group: String, fallback: List<String>): List<String> {
        val configured = state.overlay.hosts[group]
        return if (configured.isNullOrEmpty()) fallback else configured
    }

    /** 返回不含前导斜杠的 host 相对路径；远程只允许覆盖已知 key。 */
    fun path(default: String): String {
        val key = default.trimStart('/')
        return state.overlay.paths[key] ?: key
    }

    /** 远程覆盖的版本 profile；没有对应覆盖时返回 null，由调用方使用内置默认值。 */
    fun profile(name: String): UpstreamProfile? = state.overlay.profiles[name]

    fun profileOrDefault(name: String, defaultCode: String, defaultName: String): UpstreamProfile =
        profile(name) ?: UpstreamProfile(defaultCode, defaultName)

    fun limit(name: String, fallback: Long): Long = state.overlay.limits[name] ?: fallback

    fun isEnabled(feature: String): Boolean = feature !in state.overlay.disabled
}
