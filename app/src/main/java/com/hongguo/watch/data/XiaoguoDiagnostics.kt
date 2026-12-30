// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.data

import com.hongguo.watch.player.PlayerDiagLog
import com.hongguo.watch.upstream.XiaoguoRoute
import java.io.IOException
import java.util.concurrent.TimeUnit

/** Diagnostic values come from a small vocabulary. Never include questions, answers or identifiers. */
internal object XiaoguoDiagnostics {
    enum class Outcome { OK, PARAMETERS, AUTH, RATE_LIMIT, REJECTED, TIMEOUT, NETWORK, EMPTY, INVALID, FAILED, CANCELLED }

    fun line(
        route: XiaoguoRoute?, signedIn: Boolean, outcome: Outcome, elapsedMs: Long,
        http: Int? = null, code: Int? = null, cards: Int? = null, saving: Boolean = false,
    ) = buildString {
        append("Xiaoguo op=").append(route?.name?.lowercase() ?: if (saving) "pref_save" else "pref_read")
        append(" mode=").append(if (signedIn) "member" else "guest")
        append(" result=").append(outcome.name.lowercase())
        http?.takeIf { it in 100..599 }?.let { append(" http=").append(it) }
        code?.takeIf { it in -999999..999999 }?.let { append(" code=").append(it) }
        cards?.takeIf { it in 0..100 }?.let { append(" cards=").append(it) }
        append(" ms=").append(elapsedMs.coerceIn(0, 120000))
    }

    fun record(
        route: XiaoguoRoute?, signedIn: Boolean, startNs: Long, outcome: Outcome,
        http: Int? = null, code: Int? = null, cards: Int? = null, saving: Boolean = false,
    ) {
        if (outcome == Outcome.CANCELLED) return
        val message = line(route, signedIn, outcome, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs),
            http, code, cards, saving)
        if (outcome == Outcome.OK) PlayerDiagLog.i(message) else PlayerDiagLog.w(message)
    }

    fun status(http: Int?, code: Int?): Outcome = when {
        http == 401 || http == 403 || code == 401 || code == 403 -> Outcome.AUTH
        http == 429 || code == 429 -> Outcome.RATE_LIMIT
        http == 408 || http == 504 -> Outcome.TIMEOUT
        code == 100103 -> Outcome.PARAMETERS
        http != null && http !in 200..299 -> Outcome.REJECTED
        code != null && code != 0 -> Outcome.REJECTED
        else -> Outcome.OK
    }

    fun kind(error: Throwable): Outcome = when {
        error is XiaoguoFailure -> error.outcome
        error is kotlinx.coroutines.TimeoutCancellationException -> Outcome.TIMEOUT
        error is kotlinx.coroutines.CancellationException -> Outcome.CANCELLED
        error is org.json.JSONException -> Outcome.INVALID
        error is com.hongguo.watch.data.redfruit.RedfruitCloudException && error.authenticationRejected -> Outcome.AUTH
        error is java.io.InterruptedIOException -> Outcome.TIMEOUT
        error is java.net.SocketException -> Outcome.NETWORK
        else -> when (UpstreamTelemetryError.classify(error)) {
            "timeout" -> Outcome.TIMEOUT
            "network" -> Outcome.NETWORK
            "rate_limit" -> Outcome.RATE_LIMIT
            "auth" -> Outcome.AUTH
            "cancelled" -> Outcome.CANCELLED
            "empty" -> Outcome.EMPTY
            "schema", "schema_invalid", "schema_missing" -> Outcome.INVALID
            else -> Outcome.FAILED
        }
    }

    fun explanation(outcome: Outcome, route: XiaoguoRoute?, signedIn: Boolean): String = when (outcome) {
        Outcome.TIMEOUT -> "等待小果超时，请重试"
        Outcome.NETWORK -> "连接中断，请重试"
        Outcome.AUTH -> if (signedIn) "红果账号未通过验证，请重新登录" else "小果暂不支持本次访客请求"
        Outcome.RATE_LIMIT -> "提问过于频繁，稍后再试"
        Outcome.PARAMETERS -> if (route == XiaoguoRoute.SESSION) "小果无法建立会话，问题尚未发送"
            else "小果未接受这次请求，请稍后再试"
        Outcome.EMPTY -> "小果没有返回回答，请重试"
        Outcome.INVALID -> "暂时无法读取小果返回的内容"
        Outcome.REJECTED -> "小果服务未接受请求，请稍后再试"
        Outcome.CANCELLED -> "本次提问已中断"
        else -> if (route == XiaoguoRoute.SESSION) "会话建立失败，问题尚未发送" else "小果暂时无法回答，请稍后再试"
    }
}

internal class XiaoguoFailure(
    val outcome: XiaoguoDiagnostics.Outcome,
    val route: XiaoguoRoute,
    val httpStatus: Int? = null,
    val businessCode: Int? = null,
) : IOException(outcome.name) {
    /**
     * Web-QR (`aid=513755`) sessions are rejected on `ai_search_stream` with HTTP 400/200 and
     * business code `100103` ("invalid app or device" / "param invalid: nil"), while real auth
     * expiry uses 401/403 and rate limiting uses 429.
     */
    val isWebSessionRestricted: Boolean get() =
        outcome == XiaoguoDiagnostics.Outcome.PARAMETERS && businessCode == 100103 &&
            (httpStatus == 400 || httpStatus == 200)

    val invalidSessionParameters: Boolean get() = route == XiaoguoRoute.SESSION && isWebSessionRestricted
}
