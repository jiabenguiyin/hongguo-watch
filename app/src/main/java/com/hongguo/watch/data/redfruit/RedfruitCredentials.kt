package com.hongguo.watch.data.redfruit

internal data class RedfruitCredentials(val cookie: String, val token: String = "") {
    override fun toString(): String = "RedfruitCredentials(redacted)"
}

/** 评论/剧评列表请求附带的账号鉴权（勿日志打印）。 */
internal data class RedfruitCommentListAuth(
    val cookieHeader: String,
    val token: String = "",
) {
    override fun toString(): String = "RedfruitCommentListAuth(redacted)"
}
