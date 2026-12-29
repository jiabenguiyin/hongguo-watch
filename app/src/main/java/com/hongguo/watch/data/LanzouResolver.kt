package com.hongguo.watch.data

import com.hongguo.watch.upstream.RequestScope

import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.FormBody
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 蓝奏云分享页 -> 最终 APK 直链的纯 HTTP 解析，用于 App 内自动下载。
 *
 * 2026 年蓝奏云的公开分享页需要依次经过：分享页 iframe（或密码校验）→
 * ajaxfiles.php/ajaxfile.php 换取中间直链 → CDN 的 acw_sc__v2 JS 挑战 →
 * 二次“验证并下载”ajax → 最终 CDN。只处理单文件分享；页面改版、密码错误或
 * 其他异常会抛 [ResolveException]，由调用方回退到内置镜像和浏览器入口。
 *
 * 用户约定：如果以后蓝奏分享设置提取码，只会是 [DEFAULT_PASSWORD]；文案没有写
 * 提取码时也会默认尝试它。
 */
internal object LanzouResolver {
    private const val DEFAULT_PASSWORD = "8888"
    private const val UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/132.0.0.0 Safari/537.36"
    private const val XOR_KEY = "3000176000856006061501533003690027800375"
    private val SHUFFLE = intArrayOf(
        0xf, 0x23, 0x1d, 0x18, 0x21, 0x10, 0x1, 0x26, 0xa, 0x9,
        0x13, 0x1f, 0x28, 0x1b, 0x16, 0x17, 0x19, 0xd, 0x6, 0xb,
        0x27, 0x12, 0x14, 0x8, 0xe, 0x15, 0x20, 0x1a, 0x2, 0x1e,
        0x7, 0x4, 0x11, 0x5, 0x3, 0x1c, 0x22, 0x25, 0xc, 0x24,
    )
    private val ARG1 = Regex("""var\s+arg1\s*=\s*['"]([0-9a-fA-F]+)['"]""")
    private val IFRAME = Regex("""(?is)<iframe[^>]*?\bsrc\s*=\s*["']([^"']+)["']""")
    private val WP_SIGN = Regex("""var\s+wp_sign\s*=\s*['"]([^'"]+)['"]""")
    private val AJAX_DATA = Regex("""var\s+ajaxdata\s*=\s*['"]([^'"]*)['"]""")
    private val KDNS = Regex("""var\s+kdns\s*=\s*(\d+)""")
    private val STAGE1_URL = Regex("""url\s*:\s*['"]([^'"]*ajax[^'"]*)['"]""")
    private val ISNGIS = Regex("""var\s+isngis\s*=\s*['"]([^'"]+)['"]""")
    private val AJAXFILE_URL = Regex("""['"](https?://[^'"]*ajaxfile\.php\?file=\d+[^'"]*)['"]""")
    private val LANOSSO = Regex("""var\s+lanosso\s*=\s*'([^']*)'""")
    private val STAGE2_FILE = Regex("""'file'\s*:\s*'([^']+)'""")
    private val STAGE2_SIGN = Regex("""'sign'\s*:\s*'([^']+)'""")
    private val STAGE2_URL = Regex("""url\s*:\s*'([^']*ajax[^']*)'""")

    data class Resolved(val url: String, val headers: Map<String, String> = emptyMap())

    class ResolveException(message: String) : IOException(message)

    fun resolve(share: LanzouShare, cancel: AtomicBoolean = AtomicBoolean(false)): Resolved {
        checkCancel(cancel)
        val shareUrl = share.url.toHttpUrlOrNull() ?: throw ResolveException("蓝奏链接格式错误")
        val explicitPassword = share.password?.takeIf { it.isNotBlank() }
        val jar = MemoryCookieJar()
        val client = SharedHttpClients.newBuilder()
            .connectionPool(okhttp3.ConnectionPool(0, 1, TimeUnit.SECONDS))
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .callTimeout(25, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .cookieJar(jar)
            .build()

        val shareHtml = getPage(client, shareUrl.toString(), referer = null, stage = "蓝奏分享页")
        checkCancel(cancel)
        val iframeSrc = extractIframe(shareHtml)
        val directStart: HttpUrl
        if (iframeSrc != null) {
            val iframeUrl = shareUrl.resolve(iframeSrc.replace("&amp;", "&"))
                ?: throw ResolveException("蓝奏分享页下载框地址无效")
            directStart = resolveIframeStart(
                client = client,
                iframeUrl = iframeUrl,
                password = explicitPassword,
                cancel = cancel,
            )
        } else {
            directStart = resolvePasswordStart(
                client = client,
                shareUrl = shareUrl,
                shareHtml = shareHtml,
                password = explicitPassword ?: DEFAULT_PASSWORD,
            )
        }
        checkCancel(cancel)
        return resolveFinal(client, jar, directStart, shareUrl, cancel)
    }

    private fun resolveIframeStart(
        client: OkHttpClient,
        iframeUrl: HttpUrl,
        password: String?,
        cancel: AtomicBoolean,
    ): HttpUrl {
        val iframeHtml = getPage(client, iframeUrl.toString(), referer = origin(iframeUrl) + "/", stage = "蓝奏下载框")
        checkCancel(cancel)
        val sign = WP_SIGN.find(iframeHtml)?.groupValues?.get(1)
            ?: throw ResolveException("蓝奏下载框缺少签名")
        val ajaxData = AJAX_DATA.find(iframeHtml)?.groupValues?.get(1).orEmpty()
        val kdns = KDNS.find(iframeHtml)?.groupValues?.get(1) ?: "1"
        val stage1Url = (STAGE1_URL.find(iframeHtml)?.groupValues?.get(1)
            ?: Regex("""/ajaxfiles\.php\?file=\d+""").find(iframeHtml)?.value)
            ?.let { iframeUrl.resolve(it) }
            ?: throw ResolveException("蓝奏下载框缺少接口")
        val form = FormBody.Builder()
            .add("action", "downprocess")
            .add("websignkey", ajaxData)
            .add("signs", ajaxData)
            .add("sign", sign)
            .add("websign", "")
            .add("kd", kdns)
            .add("ves", "1")
        if (!password.isNullOrBlank()) form.add("p", password)
        val stage1 = postJson(
            client = client,
            url = stage1Url.toString(),
            form = form.build(),
            referer = iframeUrl.toString(),
            origin = origin(iframeUrl),
            stage = "蓝奏换链",
        )
        if (optInt(stage1, "zt") != 1) throw ResolveException("蓝奏换链失败（zt=${stage1.optString("zt")}）")
        return directUrlFrom(stage1, fallbackBase = iframeUrl, lanosso = "")
            ?: throw ResolveException("蓝奏换链没有返回下载地址")
    }

    private fun resolvePasswordStart(
        client: OkHttpClient,
        shareUrl: HttpUrl,
        shareHtml: String,
        password: String,
    ): HttpUrl {
        val sign = ISNGIS.find(shareHtml)?.groupValues?.get(1)
            ?: throw ResolveException("蓝奏密码页缺少签名")
        val endpointRaw = AJAXFILE_URL.find(shareHtml)?.groupValues?.get(1)
            ?: Regex("""ajaxfile\.php\?file=\d+""").find(shareHtml)?.value
            ?: throw ResolveException("蓝奏密码页缺少接口")
        val endpoint = shareUrl.resolve(endpointRaw) ?: throw ResolveException("蓝奏密码接口无效")
        val kdns = KDNS.find(shareHtml)?.groupValues?.get(1) ?: "1"
        val lanosso = LANOSSO.find(shareHtml)?.groupValues?.get(1).orEmpty()
        val json = postJson(
            client = client,
            url = endpoint.toString(),
            form = FormBody.Builder()
                .add("action", "downprocess")
                .add("sign", sign)
                .add("kd", kdns)
                .add("p", password)
                .build(),
            referer = shareUrl.toString(),
            origin = origin(shareUrl),
            stage = "蓝奏密码校验",
        )
        if (optInt(json, "zt") != 1) throw ResolveException("蓝奏提取码错误或分享已失效")
        return directUrlFrom(json, fallbackBase = shareUrl, lanosso = lanosso)
            ?: throw ResolveException("蓝奏密码校验没有返回下载地址")
    }

    private fun directUrlFrom(json: JSONObject, fallbackBase: HttpUrl, lanosso: String): HttpUrl? {
        val relative = json.optString("url").trim()
        if (relative.isEmpty()) return null
        if (relative.startsWith("https://", ignoreCase = true) ||
            relative.startsWith("http://", ignoreCase = true)
        ) return relative.toHttpUrlOrNull()
        val dom = json.optString("dom").trim().trimEnd('/')
        val text = if (dom.isNotBlank()) "$dom/file/$relative$lanosso" else "/file/$relative$lanosso"
        return if (dom.isNotBlank()) text.toHttpUrlOrNull() else fallbackBase.resolve(text)
    }

    private fun resolveFinal(
        client: OkHttpClient,
        jar: MemoryCookieJar,
        startUrl: HttpUrl,
        shareUrl: HttpUrl,
        cancel: AtomicBoolean,
    ): Resolved {
        var currentUrl = startUrl
        var stage2Html: String? = null
        for (round in 0..2) {
            checkCancel(cancel)
            val request = Request.Builder()
                .url(currentUrl)
                .header("User-Agent", UA)
                .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                .header("Accept-Language", "zh-CN,zh;q=0.9")
                .header("Referer", origin(shareUrl) + "/")
                .build()
            var directUrl: HttpUrl? = null
            var challenged = false
            RequestScope.execute(client.newCall(request)) { response ->
                if (!response.isSuccessful) throw ResolveException("蓝奏 CDN 返回 HTTP ${response.code}")
                val type = response.header("Content-Type").orEmpty().lowercase()
                if (!type.contains("html") && !type.contains("text/plain")) {
                    directUrl = response.request.url
                } else {
                    val html = response.body?.string().orEmpty()
                    currentUrl = response.request.url
                    if (ARG1.containsMatchIn(html)) {
                        val value = acwScV2Cookie(html) ?: throw ResolveException("蓝奏验证页格式变化")
                        Cookie.parse(response.request.url, "acw_sc__v2=$value; Path=/")?.let(jar::add)
                        challenged = true
                    } else {
                        stage2Html = html
                    }
                }
            }
            directUrl?.let { url ->
                return Resolved(url.toString(), downloadHeaders(jar, url, origin(shareUrl) + "/"))
            }
            if (challenged) continue
            break
        }

        val html = stage2Html ?: throw ResolveException("蓝奏验证未完成")
        val file = STAGE2_FILE.find(html)?.groupValues?.get(1)
            ?: throw ResolveException("蓝奏验证页缺少文件参数")
        val stage2Sign = STAGE2_SIGN.find(html)?.groupValues?.get(1)
            ?: throw ResolveException("蓝奏验证页缺少签名")
        val endpointRaw = STAGE2_URL.find(html)?.groupValues?.get(1) ?: "ajax.php"
        val endpoint = currentUrl.resolve(endpointRaw) ?: throw ResolveException("蓝奏验证接口格式错误")
        var finalUrl: String? = null
        for (el in listOf(2, 1, 3)) {
            checkCancel(cancel)
            val json = postJson(
                client = client,
                url = endpoint.toString(),
                form = FormBody.Builder()
                    .add("file", file)
                    .add("el", el.toString())
                    .add("sign", stage2Sign)
                    .build(),
                referer = currentUrl.toString(),
                origin = origin(currentUrl),
                stage = "蓝奏验证",
            )
            if (optInt(json, "zt") == 1) {
                val url = json.optString("url").trim()
                if (url.startsWith("https://", ignoreCase = true) || url.startsWith("http://", ignoreCase = true)) {
                    finalUrl = url
                    break
                }
            }
        }
        val url = finalUrl ?: throw ResolveException("蓝奏验证失败")
        val httpUrl = url.toHttpUrlOrNull() ?: throw ResolveException("蓝奏最终地址无效")
        return Resolved(url, downloadHeaders(jar, httpUrl, origin(currentUrl) + "/"))
    }

    internal fun acwScV2Cookie(html: String): String? {
        val arg1 = ARG1.find(html)?.groupValues?.get(1) ?: return null
        return acwScV2CookieForArg1(arg1)
    }

    internal fun acwScV2CookieForArg1(arg1: String): String? {
        if (arg1.isEmpty() || arg1.length > SHUFFLE.size || arg1.length % 2 != 0) return null
        val ordered = CharArray(arg1.length)
        var filled = 0
        for (x in arg1.indices) {
            val z = SHUFFLE.indexOf(x + 1)
            if (z >= 0 && z < ordered.size) {
                ordered[z] = arg1[x]
                filled++
            }
        }
        if (filled != arg1.length) return null
        val u = String(ordered)
        val n = minOf(u.length, XOR_KEY.length)
        if (n % 2 != 0) return null
        val out = StringBuilder(n)
        for (i in 0 until n step 2) {
            val a = u.substring(i, i + 2).toIntOrNull(16) ?: return null
            val b = XOR_KEY.substring(i, i + 2).toInt(16)
            out.append((a xor b).toString(16).padStart(2, '0'))
        }
        return out.toString()
    }

    private fun extractIframe(html: String): String? {
        val candidates = IFRAME.findAll(html).map { it.groupValues[1] }.toList()
        return candidates.firstOrNull { it.contains("/fn", ignoreCase = true) } ?: candidates.firstOrNull()
    }

    private fun getPage(client: OkHttpClient, url: String, referer: String?, stage: String): String {
        val builder = Request.Builder()
            .url(url)
            .header("User-Agent", UA)
            .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
            .header("Accept-Language", "zh-CN,zh;q=0.9")
            .header("Upgrade-Insecure-Requests", "1")
        if (referer != null) builder.header("Referer", referer)
        return RequestScope.execute(client.newCall(builder.build())) { response ->
            if (!response.isSuccessful) throw ResolveException("$stage HTTP ${response.code}")
            response.body?.string().orEmpty()
        }
    }

    private fun postJson(
        client: OkHttpClient,
        url: String,
        form: FormBody,
        referer: String,
        origin: String,
        stage: String,
    ): JSONObject {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", UA)
            .header("Accept", "application/json, text/javascript, */*; q=0.01")
            .header("Accept-Language", "zh-CN,zh;q=0.9")
            .header("X-Requested-With", "XMLHttpRequest")
            .header("Origin", origin)
            .header("Referer", referer)
            .post(form)
            .build()
        return RequestScope.execute(client.newCall(request)) { response ->
            if (!response.isSuccessful) throw ResolveException("$stage HTTP ${response.code}")
            val text = response.body?.string().orEmpty()
            runCatching { JSONObject(text) }.getOrElse {
                throw ResolveException("${stage}返回格式变化")
            }
        }
    }

    private fun downloadHeaders(jar: MemoryCookieJar, url: HttpUrl, referer: String): Map<String, String> {
        val headers = LinkedHashMap<String, String>()
        headers["User-Agent"] = UA
        headers["Referer"] = referer
        val cookies = jar.loadForRequest(url)
        if (cookies.isNotEmpty()) headers["Cookie"] = cookies.joinToString("; ") { "${it.name}=${it.value}" }
        return headers
    }

    private fun optInt(json: JSONObject, key: String): Int =
        json.optInt(key, -1).takeIf { it >= 0 } ?: json.optString(key).trim().toIntOrNull() ?: -1

    private fun origin(url: HttpUrl): String {
        val port = if ((url.scheme == "https" && url.port == 443) || (url.scheme == "http" && url.port == 80)) {
            ""
        } else {
            ":${url.port}"
        }
        return "${url.scheme}://${url.host}$port"
    }

    private fun checkCancel(cancel: AtomicBoolean) {
        if (cancel.get()) throw InterruptedException("cancelled")
    }

    private class MemoryCookieJar : CookieJar {
        private val cookies = ArrayList<Cookie>()

        @Synchronized
        override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
            for (cookie in cookies) add(cookie)
        }

        @Synchronized
        override fun loadForRequest(url: HttpUrl): List<Cookie> = cookies.filter { it.matches(url) }

        @Synchronized
        fun add(cookie: Cookie) {
            cookies.removeAll {
                it.name == cookie.name && it.domain == cookie.domain && it.path == cookie.path
            }
            cookies.add(cookie)
        }
    }
}
