package com.hongguo.watch.ui

import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.widget.Toast
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.withResumed
import com.hongguo.watch.HongguoWatchApp
import com.hongguo.watch.data.cache.DownloadNetwork
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal class ChapterSelection(
    private val ids: List<String>,
    private val cached: Set<String>,
    private val onSubmit: (Set<String>, () -> Unit) -> Unit,
) {
    private val checked = mutableSetOf<String>()
    val count get() = checked.size
    fun available(index: Int) = ids[index] !in cached
    fun selected(index: Int) = ids[index] in checked
    fun toggle(index: Int) {
        if (available(index) && !checked.add(ids[index])) checked.remove(ids[index])
    }
    fun full(range: IntRange) = range.any(::available) && range.all { !available(it) || selected(it) }
    fun toggleGroup(range: IntRange) {
        val clear = full(range)
        for (index in range) if (available(index)) {
            if (clear) checked.remove(ids[index]) else checked.add(ids[index])
        }
    }
    fun submit(close: () -> Unit) {
        if (checked.isNotEmpty()) onSubmit(ids.filterTo(linkedSetOf()) { it in checked }, close)
    }
}

// 视频队列空闲时不监听网络，不能用它的上次状态判断书籍是否能下载。
internal fun currentNetwork(manager: ConnectivityManager, wifiOnly: Boolean): DownloadNetwork {
    val caps = runCatching { manager.getNetworkCapabilities(manager.activeNetwork) }.getOrNull()
    return when {
        caps == null || !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) -> DownloadNetwork.OFFLINE
        caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> DownloadNetwork.READY
        wifiOnly -> DownloadNetwork.WAIT_WIFI
        else -> DownloadNetwork.MOBILE
    }
}

/** Unknown vendor network state is not proof that the app has no connectivity. */
internal fun android.content.Context.isNetworkOffline(): Boolean = runCatching {
    val manager = getSystemService(ConnectivityManager::class.java) ?: return@runCatching false
    val network = manager.activeNetwork ?: return@runCatching true
    manager.getNetworkCapabilities(network)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == false
}.getOrDefault(false)

internal fun cacheStopReason(network: DownloadNetwork, mobileAllowed: Boolean): String? = when (network) {
    DownloadNetwork.OFFLINE -> "网络已断开，请联网后重试"
    DownloadNetwork.WAIT_WIFI -> "已开启仅 Wi-Fi，请连接 Wi-Fi"
    DownloadNetwork.MOBILE -> if (!mobileAllowed) "已离开 Wi-Fi，缓存已停止" else null
    DownloadNetwork.READY -> null
}

internal data class CacheChapter(val id: String, val label: String, val cached: Boolean)

/** 目录只加载一次。整本从第一章补齐，手选按章节 ID 跨组保留。 */
internal fun WatchDisplayActivity.selectCacheChapters(
    whole: Boolean,
    bookTitle: String,
    currentId: String?,
    tone: String? = null,
    load: suspend () -> List<CacheChapter>,
    enqueue: (ids: Set<String>, allowMobile: Boolean) -> Unit,
) {
    val activity = this
    val manager = application.getSystemService(ConnectivityManager::class.java)
    val settings = (application as HongguoWatchApp).container.settings
    var wifiOnly = true
    val title = if (whole) "整本缓存" else "选章缓存"
    fun toast(text: String) = Toast.makeText(activity, text, Toast.LENGTH_SHORT).show()
    fun confirm(ids: Set<String>, close: () -> Unit) {
        val initial = currentNetwork(manager, wifiOnly)
        val mobile = initial == DownloadNetwork.MOBILE
        cacheStopReason(initial, mobile)?.let { toast(it); return }
        val dialog = WatchPanel(activity, title)
        dialog.message(buildString {
            append("《$bookTitle》")
            if (tone != null) append("\n音色 · $tone")
            append("\n本次缓存 ${ids.size} 章，跳过已存章节。")
            if (mobile) append("\n当前使用流量，建议连接 Wi-Fi。")
            if (tone != null) append("\n音频占用空间较大，请留意剩余空间。")
        })
        dialog.actions("开始缓存") {
            dialog.dismiss()
            val reason = cacheStopReason(currentNetwork(manager, wifiOnly), mobile)
            if (reason != null) toast(reason) else {
                close()
                enqueue(ids, mobile)
            }
        }
        dialog.show()
    }

    val wait = WatchPanel(activity, title).apply { message("正在加载目录…"); show() }
    val job = lifecycleScope.launch {
        val rows = try {
            wifiOnly = settings.wifiOnlyNow()
            val reason = cacheStopReason(currentNetwork(manager, wifiOnly), mobileAllowed = true)
            if (reason != null) {
                wait.dismiss()
                toast(reason)
                return@launch
            }
            withContext(Dispatchers.IO) { load().filter { it.id.isNotBlank() }.distinctBy { it.id } }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            emptyList()
        }
        lifecycle.withResumed {
            if (!wait.isShowing || isFinishing) return@withResumed
            wait.dismiss()
            when {
                rows.isEmpty() -> toast("未能获取章节目录，请稍后重试")
                rows.all { it.cached } -> toast("本书已全部缓存")
                whole -> confirm(rows.filterNot { it.cached }.mapTo(linkedSetOf()) { it.id }) {}
                else -> {
                    val selection = ChapterSelection(
                        rows.map { it.id }, rows.filter { it.cached }.mapTo(hashSetOf()) { it.id }, ::confirm,
                    )
                    chapterDirectory(
                        size = rows.size,
                        current = rows.indexOfFirst { it.id == currentId }.coerceAtLeast(0),
                        title = title,
                        label = { rows[it].label },
                        batch = selection,
                    ) {}
                }
            }
        }
    }
    wait.setOnCancelListener { job.cancel() }
}
