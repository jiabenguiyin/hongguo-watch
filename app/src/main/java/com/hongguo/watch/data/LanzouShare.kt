package com.hongguo.watch.data

/**
 * Release 文案里的蓝奏云分享链接，用作镜像下载之外的浏览器备用渠道。
 *
 * 蓝奏云分享页有 JS 反爬，直链也是动态的；应用不解析直链，只把维护者提供的
 * 公开分享链接交给浏览器/系统下载器，并由用户按 Release 的 SHA-256 核对。
 *
 * 约定的文案格式（任选一种，提取码可选）：
 *   - **蓝奏云**：https://xxx.lanzou?.com/xxxx
 *     提取码：abcd
 *   - [蓝奏云下载](https://xxx.lanzou?.com/xxxx)
 */
data class LanzouShare(
    val url: String,
    val password: String? = null,
) {
    companion object {
        private val URL_PATTERN = Regex(
            """https?://[^\s<>()\[\]{}"'，。；、]+""",
            RegexOption.IGNORE_CASE,
        )
        private val PASSWORD_PATTERN = Regex(
            """(?:提取码|访问码|蓝奏密码|密码|password|pwd)\s*[：:]\s*([A-Za-z0-9]{2,16})""",
            RegexOption.IGNORE_CASE,
        )
        private val TRAILING = charArrayOf(
            '.', ',', ';', ':', '!', '?', '。', '，', '；', '：', '！', '？',
        )
        private val LANZOU_HOST = Regex(
            """(?:^|\.)(?:lanzou[a-z]*|lanzo[a-z]*|lanzn|ilanzou|lanz[a-z]{0,3})\.(?:com|cn|net|org|top|xyz|vip|cc)(?::\d+)?$""",
            RegexOption.IGNORE_CASE,
        )

        /**
         * 只接受主机确实属于蓝奏云系的链接，避免把同行的 GitHub/发布页链接误当备用渠道。
         * 提取码只看链接行及后 3 行，避免误抓文案其他位置的「密码」。
         */
        fun parse(releaseBody: String): LanzouShare? {
            if (releaseBody.isBlank()) return null
            val lines = releaseBody.lines()
            for ((index, line) in lines.withIndex()) {
                for (match in URL_PATTERN.findAll(line)) {
                    val url = match.value.trimEnd(*TRAILING)
                    if (!isLanzouUrl(url)) continue
                    val nearby = lines.drop(index).take(4).joinToString("\n")
                    val password = PASSWORD_PATTERN.find(nearby)?.groupValues?.getOrNull(1)
                        ?.trim()
                        ?.takeIf { it.isNotEmpty() }
                    return LanzouShare(url = url, password = password)
                }
            }
            return null
        }

        private fun isLanzouUrl(url: String): Boolean {
            val uri = runCatching { java.net.URI(url) }.getOrNull() ?: return false
            val scheme = uri.scheme?.lowercase()
            if (scheme != "http" && scheme != "https") return false
            val host = uri.host ?: return false
            return LANZOU_HOST.containsMatchIn(host)
        }
    }
}
