// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.data.cache

import com.hongguo.watch.data.model.StreamInfo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONException
import java.io.IOException
import java.util.UUID

internal enum class DownloadNetwork { READY, OFFLINE, WAIT_WIFI }
internal enum class DownloadStep { RESOLVING, WRITING, RETRY }
internal data class DownloadProgress(
    val id: String,
    val step: DownloadStep,
    val bytes: Long = 0,
    val total: Long = -1,
    val retry: Int = 0,
)

internal class NeedsDownloadApproval(val height: Int) : Exception()

/**
 * 任务属于应用，不持有 Activity。先保存整批选集，轮到该集再取流；进程重启后只重做未完成的集。
 * 手表一次处理一集，避免同时解密多份视频或让后面的播放地址在排队时过期。
 */
internal class OfflineDownloadQueue(
    private val store: DownloadQueueStore,
    private val cache: VideoCacheManager,
    private val resolve: suspend (DownloadTask) -> StreamInfo?,
    private val danmaku: (VideoCacheRequest) -> Unit,
    private val retryDelays: List<Long> = listOf(1_500L, 4_500L),
) {
    private val lock = Mutex()
    private var restored = false
    private val mutableTasks = MutableStateFlow<List<DownloadTask>>(emptyList())
    private val mutableProgress = MutableStateFlow<DownloadProgress?>(null)
    private val mutableNetwork = MutableStateFlow(DownloadNetwork.OFFLINE)
    private val mutableSaveFailed = MutableStateFlow(false)
    val tasks = mutableTasks.asStateFlow()
    val progress = mutableProgress.asStateFlow()
    val network = mutableNetwork.asStateFlow()
    val saveFailed = mutableSaveFailed.asStateFlow()
    val hasWork = tasks.map { list -> list.any { it.status == DownloadStatus.QUEUED } }.distinctUntilChanged()

    /** 只有存在可执行任务时才注册网络回调。断网/切到流量时立即取消正在执行的网络请求。 */
    fun start(scope: CoroutineScope, connectivity: Flow<DownloadNetwork>) = scope.launch(Dispatchers.IO) {
        edit { it }
        hasWork.collectLatest { active ->
            if (!active) return@collectLatest
            connectivity.distinctUntilChanged().collectLatest { state ->
                mutableNetwork.value = state
                if (state == DownloadNetwork.READY) {
                    tasks.map { list ->
                        val running = progress.value?.id
                        list.firstOrNull { it.id == running && it.status == DownloadStatus.QUEUED }
                            ?: list.firstOrNull { it.status == DownloadStatus.QUEUED }
                    }.distinctUntilChangedBy { it?.let { task -> task.batch to task.id } }
                        .collectLatest { task -> if (task != null) execute(task) }
                }
            }
        }
    }

    /** 串行写入，分块进度只发布到内存。页面退出不会中断已经确认的保存。 */
    private suspend fun edit(change: (List<DownloadTask>) -> List<DownloadTask>) =
        withContext(Dispatchers.IO + NonCancellable) {
            lock.withLock {
                var reconcile = false
                if (!restored) {
                    val saved = try {
                        store.read()
                    } catch (_: JSONException) {
                        mutableSaveFailed.value = true
                        emptyList()
                    } catch (_: IOException) {
                        mutableSaveFailed.value = true
                        emptyList()
                    }
                    val ready = cache.listReady().mapTo(hashSetOf()) { it.id }
                    mutableTasks.value = saved.filterNot { it.id in ready }
                    reconcile = mutableTasks.value.size != saved.size
                    restored = true
                }
                val previous = tasks.value
                val next = change(previous)
                if (reconcile || next != previous) {
                    try {
                        store.write(next)
                        mutableSaveFailed.value = false
                    } catch (_: IOException) {
                        // 仍保留本次会话的列表，不能因为一次写盘失败而无限重复下载。
                        mutableSaveFailed.value = true
                    }
                    mutableTasks.value = next
                }
            }
        }

    suspend fun enqueue(requests: List<VideoCacheRequest>, quality: Int, withDanmaku: Boolean): Int {
        if (requests.isEmpty()) return 0
        require(requests.all { it.seriesId == requests.first().seriesId })
        val batch = UUID.randomUUID().toString()
        var added = 0
        edit { current ->
            val seen = current.mapTo(hashSetOf()) { it.id }
            cache.listReady().mapTo(seen) { it.id }
            val pending = requests.filter { seen.add(VideoCacheEntry.cacheId(it.seriesId, it.episodeId)) }
            added = pending.size
            current + pending.map { DownloadTask(it, batch, quality, withDanmaku, pending.size > 1) }
        }
        return added
    }

    suspend fun pause(matches: (DownloadTask) -> Boolean) = edit { list ->
        list.map { if (matches(it) && it.status == DownloadStatus.QUEUED) it.copy(status = DownloadStatus.PAUSED) else it }
    }

    suspend fun resume(matches: (DownloadTask) -> Boolean) = edit { list ->
        list.map {
            if (matches(it) && (it.status == DownloadStatus.PAUSED || it.status.failed)) {
                it.copy(status = DownloadStatus.QUEUED)
            } else it
        }
    }

    suspend fun cancel(matches: (DownloadTask) -> Boolean) = edit { it.filterNot(matches) }

    suspend fun answerQuality(batch: String, allow: Boolean) = edit { list ->
        list.mapNotNull {
            when {
                it.batch != batch || it.allowHigher != null -> it
                it.status != DownloadStatus.QUALITY -> it.copy(allowHigher = allow)
                !allow -> null
                else -> it.copy(allowHigher = true, offered = 0, status = DownloadStatus.QUEUED)
            }
        }
    }

    private suspend fun finish(task: DownloadTask, status: DownloadStatus? = null) {
        edit { list ->
            list.mapNotNull { current ->
                when {
                    current.id != task.id || current.batch != task.batch -> current
                    cache.isReady(task.request.seriesId, task.request.episodeId) -> null
                    current.status != DownloadStatus.QUEUED -> current
                    status == null -> null
                    else -> current.copy(status = status)
                }
            }
        }
    }

    private suspend fun stopForLowStorage() = edit { list ->
        // 余量已低于系统保留值，后续集也无法写入。一次挂起，避免整季逐集重试和反复写盘。
        list.map { if (it.status == DownloadStatus.QUEUED) it.copy(status = DownloadStatus.NO_SPACE) else it }
    }

    /** 前一集正在弹窗时下一集仍可取流。答复可能先于本集返回，须在同一把锁中重新核对。 */
    private suspend fun requireQuality(task: DownloadTask, height: Int) {
        var retryApproved = false
        edit { list ->
            list.mapNotNull { current ->
                when {
                    current.id != task.id || current.batch != task.batch ||
                        current.status != DownloadStatus.QUEUED -> current
                    current.allowHigher == false -> null
                    current.allowHigher == true -> current.also { retryApproved = true }
                    else -> current.copy(status = DownloadStatus.QUALITY, offered = height)
                }
            }
        }
        if (retryApproved) execute(task)
    }

    private suspend fun execute(task: DownloadTask) {
        val request = task.request
        try {
            for (attempt in 0..retryDelays.size) {
                currentCoroutineContext().ensureActive()
                val current = tasks.value.firstOrNull {
                    it.id == task.id && it.batch == task.batch && it.status == DownloadStatus.QUEUED
                } ?: return
                var writing = false
                try {
                    if (cache.freeSpaceBytes() < VideoCacheManager.STORAGE_HEADROOM_BYTES) {
                        return stopForLowStorage()
                    }
                    mutableProgress.value = DownloadProgress(task.id, DownloadStep.RESOLVING)
                    val stream = resolve(current) ?: return finish(task)
                    currentCoroutineContext().ensureActive()
                    writing = true
                    mutableProgress.value = DownloadProgress(task.id, DownloadStep.WRITING)
                    var last = 0L
                    val transfer = cache.enqueue(request, stream) { bytes, total ->
                        val now = System.nanoTime()
                        if (last == 0L || now - last >= 500_000_000L || bytes == total) {
                            last = now
                            mutableProgress.value = DownloadProgress(task.id, DownloadStep.WRITING, bytes, total)
                        }
                    }
                    try {
                        transfer?.await()
                    } finally {
                        transfer?.cancel()
                    }
                    if (task.withDanmaku) runCatching { danmaku(request) }
                    return finish(task)
                } catch (approval: NeedsDownloadApproval) {
                    if (current.allowHigher != null) return finish(task, DownloadStatus.SOURCE_FAILED)
                    return requireQuality(task, approval.height)
                } catch (cancelled: CancellationException) {
                    currentCoroutineContext().ensureActive()
                    return finish(task, DownloadStatus.TRANSFER_FAILED)
                } catch (failure: Exception) {
                    if (VideoCacheManager.isNoSpace(failure)) {
                        if (cache.freeSpaceBytes() < VideoCacheManager.STORAGE_HEADROOM_BYTES) return stopForLowStorage()
                        return finish(task, DownloadStatus.NO_SPACE)
                    }
                    if (attempt == retryDelays.size) {
                        return finish(task, if (writing) DownloadStatus.TRANSFER_FAILED else DownloadStatus.SOURCE_FAILED)
                    }
                    mutableProgress.value = DownloadProgress(task.id, DownloadStep.RETRY, retry = attempt + 1)
                    delay(retryDelays[attempt])
                }
            }
        } finally {
            mutableProgress.value = null
        }
    }
}
