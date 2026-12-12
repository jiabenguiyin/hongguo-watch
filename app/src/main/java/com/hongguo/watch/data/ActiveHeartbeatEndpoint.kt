// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.data

/**
 * 解析 0.7.1+ 匿名活跃心跳上报地址（在线人数 / DAU / MAU）。
 * 仅拼接 `/terminal/heartbeat`，保留非标准端口；空字符串表示关闭上报。
 */
internal object ActiveHeartbeatEndpoint {
    const val PATH = "/terminal/heartbeat"

    fun resolve(configured: String): String? {
        val raw = configured.trim()
        if (raw.isEmpty()) return null
        val trimmed = raw.trimEnd('/')
        return if (trimmed.endsWith(PATH)) trimmed else trimmed + PATH
    }
}
