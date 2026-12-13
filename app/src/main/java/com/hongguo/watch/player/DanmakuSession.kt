// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.player

import com.hongguo.watch.upstream.DanmakuItem
import com.hongguo.watch.upstream.DanmakuWindow
import com.hongguo.watch.upstream.TimedCommentWindows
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
    private var windows = mutableListOf<DanmakuWindow>()
    private var items = mutableListOf<DanmakuItem>()
    private var fetchJob: Job? = null
    private var lastFetchErrorAt = 0L
    private var onItemsChanged: ((List<DanmakuItem>) -> Unit)? = null

    /** 单集内存条数上限（手表保护）。 */
    private val maxItems = 480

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

    fun clear() {
        fetchJob?.cancel()
        fetchJob = null
        lastFetchErrorAt = 0L
        windows.clear()
        items.clear()
        onItemsChanged?.invoke(emptyList())
    }

    fun currentItems(): List<DanmakuItem> = items.toList()

    fun tick(positionMs: Long, speed: Float = 1f) {
        if (!enabled || seriesId.isBlank() || episodeId.isBlank()) return
        if (fetchJob?.isActive == true) return
        val need = TimedCommentWindows.next(windows, positionMs, durationMs, speed) ?: return
        val now = System.currentTimeMillis()
        if (now - lastFetchErrorAt < 4_000L) return
        // MVP：按覆盖缺口拉窗；窗内 hasMore 翻页留稳健里程碑。首拉用空 cursor。
        val requestSeries = seriesId
        val requestEpisode = episodeId
        val requestDuration = durationMs
        val requestCursor = ""
        fetchJob = scope.launch {
            try {
                val window = withContext(Dispatchers.IO) {
                    fetch(requestSeries, requestEpisode, need, requestDuration, requestCursor)
                }
                mutex.withLock {
                    if (
                        !enabled ||
                        this@DanmakuSession.seriesId != requestSeries ||
                        this@DanmakuSession.episodeId != requestEpisode
                    ) {
                        return@withLock
                    }
                    // 同起点覆盖：替换；否则追加
                    val idx = windows.indexOfFirst { it.startMs == window.startMs && it.nextMs == window.nextMs }
                    if (idx >= 0) windows[idx] = window else windows += window
                    windows.sortBy { it.startMs }
                    if (mergeItems(window.items)) onItemsChanged?.invoke(items.toList())
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // 切集撤销的旧请求也可能以普通 IO 异常结束，不能限流下一集。
                if (isActive) lastFetchErrorAt = System.currentTimeMillis()
            }
        }
    }

    private fun mergeItems(incoming: List<DanmakuItem>): Boolean {
        if (incoming.isEmpty()) return false
        val before = items.size
        val seen = items.mapTo(HashSet(), DanmakuLayout::itemStableKey)
        for (item in incoming) {
            if (!seen.add(DanmakuLayout.itemStableKey(item))) continue
            items += item
        }
        if (items.size == before) return false
        items.sortBy { it.timeMs }
        if (items.size > maxItems) {
            items.subList(0, items.size - maxItems).clear()
        }
        return true
    }
}
