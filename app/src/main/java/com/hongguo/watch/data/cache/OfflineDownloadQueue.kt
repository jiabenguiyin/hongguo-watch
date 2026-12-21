// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.data.cache

import com.hongguo.watch.data.model.StreamInfo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONException
import java.io.IOException
import java.util.UUID

internal enum class DownloadNetwork {
    READY, MOBILE, OFFLINE, WAIT_WIFI;

    val available get() = this == READY || this == MOBILE
}
internal enum class DownloadStep { RESOLVING, WRITING, RETRY }
internal data class DownloadProgress(
    val batch: String,
    val step: DownloadStep,
    val bytes: Long = 0,
    val total: Long = -1,
    val retry: Int = 0,
)

internal class NeedsDownloadApproval(val height: Int) : Exception()

/**
 * 任务属于应用，不持有 Activity。先保存整批选集，轮到该集再取流；进程重启后只重做未完成的集。
 * 有空位才取流，列表变化只影响对应分集，避免重启另一条正在写入的下载。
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
    private val mutableProgress = MutableStateFlow<Map<String, DownloadProgress>>(emptyMap())
    private val mutableNetwork = MutableStateFlow(DownloadNetwork.OFFLINE)
    private val mutableSaveFailed = MutableStateFlow(false)
    val tasks = mutableTasks.asStateFlow()
    val progress = mutableProgress.asStateFlow()
    val network = mutableNetwork.asStateFlow()
    val saveFailed = mutableSaveFailed.asStateFlow()
    val hasWork = tasks.map { list -> list.any { it.status == DownloadStatus.QUEUED } }.distinctUntilChanged()

    /** 只有存在可执行任务时才注册网络回调。断网或不符合仅 Wi-Fi 要求时取消所有正在执行的请求。 */
    fun start(
        scope: CoroutineScope,
        connectivity: Flow<DownloadNetwork>,
        parallelAllowed: Flow<Boolean> = flowOf(true),
    ) = scope.launch(Dispatchers.IO) {
        edit { it }
        hasWork.collectLatest { active ->
            if (active) dispatch(connectivity, parallelAllowed)
        }
    }

    private data class Worker(val task: DownloadTask, val job: Job)

    private suspend fun dispatch(connectivity: Flow<DownloadNetwork>, parallelAllowed: Flow<Boolean>) = coroutineScope {
        val running = mutableMapOf<String, Worker>()
        val seriesOrder = linkedSetOf<String>()
        // 确认画质、快速暂停再继续可能被 StateFlow 合并成一次更新，退出时也必须补位。
        val completed = MutableStateFlow(0L)
        combine(tasks, connectivity.distinctUntilChanged(), parallelAllowed.distinctUntilChanged(), completed) {
            _, state, parallel, _ -> state to parallel
        }.collect { (state, parallel) ->
            val queued = tasks.value.filter { it.status == DownloadStatus.QUEUED }
            val stopped = running.filter { (id, worker) ->
                !state.available || worker.job.isCompleted || queued.none { it.id == id && it.batch == worker.task.batch }
            }
            stopped.values.forEach { it.job.cancel() }
            stopped.forEach { (id, worker) ->
                worker.job.join()
                running.remove(id)
            }
            mutableNetwork.value = state
            if (!state.available) return@collect
            // 降并发时让当前任务自然完成，不丢弃已经传输的部分。
            val limit = if (state == DownloadNetwork.READY && parallel) 2 else 1
            if (running.size >= limit) return@collect
            // 多剧/多季共用两个位置。每次尽量给另一部剧，只有一部时仍可同时下两集。
            val waiting = queued.filterNot { it.id in running }.groupBy { it.request.seriesId }
            seriesOrder.retainAll(waiting.keys)
            seriesOrder.addAll(waiting.keys)
            while (running.size < limit) {
                val nextSeries = if (limit == 1) null else seriesOrder.firstOrNull { series ->
                    running.values.none { it.task.request.seriesId == series }
                }
                val task = nextSeries?.let { waiting.getValue(it).first() }
                    ?: queued.firstOrNull { it.id !in running } ?: break
                seriesOrder.remove(task.request.seriesId)
                seriesOrder.add(task.request.seriesId)
                val job = launch { execute(task) }
                running[task.id] = Worker(task, job)
                job.invokeOnCompletion { completed.update { it + 1 } }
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
        fun report(step: DownloadStep, bytes: Long = 0, total: Long = -1, retry: Int = 0) {
            val update = DownloadProgress(task.batch, step, bytes, total, retry)
            mutableProgress.update { it + (task.id to update) }
        }
        try {
            for (attempt in 0..retryDelays.size) {
                currentCoroutineContext().ensureActive()
                val current = tasks.value.firstOrNull {
                    it.id == task.id && it.batch == task.batch && it.status == DownloadStatus.QUEUED
                } ?: return
                var writing = false
                try {
                    if (cache.storageExhausted()) {
                        return stopForLowStorage()
                    }
                    report(DownloadStep.RESOLVING)
                    val stream = resolve(current) ?: return finish(task)
                    currentCoroutineContext().ensureActive()
                    writing = true
                    report(DownloadStep.WRITING)
                    var last = 0L
                    val transfer = cache.enqueue(request, stream) { bytes, total ->
                        val now = System.nanoTime()
                        if (last == 0L || now - last >= 500_000_000L || bytes == total) {
                            last = now
                            report(DownloadStep.WRITING, bytes, total)
                        }
                    }
                    try {
                        transfer?.await()
                    } finally {
                        // cache 有独立作用域，等旧请求和临时文件都退出后才允许重试同一集。
                        if (transfer != null && !transfer.isCompleted) {
                            withContext(NonCancellable) { transfer.cancelAndJoin() }
                        }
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
                        if (cache.storageExhausted()) return stopForLowStorage()
                        return finish(task, DownloadStatus.NO_SPACE)
                    }
                    if (attempt == retryDelays.size) {
                        return finish(task, if (writing) DownloadStatus.TRANSFER_FAILED else DownloadStatus.SOURCE_FAILED)
                    }
                    report(DownloadStep.RETRY, retry = attempt + 1)
                    delay(retryDelays[attempt])
                }
            }
        } finally {
            mutableProgress.update { it - task.id }
        }
    }
}
