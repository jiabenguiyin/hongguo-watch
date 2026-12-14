// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.data

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * 解析 0.7.1+ 匿名活跃心跳上报地址（在线人数 / DAU / MAU）。
 * 仅拼接 `/terminal/heartbeat`，保留非标准端口；空字符串表示关闭上报。
 */
internal object ActiveHeartbeatEndpoint {
    const val PATH = "/terminal/heartbeat"

    fun resolve(configured: String): String? {
        val url = configured.trim().toHttpUrlOrNull() ?: return null
        if (!url.isHttps || url.username.isNotEmpty() || url.password.isNotEmpty() ||
            url.query != null || url.fragment != null
        ) return null
        val path = url.encodedPath.trimEnd('/')
        return url.newBuilder().encodedPath(if (path.endsWith(PATH)) path else path + PATH).build().toString()
    }

    /** 规范化设备型号（品牌 + 型号去重，仅保留可打印字符，最长 48 字）。 */
    fun formatDeviceModel(brand: String, model: String): String {
        val cleanModel = cleanToken(model)
        val cleanBrand = cleanToken(brand)
        val genericBrand = cleanBrand.lowercase() in setOf("", "generic", "unknown", "android")
        val combined = when {
            cleanModel.isEmpty() -> if (genericBrand) "" else cleanBrand
            genericBrand -> cleanModel
            cleanModel.startsWith(cleanBrand, ignoreCase = true) -> cleanModel
            else -> "$cleanBrand $cleanModel"
        }
        return combined.take(MAX_MODEL_LENGTH).trim()
    }

    private fun cleanToken(raw: String): String =
        raw.replace(Regex("""[\p{Cntrl}\s]+"""), " ").trim()

    private const val MAX_MODEL_LENGTH = 48
}
