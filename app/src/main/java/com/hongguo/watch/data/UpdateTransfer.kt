// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.data

import com.hongguo.watch.upstream.RequestScope
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** 每次点下载只关联这一轮请求，换源时同时中止等待响应、读取正文和后续重试。 */
internal class UpdateTransfer {
    private val scope = RequestScope()
    val stopped = AtomicBoolean(false)

    fun cancel() {
        stopped.set(true)
        scope.cancel()
    }

    fun <T> run(block: () -> T): T = scope.run(block)

    // 解析页面的各次请求共用预算，实际 APK 下载只设读超时，不限制慢速下载总时长。
    fun <T> resolve(block: () -> T): T = run {
        RequestScope.withDeadline(System.nanoTime() + TimeUnit.SECONDS.toNanos(18), block)
    }
}

/** 二维码只带公开发布页。不要透传镜像、服务端返回的临时下载地址或提取码。 */
internal object UpdatePhoneLinks {
    private val tag = Regex("""v?\d{1,4}\.\d{1,4}\.\d{1,4}(?:-[a-zA-Z0-9.]{1,20})?""")
    private val publicShare = Regex("""https://zdmx233\.lanzoub\.com/[a-zA-Z0-9]{3,48}""")

    fun github(tagName: String?): String {
        val latest = UpdateChecker.releasesPageUrl()
        return if (tagName != null && tag.matches(tagName)) latest.removeSuffix("latest") + "tag/" + tagName
        else latest
    }

    fun lanzou(share: LanzouShare?): String? =
        share?.takeIf { it.password.isNullOrBlank() && publicShare.matches(it.url) }?.url
}
