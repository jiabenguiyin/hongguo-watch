package com.hongguo.watch.data

import java.util.Locale
import java.util.TimeZone

/**
 * GitHub Releases 检查 / APK 下载镜像策略。
 *
 * 「自动镜像」下 **APK 下载** 与 **检查更新 API** 使用两套独立候选池，禁止混用。
 *
 * - APK：保留 2026-11-29 上海复测全过前缀中仍可用的节点 + GitHub 官方兜底；
 *   默认 **本机测速选优**（`autoSelect=true`）；也可手动钉选节点。
 *   `ghfast.top` 已失效并移除。非大陆直连 GitHub。
 * - Releases API：独立 [API_PROXY_KEYS]（可含未纳入 APK 名单的节点），绝不使用
 *   `gh.meali.top` / `jiashu.1win.eu.org` / 已废的 `ghfast.top`；最后回落官方
 *   `api.github.com`。
 */
object UpdateMirrorPolicy {
    enum class Mode {
        /** 直连 GitHub / api.github.com */
        OFFICIAL,

        /** 前缀代理：默认本机测速自动选优；可钉选手动节点 */
        AUTO,
    }

    data class Node(
        val key: String,
        val base: String,
    )

    data class Preference(
        val mode: Mode,
        val mirrorBase: String,
        /** true = 下载前测速选最优；false = 使用 [mirrorBase] 钉选节点 */
        val autoSelect: Boolean = true,
    )

    const val GITHUB_HOME = "https://github.com/"
    const val DEFAULT_MIRROR_KEY = "cdn.akaere.online"
    const val DEFAULT_MIRROR_BASE = "https://cdn.akaere.online/"

    val DEFAULT_NODE = Node(DEFAULT_MIRROR_KEY, DEFAULT_MIRROR_BASE)

    /** 中国大陆常用时区（不含港台澳）。 */
    private val MAINLAND_TIME_ZONE_IDS: Set<String> = setOf(
        "Asia/Shanghai",
        "Asia/Chongqing",
        "Asia/Harbin",
        "Asia/Urumqi",
        "Asia/Kashgar",
        "PRC",
    )

    /**
     * 大陆 APK 镜像目录 = 自动梯队（上海全过源，已剔除失效的 ghfast.top）。
     * 设置「调整镜像」与故障转移共用此名单；不含任何非全过 / 已废源。
     */
    val PROXY_NODE_KEYS: List<String> = listOf(
        "cdn.akaere.online",
        "gh.monlor.com",
        "fastgit.cc",
        "github.ikgy.top",
        "git.669966.xyz",
        "down.mxw.xx.kg",
        "tvv.tw",
        "gh.my-website.ccwu.cc",
    )

    /**
     * APK 下载备用前缀：默认首选 [DEFAULT_MIRROR_KEY] 之后的全过源，最后回落 GitHub 官方。
     */
    private val DOWNLOAD_FAILOVER_KEYS: List<String> = PROXY_NODE_KEYS.drop(1)

    /**
     * 禁止进入 Releases API 池的节点（历史 APK-only / 已知对 api.github.com 有害）。
     * 即使已移出 APK 目录，仍作守卫，防止误加回 API 池。
     */
    val APK_ONLY_MIRROR_KEYS: Set<String> = setOf(
        "gh.meali.top",
        "jiashu.1win.eu.org",
        "ghfast.top",
    )

    /**
     * 发布 API（api.github.com）独立代理池：与 APK 选中节点 / 上海梯队无关。
     * 可含未纳入 APK 全过名单的节点；禁止写入 [APK_ONLY_MIRROR_KEYS]。
     */
    val API_PROXY_KEYS: List<String> = listOf(
        "ghproxy.imciel.com",
        "gh-proxy.com",
        "cdn.gh-proxy.com",
        "gh.ddlc.top",
        "gh.monlor.com",
    )

    val BUILT_IN_NODES: List<Node> = PROXY_NODE_KEYS.map { key ->
        Node(key = key, base = "https://$key/")
    }

    /** 前缀改写允许的主机：APK 目录 ∪ API 池（API 节点不必出现在 APK 目录）。 */
    private val REWRITE_HOST_KEYS: Set<String> =
        (PROXY_NODE_KEYS + API_PROXY_KEYS).map { it.lowercase() }.toSet()

    /**
     * 是否像中国大陆设备环境（不含港台澳）。
     * 依据系统国家码 `CN`，或大陆时区；不依赖电话权限。
     * 非大陆时 APK 自动镜像会跳过 CN 节点、直连 GitHub。
     */
    fun isLikelyMainlandChina(
        locale: Locale = Locale.getDefault(),
        timeZoneId: String = TimeZone.getDefault().id,
    ): Boolean {
        val country = locale.country.trim().uppercase(Locale.ROOT)
        if (country == "CN") return true
        return timeZoneId.trim() in MAINLAND_TIME_ZONE_IDS
    }

    fun parseMode(raw: String?): Mode = when (raw?.trim()?.uppercase()) {
        Mode.OFFICIAL.name -> Mode.OFFICIAL
        else -> Mode.AUTO
    }

    fun normalizeMirrorBase(raw: String?): String {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty()) return DEFAULT_MIRROR_BASE
        val withScheme = when {
            trimmed.startsWith("https://", ignoreCase = true) -> trimmed
            trimmed.startsWith("http://", ignoreCase = true) -> "https://" + trimmed.removePrefix("http://")
            else -> "https://$trimmed"
        }
        val base = withScheme.trimEnd('/') + "/"
        val host = hostOf(base) ?: return DEFAULT_MIRROR_BASE
        // 仅允许 APK 目录主机；历史 meali / 已废 ghfast 等会回落默认 akaere
        if (PROXY_NODE_KEYS.none { it.equals(host, ignoreCase = true) }) {
            return DEFAULT_MIRROR_BASE
        }
        return "https://$host/"
    }

    fun nodeForBase(base: String): Node {
        val normalized = normalizeMirrorBase(base)
        val host = hostOf(normalized) ?: DEFAULT_MIRROR_KEY
        return BUILT_IN_NODES.firstOrNull { it.key.equals(host, ignoreCase = true) }
            ?: DEFAULT_NODE
    }

    fun displayLabel(
        preference: Preference,
        cachedBestKey: String? = null,
    ): String = when (preference.mode) {
        Mode.OFFICIAL -> "GitHub 官方"
        Mode.AUTO -> {
            if (preference.autoSelect) {
                val best = cachedBestKey
                    ?.trim()
                    ?.takeIf { key -> PROXY_NODE_KEYS.any { it.equals(key, ignoreCase = true) } }
                if (best.isNullOrEmpty()) "自动选优" else "自动 · $best"
            } else {
                nodeForBase(preference.mirrorBase).key
            }
        }
    }

    /**
     * 前缀改写：`https://mirror.example/` + `https://github.com/...`
     * 已是某一允许镜像前缀时原样返回，避免双重包装。
     * 允许主机 = APK 目录 ∪ API 池。
     */
    fun rewrite(url: String, mirrorBase: String): String {
        val original = url.trim()
        if (original.isEmpty()) return original
        if (!isGithubFamilyUrl(original)) return original
        val base = normalizeRewriteBase(mirrorBase).trimEnd('/') + "/"
        if (original.startsWith(base)) return original
        for (key in REWRITE_HOST_KEYS) {
            val prefix = "https://$key/"
            if (original.startsWith(prefix)) return original
        }
        return base + original
    }

    /**
     * 检查更新 / Releases API 候选地址。
     * 与 APK 下载池完全独立：忽略设置中选中的 APK 镜像，
     * 仅使用 [API_PROXY_KEYS]，最后回落官方。
     */
    fun apiCandidateUrls(
        preference: Preference,
        officialApi: String,
    ): List<String> {
        val original = officialApi.trim()
        if (original.isEmpty()) return emptyList()
        if (preference.mode == Mode.OFFICIAL) return listOf(original)

        val out = LinkedHashSet<String>()
        for (key in API_PROXY_KEYS) {
            check(key !in APK_ONLY_MIRROR_KEYS) {
                "API_PROXY_KEYS must not include APK-only mirror: $key"
            }
            out += rewrite(original, "https://$key/")
        }
        out += original
        return out.toList()
    }

    /**
     * APK 下载候选地址。
     * - 官方模式：仅官方 URL
     * - 非大陆：即使自动镜像也只走官方 GitHub（跳过 CN 镜像）
     * - 大陆 + 自动选优：[rankedKeys]（测速结果）→ 未测到的目录节点 → 官方
     * - 大陆 + 手动钉选：钉选节点 →（可选 ranked 其余）→ 静态梯队其余 → 官方
     */
    fun downloadCandidateUrls(
        preference: Preference,
        officialApkUrl: String,
        mainlandChina: Boolean = isLikelyMainlandChina(),
        rankedKeys: List<String>? = null,
    ): List<String> {
        val original = officialApkUrl.trim()
        if (original.isEmpty()) return emptyList()
        if (preference.mode == Mode.OFFICIAL || !mainlandChina) {
            return listOf(original)
        }

        val sanitizedRanked = sanitizeRankedKeys(rankedKeys)
        val out = LinkedHashSet<String>()
        if (preference.autoSelect) {
            val order = if (sanitizedRanked.isNotEmpty()) {
                sanitizedRanked + PROXY_NODE_KEYS.filter { key ->
                    sanitizedRanked.none { it.equals(key, ignoreCase = true) }
                }
            } else {
                PROXY_NODE_KEYS
            }
            for (key in order) {
                out += rewrite(original, "https://$key/")
            }
        } else {
            val selected = normalizeMirrorBase(preference.mirrorBase)
            out += rewrite(original, selected)
            val selectedHost = hostOf(selected)
            for (key in sanitizedRanked) {
                if (key.equals(selectedHost, ignoreCase = true)) continue
                out += rewrite(original, "https://$key/")
            }
            for (key in DOWNLOAD_FAILOVER_KEYS) {
                if (key.equals(selectedHost, ignoreCase = true)) continue
                if (sanitizedRanked.any { it.equals(key, ignoreCase = true) }) continue
                out += rewrite(original, "https://$key/")
            }
        }
        out += original
        return out.toList()
    }

    /** 只保留仍在 APK 目录内的测速名次，去重保序。 */
    fun sanitizeRankedKeys(rankedKeys: List<String>?): List<String> {
        if (rankedKeys.isNullOrEmpty()) return emptyList()
        val out = LinkedHashSet<String>()
        for (raw in rankedKeys) {
            val key = raw.trim()
            if (key.isEmpty()) continue
            val match = PROXY_NODE_KEYS.firstOrNull { it.equals(key, ignoreCase = true) }
                ?: continue
            out += match
        }
        return out.toList()
    }

    fun isGithubFamilyUrl(url: String): Boolean {
        val lower = url.lowercase()
        return lower.startsWith("https://github.com/") ||
            lower.startsWith("http://github.com/") ||
            lower.startsWith("https://api.github.com/") ||
            lower.startsWith("http://api.github.com/") ||
            lower.startsWith("https://objects.githubusercontent.com/") ||
            lower.startsWith("https://release-assets.githubusercontent.com/")
    }

    /** API / APK 共用的前缀主机规范化；非法主机回落 APK 默认。 */
    private fun normalizeRewriteBase(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return DEFAULT_MIRROR_BASE
        val withScheme = when {
            trimmed.startsWith("https://", ignoreCase = true) -> trimmed
            trimmed.startsWith("http://", ignoreCase = true) -> "https://" + trimmed.removePrefix("http://")
            else -> "https://$trimmed"
        }
        val base = withScheme.trimEnd('/') + "/"
        val host = hostOf(base)?.lowercase() ?: return DEFAULT_MIRROR_BASE
        if (host !in REWRITE_HOST_KEYS) return DEFAULT_MIRROR_BASE
        return "https://$host/"
    }

    private fun hostOf(url: String): String? {
        return try {
            val uri = java.net.URI(url)
            uri.host?.lowercase()?.takeIf { it.isNotBlank() }
        } catch (_: Exception) {
            null
        }
    }
}
