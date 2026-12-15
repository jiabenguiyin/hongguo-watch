// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.player

import com.hongguo.watch.upstream.DanmakuItem
import com.hongguo.watch.upstream.DanmakuWindow
import com.hongguo.watch.upstream.TimedCommentWindows
import com.hongguo.watch.upstream.TimedComments
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * 播放器侧弹幕会话：窗口预取、合并、限流；关则不拉。
 */
class DanmakuSession(
    private val scope: CoroutineScope,
    private val fetch: suspend (seriesId: String, episodeId: String, startMs: Long, durationMs: Long, cursor: String) -> DanmakuWindow,
) {
    private val mutex = Mutex()
    private var seriesId = ""
    private var episodeId = ""
    private var durationMs = 90_000L
    private var enabled = false
    private val windows = mutableListOf<DanmakuWindow>()
    private var items: List<DanmakuItem> = emptyList()
    private var fetchJob: Job? = null
    private var requestStart: Long? = null
    private var failedStart: Long? = null
    private var lastFetchErrorAt = 0L
    private var onItemsChanged: ((List<DanmakuItem>) -> Unit)? = null

    /** 单集内存条数上限（手表保护）。 */
    private val maxItems = 480
    private val maxWindows = 32

    fun setOnItemsChanged(listener: ((List<DanmakuItem>) -> Unit)?) {
        onItemsChanged = listener
    }

    fun bindEpisode(seriesId: String, episodeId: String, durationMs: Long) {
        val dur = durationMs.coerceIn(1_000L, 86_400_000L)
        if (this.seriesId == seriesId && this.episodeId == episodeId) {
            // 同一集片长从默认估算(90s)更新为播放器实测时长时，仅更新上限，
            // 绝不清掉已拉取的窗口/正在进行的请求，避免开播后再重新拉导致弹幕半路刷出。
            this.durationMs = dur
            return
        }
        clear()
        this.seriesId = seriesId
        this.episodeId = episodeId
        this.durationMs = dur
    }

    fun setEnabled(enabled: Boolean) {
        if (this.enabled == enabled) return
        this.enabled = enabled
        if (!enabled) clear()
    }

    fun stopFetching() {
        fetchJob?.cancel()
        fetchJob = null
        requestStart = null
    }

    fun clear() {
        stopFetching()
        lastFetchErrorAt = 0L
        failedStart = null
        windows.clear()
        items = emptyList()
        onItemsChanged?.invoke(emptyList())
    }

    fun currentItems(): List<DanmakuItem> = items

    fun tick(positionMs: Long, speed: Float = 1f) {
        if (!enabled || seriesId.isBlank() || episodeId.isBlank()) return
        val need = TimedCommentWindows.next(windows, positionMs, durationMs, speed) ?: return
        if (fetchJob?.isActive == true) {
            // Seek into a missing window: don't wait for the old request or let it publish late.
            if (requestStart == need || need > positionMs) return
            stopFetching()
        }
        // If the entire cache is still ahead, wait for a page to pass before prefetching.
        if (need > positionMs && windows.none { it.nextMs <= positionMs || it.startMs > need } &&
            (windows.size >= maxWindows || windows.sumOf { it.items.size } + TimedComments.WINDOW_ITEM_LIMIT > maxItems)
        ) return
        val now = System.currentTimeMillis()
        if (failedStart == need && now - lastFetchErrorAt < 4_000L) return
        requestStart = need
        val requestSeries = seriesId
        val requestEpisode = episodeId
        val requestDuration = durationMs
        fetchJob = scope.launch {
            try {
                val window = withContext(Dispatchers.IO) {
                    fetch(requestSeries, requestEpisode, need, requestDuration, "")
                }
                mutex.withLock {
                    if (
                        !isActive || !enabled ||
                        window.seriesId != requestSeries || window.episodeId != requestEpisode ||
                        this@DanmakuSession.seriesId != requestSeries ||
                        this@DanmakuSession.episodeId != requestEpisode
                    ) {
                        return@withLock
                    }
                    failedStart = null
                    remember(window, positionMs)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // 切集撤销的旧请求也可能以普通 IO 异常结束，不能限流下一集。
                if (isActive) {
                    failedStart = need
                    lastFetchErrorAt = System.currentTimeMillis()
                }
            }
        }
    }

    private fun remember(window: DanmakuWindow, positionMs: Long) {
        windows.removeAll { it.startMs == window.startMs }
        windows.add(window)
        windows.sortBy { it.startMs }
        // Evict content and coverage together. On rewind, keep the new earlier window.
        var count = windows.sumOf { it.items.size }
        while (windows.size > 1 && (windows.size > maxWindows || count > maxItems)) {
            val index = if (windows.first().nextMs <= positionMs) 0 else windows.lastIndex
            count -= windows.removeAt(index).items.size
        }
        val updated = windows.flatMap { it.items }.distinctBy(DanmakuLayout::itemStableKey).sortedBy { it.timeMs }
        if (items == updated) return
        items = updated
        onItemsChanged?.invoke(items)
    }
}
