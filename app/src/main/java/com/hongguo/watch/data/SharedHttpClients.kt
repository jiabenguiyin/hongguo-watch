// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.data

import okhttp3.ConnectionPool
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

/**
 * 全应用共享的 OkHttp 基底实例：
 * 统一复用底层 ConnectionPool 与 Dispatcher 线程池，并将空闲连接保活缩短至 90 秒
 * （默认 5 分钟），降低手表内存、守护线程数与射频保活开销。
 * 各模块按需调用 [newBuilder] 覆写超时、重定向与拦截器即可。
 */
object SharedHttpClients {
    const val IDLE_KEEP_ALIVE_SECONDS = 90L
    const val MAX_IDLE_CONNECTIONS = 5

    val base: OkHttpClient = OkHttpClient.Builder()
        .connectionPool(ConnectionPool(MAX_IDLE_CONNECTIONS, IDLE_KEEP_ALIVE_SECONDS, TimeUnit.SECONDS))
        .build()

    fun newBuilder(): OkHttpClient.Builder = base.newBuilder()
}
