package com.hongguo.watch.data

import java.util.Locale
import java.util.TimeZone

/**
 * GitHub Releases 检查 / APK 下载镜像策略。
 *
 * APK 下载与检查更新 API 使用两套独立候选池。
 *
 * - APK：使用已验证的内置下载节点和 GitHub 官方源。
 *   自动模式按地区选择默认线路。手动选择或测速可以指定首选节点。
 * - Releases API：独立 [API_PROXY_KEYS]（可含未纳入 APK 名单的节点），绝不使用
 *   `gh.meali.top` / `jiashu.1win.eu.org` / `ghfast.top`，最后回落官方
 *   `api.github.com`。
 */
object UpdateMirrorPolicy {
    enum class Mode {
        /** 直连 GitHub / api.github.com */
        OFFICIAL,

        /** 大陆设备优先使用镜像，其他设备直连 GitHub。 */
        AUTO,

        /** 优先使用测速或手动选中的节点，失败时尝试其它线路。 */
        PREFERRED,
    }

    data class Node(
        val key: String,
        val base: String,
    )

    data class Preference(
        val mode: Mode,
        val mirrorBase: String,
    )

    const val GITHUB_HOME = "https://github.com/"
    const val DEFAULT_MIRROR_KEY = "gh.acmsz.top"
    const val DEFAULT_MIRROR_BASE = "https://$DEFAULT_MIRROR_KEY/"

    val OFFICIAL_NODE = Node("github.com", GITHUB_HOME)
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

    /** APK 下载镜像，按默认回退顺序排列。测速和手动选择共用该目录。 */
    val PROXY_NODE_KEYS: List<String> = listOf(
        DEFAULT_MIRROR_KEY,
        "ghfast.top",
        "jiashu.1win.eu.org",
        "777.z321.cc.cd",
        "g.z321.cc.cd",
        "gh.chjina.com",
        "g.blfrp.cn",
        "gh.idayer.com",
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
     * 限制为 APK 下载用途的节点。保留已下线镜像的限制，防止误加入 API 池。
     */
    val APK_ONLY_MIRROR_KEYS: Set<String> = setOf(
        "gh.meali.top",
        "jiashu.1win.eu.org",
        "ghfast.top",
    )

    /**
     * 发布 API（api.github.com）的独立代理池。
     * 检查更新使用此池，排除 [APK_ONLY_MIRROR_KEYS]。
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
        Mode.PREFERRED.name -> Mode.PREFERRED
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
        // 只保存官方源及内置 APK 镜像。
        if (host == OFFICIAL_NODE.key) return GITHUB_HOME
        if (host !in PROXY_NODE_KEYS) {
            return DEFAULT_MIRROR_BASE
        }
        return "https://$host/"
    }

    fun nodeForBase(base: String): Node {
        val normalized = normalizeMirrorBase(base)
        if (normalized == GITHUB_HOME) return OFFICIAL_NODE
        return BUILT_IN_NODES.firstOrNull { it.base == normalized } ?: DEFAULT_NODE
    }

    fun displayLabel(preference: Preference): String {
        val node = selectedDownloadNode(preference)
        return if (node == OFFICIAL_NODE) "GitHub 官方" else node.key
    }

    private fun selectedDownloadNode(preference: Preference): Node {
        if (preference.mode == Mode.OFFICIAL) return OFFICIAL_NODE
        val node = nodeForBase(preference.mirrorBase)
        return if (preference.mode == Mode.AUTO && node == OFFICIAL_NODE) DEFAULT_NODE else node
    }

    /**
     * 前缀改写：`https://mirror.example/` + `https://github.com/...`
     * 已是某一允许镜像前缀时原样返回，避免双重包装。
     * 允许主机 = APK 目录 ∪ API 池，选择 GitHub 时直接使用原地址。
     */
    fun rewrite(url: String, mirrorBase: String): String {
        val original = url.trim()
        if (original.isEmpty()) return original
        if (!isGithubFamilyUrl(original)) return original
        val base = normalizeRewriteBase(mirrorBase).trimEnd('/') + "/"
        if (base == GITHUB_HOME || original.startsWith(base)) return original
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
     * - 非大陆自动模式：仅官方 URL
     * - 其余：选中节点 → 其它内置镜像 → 尚未尝试的官方 URL
     */
    fun downloadCandidateUrls(
        preference: Preference,
        officialApkUrl: String,
        mainlandChina: Boolean = isLikelyMainlandChina(),
    ): List<String> {
        val original = officialApkUrl.trim()
        if (original.isEmpty()) return emptyList()
        if (preference.mode == Mode.OFFICIAL || (preference.mode == Mode.AUTO && !mainlandChina)) {
            return listOf(original)
        }

        val selected = selectedDownloadNode(preference)
        val out = LinkedHashSet<String>()
        out += rewrite(original, selected.base)
        for (node in BUILT_IN_NODES) {
            out += rewrite(original, node.base)
        }
        out += original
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
        val host = hostOf(base) ?: return DEFAULT_MIRROR_BASE
        if (host == OFFICIAL_NODE.key) return GITHUB_HOME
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
