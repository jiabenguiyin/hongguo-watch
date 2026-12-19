package com.hongguo.watch.data

import com.hongguo.watch.BuildConfig
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * 从 GitHub Releases 拉取最新版并与本地 versionName / versionCode 比较。
 * 按设备 ABI 优先挑选 APK 资源，供本地下载安装。
 */
object UpdateChecker {
    private const val LATEST_API =
        "https://api.github.com/repos/jiabenguiyin/hongguo-watch/releases/latest"
    private const val RELEASES_LIST_API =
        "https://api.github.com/repos/jiabenguiyin/hongguo-watch/releases"
    private const val RELEASES_PAGE =
        "https://github.com/jiabenguiyin/hongguo-watch/releases/latest"

    data class Result(
        val tagName: String,
        val versionName: String,
        val releaseName: String,
        val body: String,
        val htmlUrl: String,
        val apkUrl: String?,
        val apkName: String?,
        val apkSize: Long,
        /** 发布资产 SHA-256（小写 hex）；无则 null */
        val apkSha256: String? = null,
        val isNewer: Boolean,
        val versionCode: Int? = null,
        val lanzou: LanzouShare? = null,
    )

    /** 应用内更新日志列表用（不含 APK 挑选）。 */
    data class ReleaseSummary(
        val tagName: String,
        val versionName: String,
        val releaseName: String,
        val body: String,
        val publishedAt: String,
    )

    private val http: OkHttpClient = SharedHttpClients.newBuilder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(12, TimeUnit.SECONDS)
        .callTimeout(20, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    fun check(
        preferredAbi: String = preferredAbi(),
        apiUrls: List<String> = listOf(LATEST_API),
    ): Result {
        val urls = apiUrls.map { it.trim() }.filter { it.isNotEmpty() }.ifEmpty { listOf(LATEST_API) }
        var lastError: Exception? = null
        for (apiUrl in urls) {
            try {
                return checkOnce(apiUrl, preferredAbi)
            } catch (error: Exception) {
                lastError = error
            }
        }
        throw lastError ?: IllegalStateException("检查更新失败")
    }

    private fun checkOnce(apiUrl: String, preferredAbi: String): Result {
        val request = Request.Builder()
            .url(apiUrl)
            .header("Accept", "application/vnd.github+json")
            .header("User-Agent", "HongguoWatch/${BuildConfig.VERSION_NAME}")
            .get()
            .build()
        http.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                throw IllegalStateException("检查更新失败（HTTP ${response.code}）")
            }
            val body = response.body?.string().orEmpty()
            if (body.isBlank()) throw IllegalStateException("检查更新返回空响应")
            val root = JSONObject(body)
            check(!root.optBoolean("draft") && !root.optBoolean("prerelease")) { "未找到正式发行版本" }
            val tag = root.optString("tag_name").trim()
            if (tag.isBlank()) throw IllegalStateException("未找到发行版本")
            val versionName = normalizeVersionName(tag)
            val picked = pickApkAsset(parseApkAssets(root.optJSONArray("assets")), preferredAbi)
            val htmlUrl = root.optString("html_url").ifBlank { RELEASES_PAGE }
            val releaseName = root.optString("name").ifBlank { tag }
            val notes = root.optString("body").trim()
            val releaseCode = releaseVersionCode(notes)
            val lanzou = LanzouShare.parse(notes)
            val newer = isNewer(
                remoteName = versionName,
                localName = BuildConfig.VERSION_NAME,
                localCode = BuildConfig.VERSION_CODE,
                remoteCode = releaseCode,
            )
            return Result(
                tagName = tag,
                versionName = versionName,
                releaseName = releaseName,
                body = notes,
                htmlUrl = htmlUrl,
                apkUrl = picked?.url,
                apkName = picked?.name,
                apkSize = picked?.size ?: 0L,
                apkSha256 = picked?.sha256,
                isNewer = newer,
                versionCode = releaseCode,
                lanzou = lanzou,
            )
        }
    }

    fun latestApiUrl(): String = LATEST_API

    fun releasesListApiUrl(perPage: Int = 20): String =
        "$RELEASES_LIST_API?per_page=${perPage.coerceIn(1, 30)}"

    fun releasesPageUrl(): String = RELEASES_PAGE

    /**
     * 拉取 Releases 列表，供关于页「历史版本」应用内展示。
     * [apiUrls] 与检查更新相同，可走镜像候选。
     */
    fun listReleases(
        apiUrls: List<String> = listOf(releasesListApiUrl()),
    ): List<ReleaseSummary> {
        val urls = apiUrls.map { it.trim() }.filter { it.isNotEmpty() }
            .ifEmpty { listOf(releasesListApiUrl()) }
        var lastError: Exception? = null
        for (apiUrl in urls) {
            try {
                return listReleasesOnce(apiUrl)
            } catch (error: Exception) {
                lastError = error
            }
        }
        throw lastError ?: IllegalStateException("拉取更新日志失败")
    }

    private fun listReleasesOnce(apiUrl: String): List<ReleaseSummary> {
        val request = Request.Builder()
            .url(apiUrl)
            .header("Accept", "application/vnd.github+json")
            .header("User-Agent", "HongguoWatch/${BuildConfig.VERSION_NAME}")
            .get()
            .build()
        http.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                throw IllegalStateException("拉取更新日志失败（HTTP ${response.code}）")
            }
            val body = response.body?.string().orEmpty()
            if (body.isBlank()) throw IllegalStateException("更新日志返回空响应")
            val root = org.json.JSONArray(body)
            val out = ArrayList<ReleaseSummary>(root.length())
            for (i in 0 until root.length()) {
                val item = root.optJSONObject(i) ?: continue
                if (item.optBoolean("draft", false) || item.optBoolean("prerelease", false)) {
                    continue
                }
                val tag = item.optString("tag_name").trim()
                if (tag.isBlank()) continue
                out += ReleaseSummary(
                    tagName = tag,
                    versionName = normalizeVersionName(tag),
                    releaseName = item.optString("name").ifBlank { tag },
                    body = item.optString("body").trim(),
                    publishedAt = item.optString("published_at").trim(),
                )
            }
            return out
        }
    }

    data class ApkAsset(
        val name: String,
        val url: String,
        val size: Long,
        val sha256: String? = null,
    )

    fun parseApkAssets(assets: org.json.JSONArray?): List<ApkAsset> {
        if (assets == null) return emptyList()
        val out = ArrayList<ApkAsset>(assets.length())
        for (i in 0 until assets.length()) {
            val asset = assets.optJSONObject(i) ?: continue
            val name = asset.optString("name")
            val url = asset.optString("browser_download_url")
            if (!name.endsWith(".apk", ignoreCase = true) || url.isBlank()) continue
            out.add(
                ApkAsset(
                    name = name,
                    url = url,
                    size = asset.optLong("size", 0L),
                    sha256 = parseSha256Digest(asset.optString("digest")),
                ),
            )
        }
        return out
    }

    /** 解析 GitHub asset `digest`（形如 `sha256:deadbeef…`）为小写 hex。 */
    fun parseSha256Digest(raw: String?): String? {
        val value = raw?.trim().orEmpty()
        if (value.isEmpty()) return null
        val hex = when {
            value.startsWith("sha256:", ignoreCase = true) -> value.substring(7)
            else -> return null
        }.trim().lowercase()
        if (hex.length != 64 || hex.any { it !in "0123456789abcdef" }) return null
        return hex
    }

    /**
     * 只选 universal（现行发行唯一包）；历史 Release 若无 universal，
     * 再按设备 ABI，否则取第一个 .apk。
     */
    fun pickApkAsset(assets: List<ApkAsset>, preferredAbi: String): ApkAsset? {
        if (assets.isEmpty()) return null
        var abiMatch: ApkAsset? = null
        var universal: ApkAsset? = null
        for (candidate in assets) {
            if (candidate.name.contains("universal", ignoreCase = true) && universal == null) {
                universal = candidate
            }
            if (preferredAbi.isNotBlank() &&
                candidate.name.contains(preferredAbi, ignoreCase = true) &&
                abiMatch == null
            ) {
                abiMatch = candidate
            }
        }
        return universal ?: abiMatch ?: assets.first()
    }

    /** 去掉前导 v，保留主版本号段。 */
    fun normalizeVersionName(tagOrName: String): String {
        var s = tagOrName.trim()
        if (s.startsWith("v", ignoreCase = true)) s = s.substring(1)
        // 取到空格 / 括号前
        s = s.split(' ', limit = 2).first().trim()
        return s
    }

    // GitHub 不解析 APK 清单。沿用发布页的「Android 7.0+ · versionCode 72 · …」，
    // 也可单独写一行 versionCode: 72。只匹配元数据行，忽略正文中的历史版本号。
    private val releaseCodeLine = Regex(
        """(?:Android\s+\d+(?:\.\d+)*\+?\s*·\s*)?versionCode(?:\s*[:=：]\s*|\s+)([1-9]\d{0,9})(?:\s*·.*)?""",
        RegexOption.IGNORE_CASE,
    )

    internal fun releaseVersionCode(notes: String): Int? = notes.lineSequence()
        .mapNotNull { releaseCodeLine.matchEntire(it.trim())?.groupValues?.get(1) }
        .distinct().singleOrNull()?.toIntOrNull()

    /** 先比较标签。同标签正式包只在内部版本号明确增加时更新，兼容未标注版本号的旧发行页。 */
    fun isNewer(remoteName: String, localName: String, localCode: Int, remoteCode: Int? = null): Boolean {
        val remote = parseVersionParts(remoteName)
        val local = parseVersionParts(localName)
        if (remote != null && local != null) {
            val cmp = compareParts(remote, local)
            if (cmp != 0) return cmp > 0
            val preview = normalizeVersionName(localName).substringBefore('+')
            val stable = normalizeVersionName(remoteName).substringBefore('+')
            if (stable == preview && '-' !in stable) {
                return remoteCode != null && localCode > 0 && remoteCode > localCode
            }
            return preview.endsWith("-dev", ignoreCase = true) && '-' !in stable
        }
        if (remoteName == localName) return false
        // 无法解析时保守：仅当远程名不同且本地 code 偏低时提示打开页面
        return remoteName.isNotBlank() && remoteName != localName && localCode > 0
    }

    private fun parseVersionParts(name: String): IntArray? {
        val core = normalizeVersionName(name).substringBefore('-').substringBefore('+')
        val bits = core.split('.')
        if (bits.isEmpty() || bits.any { it.toIntOrNull() == null }) return null
        return IntArray(bits.size) { bits[it].toInt() }
    }

    private fun compareParts(a: IntArray, b: IntArray): Int {
        val n = maxOf(a.size, b.size)
        for (i in 0 until n) {
            val av = a.getOrElse(i) { 0 }
            val bv = b.getOrElse(i) { 0 }
            if (av != bv) return av.compareTo(bv)
        }
        return 0
    }

    fun preferredAbi(): String {
        val abis = android.os.Build.SUPPORTED_ABIS
        return when {
            abis.any { it.contains("arm64", ignoreCase = true) } -> "arm64-v8a"
            abis.any { it.contains("armeabi", ignoreCase = true) } -> "armeabi-v7a"
            abis.any { it.contains("x86_64", ignoreCase = true) } -> "x86_64"
            else -> abis.firstOrNull().orEmpty()
        }
    }
}
