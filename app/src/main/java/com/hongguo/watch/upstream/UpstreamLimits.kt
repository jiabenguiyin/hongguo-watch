// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.upstream

import org.json.JSONObject
import java.util.concurrent.TimeUnit

internal object UpstreamLimits {
    private val bounds = mapOf(
        "contentTimeoutMs" to 3000L..30000L,
        "playbackTimeoutMs" to 800L..6000L,
        "configTtlSec" to 900L..43200L,
        "commentsTtlSec" to 10L..600L,
        "danmakuTtlSec" to 10L..300L,
        "hostCooldownSec" to 10L..600L,
    )

    fun parse(obj: JSONObject): Map<String, Long> = obj.keys().asSequence().associateWith { key ->
        val value = obj.get(key)
        require(value is Int || value is Long)
        (value as Number).toLong().also { require(it in bounds.getValue(key)) }
    }

    fun playbackMs(defaultMs: Long): Long =
        (defaultMs * UpstreamRoutes.limit("playbackTimeoutMs", 2500L) / 2500L).coerceIn(500L, 6000L)
}

/** 仅记录进程内节点状态。冷却节点排到末尾，全冷却时保留原顺序，不发额外探测。 */
internal class ApiHostHealth(private val clock: () -> Long = System::nanoTime) {
    private data class Failure(val count: Int, val last: Long, val until: Long?)
    private val failures = LinkedHashMap<String, Failure>()
    private var generation = -1

    private fun syncGeneration() {
        val current = UpstreamRoutes.generation()
        if (current != generation) {
            generation = current
            failures.clear()
        }
    }

    @Synchronized
    fun reset() = failures.clear()

    @Synchronized
    fun record(host: String, category: String, requestGeneration: Int = UpstreamRoutes.generation()) {
        syncGeneration()
        if (host.isBlank() || requestGeneration != generation || category == "cancelled") return
        val threshold = when (category) {
            "rate_limit" -> 1
            "empty", "timeout", "network", "http_5xx", "schema", "schema_missing", "schema_invalid" -> 2
            else -> { failures.remove(host); return }
        }
        val now = clock()
        val previous = failures[host]
        if (previous?.until != null && now < previous.until) return
        val count = if (previous != null && previous.until == null &&
            now - previous.last in 0..TimeUnit.SECONDS.toNanos(60)) previous.count + 1 else 1
        val until = if (count >= threshold) {
            now + TimeUnit.SECONDS.toNanos(UpstreamRoutes.limit("hostCooldownSec", 60L))
        } else null
        failures[host] = Failure(count, now, until)
        if (failures.size > 64) failures.remove(failures.keys.first())
    }

    @Synchronized
    fun cooling(key: String): Boolean {
        syncGeneration()
        return failures[key]?.until?.let { clock() < it } == true
    }

    @Synchronized
    fun <T> ordered(items: List<T>, host: (T) -> String): List<T> {
        syncGeneration()
        if (failures.isEmpty() || items.size < 2) return items
        val now = clock()
        return items.sortedBy { failures[host(it)]?.until?.let { end -> now < end } == true }
    }

    fun ordered(hosts: List<String>) = ordered(hosts) { it }

    companion object {
        val content = ApiHostHealth()
        val playback = ApiHostHealth()
    }
}
