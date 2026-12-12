package com.hongguo.watch.data

import com.hongguo.watch.upstream.cleanUrl
import java.net.URI

/**
 * 封面与评论图片 URL 归一化。App 族常返回 HEIC（fqnovelpic / byteimg），
 * 部分低配手表 ROM 无 HEIC 解码 → Coil 只剩灰占位。
 * 对照公开仓 catalogCover：改写为 JPEG / WebP 变体，并在无法改写或改写失败时保留候选回退。
 */
object CoverUrls {
    private val HEIC_PATH = Regex("""\.heic$|\.heif$""", RegexOption.IGNORE_CASE)
    private val COVER_HOST = Regex(
        """(^|\.)(fqnovelpic\.com|byteimg\.com|pstatp\.com)$""",
        RegexOption.IGNORE_CASE,
    )
    private const val NOVEL_COMMENT_TOS_PREFIX = "/tos-cn-i-1yzifmftcy/"

    fun normalize(raw: String): String {
        val withScheme = toHttps(raw) ?: return ""
        rewriteHeic(withScheme)?.let { return it }
        rewriteSignedTosObject(withScheme)?.let { return it }
        return withScheme.takeUnless { isHeic(it) }.orEmpty()
    }

    /**
     * 评论附图 / 贴纸的有序加载候选链：
     * 1) 优先归一化后的无签名 WebP/JPEG（避开部分签名 CDN 403 与旧 ROM HEIC 失败）；
     * 2) 其次回退到副图归一化 URL；
     * 3) 最后回退到原始 HTTPS URL（覆盖其它 TOS 桶、必须带签名的对象，或 Android 9+ 原生 HEIC）。
     */
    fun candidates(primaryRaw: String, secondaryRaw: String = ""): List<String> {
        val out = LinkedHashSet<String>(4)
        normalize(primaryRaw).takeIf { it.isNotBlank() }?.let { out += it }
        normalize(secondaryRaw).takeIf { it.isNotBlank() }?.let { out += it }
        toHttps(primaryRaw)?.let { out += it }
        toHttps(secondaryRaw)?.let { out += it }
        return out.toList()
    }

    private fun toHttps(raw: String): String? {
        val cleaned = cleanUrl(raw)
        if (cleaned.isBlank()) return null
        return when {
            cleaned.startsWith("https://", ignoreCase = true) -> cleaned
            cleaned.startsWith("http://", ignoreCase = true) ->
                "https://" + cleaned.substring(7)
            cleaned.startsWith("//") -> "https:$cleaned"
            else -> null
        }
    }

    private fun isHeic(url: String): Boolean {
        val path = runCatching { URI(url).path }.getOrNull().orEmpty()
        return HEIC_PATH.containsMatchIn(path) ||
            url.contains(".heic", ignoreCase = true) ||
            url.contains(".heif", ignoreCase = true)
    }

    /**
     * `…/novel-pic/…~….heic` → `https://p3-novel.byteimg.com{base}~tplv-shrink:640:0.image`
     * 评论附图常见 `…/tos-cn-i-1yzifmftcy/…~….heic` → 同桶无签名路径 + expand webp。
     * 其它桶（非 1yzifmftcy）不可套用 `tplv-1yzifmftcy-expand` 模板，否则 CDN 会 403/404。
     */
    private fun rewriteHeic(url: String): String? {
        val uri = runCatching { URI(url) }.getOrNull() ?: return null
        val path = uri.path.orEmpty()
        if (!isHeic(url)) return null
        val host = uri.host.orEmpty()
        if (host.isNotBlank() && !COVER_HOST.containsMatchIn(host)) return null
        if (path.startsWith("/novel-pic/") && path.contains('~')) {
            val base = path.substringBefore('~')
            if (base.isBlank()) return null
            return "https://p3-novel.byteimg.com$base~tplv-shrink:640:0.image"
        }
        if (path.startsWith(NOVEL_COMMENT_TOS_PREFIX) && path.contains('~')) {
            return unsignedTosWebp(path)
        }
        return null
    }

    /**
     * 仅对 1yzifmftcy 桶的签名 CDN（reading-sign / 带 query）改写为无签名 byteimg + expand webp；
     * 其它 TOS 桶保留原始签名 URL（避免跨桶套用模板返回 404）。
     */
    private fun rewriteSignedTosObject(url: String): String? {
        val uri = runCatching { URI(url) }.getOrNull() ?: return null
        val path = uri.path.orEmpty()
        if (!path.startsWith(NOVEL_COMMENT_TOS_PREFIX) || !path.contains('~')) return null
        val host = uri.host.orEmpty()
        if (host.isNotBlank() && !COVER_HOST.containsMatchIn(host)) return null
        if (host.contains("p3-novel.byteimg.com", ignoreCase = true) &&
            !isHeic(url) &&
            uri.query.isNullOrBlank()
        ) {
            return null
        }
        return unsignedTosWebp(path)
    }

    private fun unsignedTosWebp(path: String): String? {
        val base = path.substringBefore('~')
        if (base.isBlank()) return null
        return "https://p3-novel.byteimg.com$base~tplv-1yzifmftcy-expand:800:0:0.webp"
    }
}
