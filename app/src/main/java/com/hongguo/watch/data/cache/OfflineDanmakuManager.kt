// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.data.cache

import android.util.Log
import com.hongguo.watch.upstream.DanmakuItem
import com.hongguo.watch.upstream.DanmakuWindow
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap

data class DanmakuRefreshResult(
    val total: Int,
    val succeeded: Int,
    val failed: Int,
    val totalItems: Int,
)

/**
 * 离线弹幕下载与更新管理器：
 * - 详情页下载分集时后台并发（限流 2 路）拉取整集弹幕落盘，退出详情页不中断；
 * - 离线页支持一键更新单剧或全部已缓存剧集的旧弹幕（自动清上游 60s 内存缓存以拉取最新）。
 */
class OfflineDanmakuManager(
    val store: DanmakuCacheStore,
    private val fetchWindow: suspend (seriesId: String, episodeId: String, startMs: Long, durationMs: Long) -> DanmakuWindow,
    private val clearUpstreamCache: () -> Unit = {},
    private val durationHintProvider: (seriesId: String, episodeId: String) -> Long? = { _, _ -> null },
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val activeJobs = ConcurrentHashMap<String, Job>()
    private val concurrency = Semaphore(MAX_CONCURRENT_DOWNLOADS)

    fun isDownloading(seriesId: String, episodeId: String): Boolean {
        val id = VideoCacheEntry.cacheId(seriesId, episodeId)
        return activeJobs[id]?.isActive == true
    }

    /** 后台单集拉取并落盘（详情页下载调用）。 */
    fun enqueue(
        seriesId: String,
        episodeId: String,
        forceRefresh: Boolean = false,
    ) {
        val id = VideoCacheEntry.cacheId(seriesId, episodeId)
        if (!forceRefresh && store.has(seriesId, episodeId)) return
        if (activeJobs[id]?.isActive == true) return
        val job = scope.launch {
            try {
                concurrency.withPermit {
                    downloadEpisode(seriesId, episodeId, clearCache = forceRefresh)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (err: Throwable) {
                runCatching { Log.w(TAG, "offline danmaku failed $id: ${err.message}") }
            } finally {
                activeJobs.remove(id)
            }
        }
        activeJobs[id] = job
    }

    /** 拉取单集全部时间窗弹幕并落盘，返回落盘记录。 */
    suspend fun downloadEpisode(
        seriesId: String,
        episodeId: String,
        clearCache: Boolean = false,
    ): CachedDanmakuRecord = withContext(Dispatchers.IO) {
        if (clearCache) clearUpstreamCache()
        val hintedDuration = durationHintProvider(seriesId, episodeId)
            ?.takeIf { it in MIN_DURATION_MS..MAX_DURATION_MS }
        val durationMs = hintedDuration ?: DEFAULT_ESTIMATED_DURATION_MS
        val knownDuration = hintedDuration != null

        val merged = ArrayList<DanmakuItem>()
        val seen = HashSet<String>()
        var cursorMs = 0L
        var windows = 0
        var succeededAtLeastOne = false
        var lastError: Throwable? = null

        while (cursorMs < durationMs && windows < MAX_WINDOWS && merged.size < DanmakuCacheStore.MAX_ITEMS) {
            val window = try {
                fetchWindow(seriesId, episodeId, cursorMs, durationMs)
            } catch (e: CancellationException) {
                throw e
            } catch (err: Throwable) {
                lastError = err
                break
            }
            succeededAtLeastOne = true
            windows++
            for (item in window.items) {
                val key = item.id.ifBlank { "${item.timeMs}:${item.text}" }
                if (seen.add(key)) {
                    merged += item
                }
            }
            val next = window.nextMs
            if (next <= cursorMs || next >= durationMs) break
            // 未知片长时，播过常规短剧 2 分钟且已无弹幕则提前收尾，避免无效请求
            if (!knownDuration && window.items.isEmpty() && next >= ESTIMATED_EMPTY_TAIL_STOP_MS) break
            cursorMs = next
        }

        if (!succeededAtLeastOne && lastError != null) {
            throw lastError
        }
        store.write(seriesId = seriesId, episodeId = episodeId, items = merged)
    }

    /** 批量更新旧弹幕（离线页单剧 / 全部更新调用），可取消并回报进度。 */
    suspend fun refreshBatch(
        targets: List<Pair<String, String>>,
        onProgress: (done: Int, total: Int, succeeded: Int) -> Unit = { _, _, _ -> },
    ): DanmakuRefreshResult = withContext(Dispatchers.IO) {
        if (targets.isEmpty()) {
            return@withContext DanmakuRefreshResult(total = 0, succeeded = 0, failed = 0, totalItems = 0)
        }
        clearUpstreamCache()
        var done = 0
        var succeeded = 0
        var failed = 0
        var totalItems = 0
        val total = targets.size
        for ((seriesId, episodeId) in targets) {
            try {
                val record = concurrency.withPermit {
                    downloadEpisode(seriesId = seriesId, episodeId = episodeId, clearCache = false)
                }
                succeeded++
                totalItems += record.items.size
            } catch (e: CancellationException) {
                throw e
            } catch (err: Throwable) {
                failed++
                runCatching { Log.w(TAG, "refresh danmaku failed $seriesId::$episodeId: ${err.message}") }
            } finally {
                done++
                onProgress(done, total, succeeded)
            }
        }
        DanmakuRefreshResult(
            total = total,
            succeeded = succeeded,
            failed = failed,
            totalItems = totalItems,
        )
    }

    companion object {
        private const val TAG = "OfflineDanmaku"
        private const val MAX_CONCURRENT_DOWNLOADS = 2
        private const val MAX_WINDOWS = 12
        private const val MIN_DURATION_MS = 5_000L
        private const val MAX_DURATION_MS = 3_600_000L
        /** 未读取到本地片长时的默认估算上限（3 分钟，覆盖绝大多数短剧单集）。 */
        private const val DEFAULT_ESTIMATED_DURATION_MS = 180_000L
        private const val ESTIMATED_EMPTY_TAIL_STOP_MS = 120_000L
    }
}
