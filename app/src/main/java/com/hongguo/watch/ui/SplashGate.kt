// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.ui

import java.util.concurrent.atomic.AtomicBoolean

/**
 * 冷启动开屏门闩：每进程仅一次；热启动（同进程再次进 Splash）直接放行到 Main。
 * [notifyHomeReady] 由 Splash 入场结束后回调（开屏不发网），供提前收场。
 */
object SplashGate {
    private val coldSplashPending = AtomicBoolean(false)
    private val homeReady = AtomicBoolean(false)
    @Volatile
    private var homeReadyListener: (() -> Unit)? = null

    fun onApplicationCreated() {
        coldSplashPending.set(true)
        homeReady.set(false)
        homeReadyListener = null
    }

    /** @return true = 本进程应展示冷启动开屏 */
    fun consumeColdSplash(): Boolean = coldSplashPending.getAndSet(false)

    fun isHomeReady(): Boolean = homeReady.get()

    fun notifyHomeReady() {
        if (homeReady.getAndSet(true)) return
        homeReadyListener?.invoke()
    }

    fun setHomeReadyListener(listener: (() -> Unit)?) {
        homeReadyListener = listener
        if (listener != null && homeReady.get()) {
            listener.invoke()
        }
    }

    fun resetForTests() {
        coldSplashPending.set(false)
        homeReady.set(false)
        homeReadyListener = null
    }
}
