// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.data

/** Keep the original host order but try the directory before exhausting all replicas. */
internal object DetailRoutePlan {
    data class Result<T>(val value: T, val usedFallback: Boolean, val triedDirectory: Boolean)

    fun mustStop(error: Exception): Boolean =
        UpstreamTelemetryError.classify(error) in setOf("cancelled", "auth", "rate_limit", "rejected")

    fun <T> resolve(
        hosts: List<String>,
        beforeAttempt: () -> Unit,
        primary: (String) -> T,
        directory: () -> T,
        lastResort: () -> T,
    ): Result<T> {
        var failures = 0
        var last: Exception? = null
        var directoryError: Exception? = null

        fun tryDirectory(): Result<T>? {
            beforeAttempt()
            return try {
                Result(directory(), usedFallback = true, triedDirectory = true)
            } catch (error: Exception) {
                if (mustStop(error)) throw error
                directoryError = error
                null
            }
        }

        for (host in hosts.distinct()) {
            beforeAttempt()
            try {
                return Result(primary(host), usedFallback = false, triedDirectory = directoryError != null)
            } catch (error: Exception) {
                if (mustStop(error)) throw error
                last = error
                // A missing response code or retired path can affect an entire family of
                // replicas. Try the independent directory once before the next replica.
                val category = UpstreamTelemetryError.classify(error)
                val changedContract = category == "schema_missing" || category == "schema_invalid" ||
                    error.message == "HTTP 404" || error.message == "HTTP 405"
                if (BookapiDirectoryDetailParser.shouldUseDirectoryFallback(error) ||
                    changedContract || category in setOf("timeout", "http_5xx")) failures++
                if (changedContract && directoryError == null) tryDirectory()?.let { return it }
            }
            if (failures >= 2 && directoryError == null) tryDirectory()?.let { return it }
        }
        if (failures == 0 && last != null) throw last
        if (directoryError == null) tryDirectory()?.let { return it }
        beforeAttempt()
        return try {
            Result(lastResort(), usedFallback = true, triedDirectory = true)
        } catch (error: Exception) {
            if (mustStop(error)) throw error
            val failure = directoryError ?: throw error
            if (failure !== error) failure.addSuppressed(error)
            throw failure
        }
    }
}
