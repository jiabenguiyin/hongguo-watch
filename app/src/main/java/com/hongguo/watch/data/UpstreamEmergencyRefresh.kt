// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.data

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * 持续请求失败时提前检查一次远程清单；与 TTL 检查独立，但严格限频。
 * 3 次失败 / 60 秒触发，触发后 10 分钟内不再触发。只在内存中计数，不落盘。
 */
internal class UpstreamFailureBurst(
    private val threshold: Int = 3,
    private val windowMs: Long = 60_000L,
    private val cooldownMs: Long = 10 * 60_000L,
) {
    private val failures = ArrayDeque<Long>()
    private var lastTriggerAt: Long? = null

    fun note(nowMs: Long): Boolean {
        while (failures.isNotEmpty() && nowMs - failures.first() > windowMs) failures.removeFirst()
        if (failures.size >= threshold) failures.removeFirst()
        failures.addLast(nowMs)
        if (failures.size < threshold) return false
        val last = lastTriggerAt
        if (last != null && nowMs - last < cooldownMs) return false
        lastTriggerAt = nowMs
        failures.clear()
        return true
    }
}

internal object UpstreamEmergencyRefresh {
    private val gate = UpstreamFailureBurst()
    private val lock = Any()

    @Volatile private var scope: CoroutineScope? = null
    @Volatile private var store: UpstreamConfigStore? = null

    fun configure(scope: CoroutineScope, store: UpstreamConfigStore) {
        this.scope = scope
        this.store = store
    }

    fun noteFailure() {
        val currentScope = scope ?: return
        val currentStore = store ?: return
        val trigger = synchronized(lock) { gate.note(System.nanoTime() / 1_000_000L) }
        if (trigger) currentScope.launch { currentStore.refreshIfStale(force = true) }
    }
}
