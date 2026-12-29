// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.data

import com.hongguo.watch.upstream.RequestScope
import java.net.SocketTimeoutException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** One cancellable budget per user action, including all alternate hosts and the body read. */
internal object ContentFetch {
    const val PAGE_MS = 15_000L
    const val CHAPTER_MS = 12_000L
    const val PAGE_HOST_MS = 7_000L
    const val CHAPTER_HOST_MS = 6_000L

    suspend fun <T : Any> run(label: String, budgetMs: Long, query: () -> T): T = withContext(Dispatchers.IO) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(budgetMs)
        withTimeoutOrNull(budgetMs) {
            suspendCancellableCoroutine<T> { continuation ->
                val request = RequestScope()
                continuation.invokeOnCancellation { request.cancel() }
                continuation.resumeWith(runCatching {
                    request.run {
                        RequestScope.withDeadline(deadline) {
                            RequestScope.ensureWithinDeadline()
                            query()
                        }
                    }
                })
            }
        } ?: throw SocketTimeoutException("${label}加载超时，请稍后重试")
    }

    fun <T> attempt(limitMs: Long, query: () -> T): T =
        RequestScope.withDeadline(System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(limitMs)) {
            RequestScope.ensureWithinDeadline()
            query()
        }

    fun ensureRetryAllowed(error: Exception) {
        RequestScope.ensureWithinDeadline()
        if (UpstreamTelemetryError.classify(error) in setOf("cancelled", "auth", "rejected", "rate_limit", "http_4xx")) {
            throw error
        }
    }
}
