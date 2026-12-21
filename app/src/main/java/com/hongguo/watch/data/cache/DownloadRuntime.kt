// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.data.cache

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import com.hongguo.watch.data.AppContainer
import com.hongguo.watch.player.WatchDecodePolicy
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import java.io.IOException

internal fun AppContainer.offlineQueue(context: Context): OfflineDownloadQueue {
    val note = CacheQualityLabel.EpisodeNote.forDevice(
        WatchDecodePolicy.isFragileSoc(), WatchDecodePolicy.isWatchLike(context),
    )
    return OfflineDownloadQueue(
        store = DownloadQueueStore(File(context.noBackupFilesDir, "offline_downloads.json")),
        cache = videoCache,
        danmaku = { offlineDanmaku.enqueue(it.seriesId, it.episodeId) },
        resolve = { task ->
            val selector = DownloadStreamSelector(
                settingsCap = task.quality,
                confirmAboveCap = { task.allowHigher ?: throw NeedsDownloadApproval(it) },
                selectFromLadder = { error, cap ->
                    repository.selectFromLadder(
                        renditions = error.renditions, maxHeight = cap, preferAvc = true,
                        allowAboveCap = false, offeredQualities = error.offeredQualities,
                    ).stream
                },
                resolve = { episodeId, cap ->
                    repository.stream(
                        task.request.seriesId, episodeId, preferAvc = true, maxHeight = cap,
                        allowAboveCap = false, allowByteVc2 = true,
                    )
                },
            )
            selector.select(task.request.episodeId)?.let { pick ->
                val stream = pick.stream
                if (CacheQualityLabel.exceedsCap(stream.quality, pick.usedMax)) {
                    throw IOException("片源超出已确认的清晰度")
                }
                if (CacheQualityLabel.exceedsCap(stream.quality, task.quality)) {
                    stream.copy(quality = CacheQualityLabel.withEpisodeNote(stream.quality, note))
                } else stream
            }
        },
    )
}

/** 只监听默认网络。大部分手表系统无法通过系统的外网验证，不能用 VALIDATED 作为门槛。 */
internal fun downloadConnectivity(context: Context, wifiOnly: Flow<Boolean>): Flow<DownloadNetwork> {
    val manager = context.getSystemService(ConnectivityManager::class.java)
    return callbackFlow {
        fun publish(capabilities: NetworkCapabilities?) {
            trySend(when {
                capabilities == null || !capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) ->
                    DownloadNetwork.OFFLINE
                capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> DownloadNetwork.READY
                else -> DownloadNetwork.WAIT_WIFI
            })
        }
        // 回调中的 activeNetwork 可能仍是刚断开的网络。失联直接等待，不消耗重试次数。
        publish(manager.getNetworkCapabilities(manager.activeNetwork))
        val listener = object : ConnectivityManager.NetworkCallback() {
            @Volatile private var current: Network? = null

            override fun onAvailable(network: Network) {
                current = network
                // API 24/25 不保证紧跟 onCapabilitiesChanged。
                if (Build.VERSION.SDK_INT < 26) launch {
                    val caps = manager.getNetworkCapabilities(network)
                    if (current == network) publish(caps)
                }
            }

            override fun onLost(network: Network) {
                if (current != null && network != current) return
                current = null
                publish(null)
            }

            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                if (current == network) publish(caps)
            }
        }
        val registered = runCatching { manager.registerDefaultNetworkCallback(listener) }.isSuccess
        if (!registered) launch {
            // 某些精简 ROM 禁用了网络监听，仅在有排队任务时降级检查。
            while (isActive) {
                delay(5_000L)
                publish(manager.getNetworkCapabilities(manager.activeNetwork))
            }
        }
        awaitClose { if (registered) runCatching { manager.unregisterNetworkCallback(listener) } }
    }.combine(wifiOnly) { network, required ->
        if (network == DownloadNetwork.WAIT_WIFI && !required) DownloadNetwork.MOBILE else network
    }
}
