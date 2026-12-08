// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.ui

import java.util.concurrent.atomic.AtomicBoolean

/** 每个进程仅允许首页展示一次冷启动开屏。 */
object SplashGate {
    private val coldSplashPending = AtomicBoolean(false)

    fun onApplicationCreated() {
        coldSplashPending.set(true)
    }

    fun consumeColdSplash(): Boolean = coldSplashPending.getAndSet(false)

    fun resetForTests() {
        coldSplashPending.set(false)
    }
}
