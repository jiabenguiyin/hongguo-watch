// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.data.cache

import com.hongguo.watch.data.model.StreamInfo
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

class OfflineDownloadQueueTest {
    @get:Rule val tmp = TemporaryFolder()
    // 关闭 OkHttp 隐式重试后，双栈 localhost 可能把下一次请求送到未监听的 ::1。
    // 服务器和请求都固定到同一回环地址，确保测试只模拟我们明确注入的故障。
    private val server = MockWebServer().apply { start(InetAddress.getByName("127.0.0.1"), 0) }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val file by lazy { File(tmp.root, "pending.json") }
    private val directory by lazy { tmp.newFolder("videos") }
    private val store by lazy { DownloadQueueStore(file) }
    private val network = MutableStateFlow(DownloadNetwork.READY)
    private val resolved = CopyOnWriteArrayList<String>()
    private val comments = CopyOnWriteArrayList<String>()
    @Volatile private var free = 512L * 1024 * 1024
    private fun newCache() = VideoCacheManager(
        rootDir = directory, http = OkHttpClient.Builder().retryOnConnectionFailure(false).build(),
        budgetProvider = { 128L * 1024 * 1024 }, freeSpaceProvider = { free },
    )
    private val cache by lazy { newCache() }
    private fun episode(n: Int, series: String = "a") = VideoCacheRequest(series, "e$n", "测试剧 $series", n)
    private fun stream(id: String) = StreamInfo(
        server.url("/$id?temporary=private").newBuilder().host("127.0.0.1").build().toString(),
        quality = "480p",
    )
    private fun queue(
        target: VideoCacheManager = cache,
        resolve: suspend (DownloadTask) -> StreamInfo? = { stream(it.id) },
    ) = OfflineDownloadQueue(store, target, {
        resolved.add(it.id)
        resolve(it)
    }, { comments.add(it.episodeId) }, listOf(15, 30))

    private suspend fun OfflineDownloadQueue.until(done: (List<DownloadTask>) -> Boolean) =
        withTimeout(8_000) { tasks.first(done) }

    private fun success(text: String = "test clip") = server.enqueue(MockResponse().setBody(text))

    private fun slowClip() = server.enqueue(
        MockResponse().setBody("v".repeat(16 * 1024)).throttleBody(1024, 160, TimeUnit.MILLISECONDS),
    )

    @Test
    fun twoRealTransfersHaveIndependentProgressAndPausingOneFillsOnlyItsSlot() = runBlocking {
        slowClip()
        slowClip()
        success("third")
        val queue = queue()
        queue.enqueue((1..3).map { episode(it) }, 480, true)
        val runner = queue.start(scope, network)
        val both = withTimeout(5_000) {
            queue.progress.first { rows -> rows.size == 2 && rows.values.all { it.bytes in 1L until it.total } }
        }
        assertEquals(setOf("a::e1", "a::e2"), both.keys)
        assertEquals(2, server.requestCount)
        queue.pause { it.id == "a::e1" }
        queue.until { list -> list.none { it.id == "a::e3" } }
        assertEquals("third", cache.resolvePlayFile("a", "e3")?.readText())
        assertTrue("a::e2" in queue.progress.value)
        queue.until { it.size == 1 && it.single().status == DownloadStatus.PAUSED }
        assertEquals(3, server.requestCount)
        assertEquals(16384L, cache.resolvePlayFile("a", "e2")?.length())
        assertFalse(cache.isReady("a", "e1"))
        assertEquals(listOf("e2", "e3"), comments.sorted())
        runner.cancelAndJoin()
        assertTrue(queue.progress.value.isEmpty())
        assertTrue(directory.listFiles().orEmpty().none { it.extension == "part" })
    }

    @Test
    fun anotherSeasonGetsTheNextFreeSlotWithoutRestartingItsNeighbor() = runBlocking {
        val first = CompletableDeferred<Unit>()
        val queue = queue { task ->
            if (task.id == "a::e1") first.await() else awaitCancellation()
            stream(task.id)
        }
        queue.enqueue((1..50).map { episode(it) }, 480, false)
        queue.enqueue(listOf(episode(1, "b"), episode(2, "b")), 480, false)
        queue.enqueue(listOf(episode(1, "c")), 480, false)
        val runner = queue.start(scope, network)
        withTimeout(5_000) { queue.progress.first { it.keys == setOf("a::e1", "b::e1") } }
        success()
        first.complete(Unit)
        withTimeout(5_000) { queue.progress.first { it.keys == setOf("b::e1", "c::e1") } }
        queue.pause { it.request.seriesId == "c" }
        withTimeout(5_000) { queue.progress.first { it.keys == setOf("a::e2", "b::e1") } }
        network.value = DownloadNetwork.WAIT_WIFI
        withTimeout(5_000) { queue.network.first { it == DownloadNetwork.WAIT_WIFI } }
        assertTrue(queue.progress.value.isEmpty())
        assertEquals(1, resolved.count { it == "b::e1" })
        assertEquals(52, store.read().size)
        runner.cancelAndJoin()
    }

    @Test
    fun reducingParallelismLetsCurrentJobsFinishAndHonorsCellularAndPlaybackLimits() = runBlocking {
        val gates = List(5) { CompletableDeferred<Unit>() }
        val parallel = MutableStateFlow(true)
        val queue = queue {
            gates[it.request.episodeNumber - 1].await()
            stream(it.id)
        }
        repeat(5) { success() }
        queue.enqueue((1..5).map { episode(it) }, 480, false)
        val runner = queue.start(scope, network, parallel)
        suspend fun active(vararg episodes: Int) = withTimeout(5_000) {
            val ids = episodes.map { "a::e$it" }.toSet()
            queue.progress.first { it.keys == ids }
        }
        active(1, 2)
        network.value = DownloadNetwork.MOBILE
        withTimeout(5_000) { queue.network.first { it == DownloadNetwork.MOBILE } }
        gates[0].complete(Unit)
        active(2)
        gates[1].complete(Unit)
        active(3)
        parallel.value = false
        network.value = DownloadNetwork.READY
        withTimeout(5_000) { queue.network.first { it == DownloadNetwork.READY } }
        gates[2].complete(Unit)
        active(4)
        assertFalse("a::e5" in resolved)
        parallel.value = true
        active(4, 5)
        gates[3].complete(Unit)
        gates[4].complete(Unit)
        queue.until { it.isEmpty() }
        assertEquals(5, server.requestCount)
        assertEquals(5, resolved.size)
        runner.cancelAndJoin()
    }

    @After
    fun cleanup() {
        scope.cancel()
        server.shutdown()
    }

    @Test
    fun persistsBeforeLookupAndRecoversOnlyRemainingSelectionsAfterRestart() = runBlocking {
        val first = queue { task ->
            if (task.request.episodeNumber == 2) awaitCancellation()
            stream(task.id)
        }
        val batch = (1..50).map { episode(it) }
        assertEquals(50, first.enqueue(batch + batch.first(), 480, true))
        assertEquals(50, store.read().size)
        assertEquals(0, first.enqueue(batch, 480, false))
        assertTrue(resolved.isEmpty())
        success()
        val job = first.start(scope, network, parallelAllowed = flowOf(false))
        first.until { it.size == 49 }
        withTimeout(4_000) { first.progress.first { "a::e2" in it } }
        job.cancelAndJoin()
        assertFalse(file.readText().contains("private"))
        assertFalse(file.readText().contains("http"))
        assertEquals(49, store.read().size)
        val rebuilt = newCache()
        val second = queue(rebuilt)
        network.value = DownloadNetwork.WAIT_WIFI
        val restarted = second.start(scope, network)
        second.until { it.size == 49 }
        second.pause { it.request.episodeNumber > 3 }
        success()
        success()
        network.value = DownloadNetwork.READY
        second.until { it.size == 47 }
        assertTrue(second.tasks.value.all { it.status == DownloadStatus.PAUSED })
        assertEquals(listOf(1, 2, 3), rebuilt.listReady().map { it.episodeNumber }.sorted())
        assertEquals(1, resolved.count { it == "a::e1" })
        assertEquals(listOf("e1", "e2", "e3"), comments.sorted())
        assertEquals(47, store.read().size)
        restarted.cancelAndJoin()
    }

    @Test
    fun failedEpisodeRemainsVisibleWhileLaterEpisodesFinishAndRetryDoesNotRepeatSuccess() = runBlocking {
        var broken = true
        val queue = queue {
            if (broken && it.request.episodeNumber == 1) throw IOException("unavailable")
            stream(it.id)
        }
        success()
        success()
        assertEquals(2, queue.enqueue(listOf(episode(1), episode(2)), 480, true))
        val job = queue.start(scope, network)
        queue.until { it.size == 1 && it.single().status == DownloadStatus.SOURCE_FAILED }
        assertTrue(cache.isReady("a", "e2"))
        assertEquals(3, resolved.count { it == "a::e1" })
        assertEquals(DownloadStatus.SOURCE_FAILED, store.read().single().status)
        assertEquals(listOf("e2"), comments.toList())
        broken = false
        queue.resume { it.status.failed }
        queue.until { it.isEmpty() }
        assertEquals(2, cache.listReady().size)
        assertEquals(1, resolved.count { it == "a::e2" })
        job.cancelAndJoin()
    }

    @Test
    fun disconnectAndExpiredAddressRetryWithNewSourcesAndNeverPublishPartialClip() = runBlocking {
        // 明确声明 32 KiB，仅发送前 16 KiB 并关闭连接，避免依赖各平台 TCP 半关闭时序。
        server.enqueue(
            MockResponse().setBody("x".repeat(16 * 1024))
                .setHeader("Content-Length", 32 * 1024)
                .setHeader("Connection", "close")
                .setSocketPolicy(SocketPolicy.DISCONNECT_AT_END),
        )
        server.enqueue(MockResponse().setResponseCode(403).setHeader("Connection", "close"))
        success("complete")
        val queue = queue {
            assertFalse("未传完的文件不可播放", cache.isReady("a", "e1"))
            stream("token-" + resolved.size)
        }
        queue.enqueue(listOf(episode(1)), 480, false)
        val job = queue.start(scope, network)
        val terminal = queue.until { tasks -> tasks.none { it.status == DownloadStatus.QUEUED } }
        assertEquals("取流次数与请求数应一致", 3, resolved.size)
        assertTrue("最终状态 ${terminal.map { it.status }}，请求数 ${server.requestCount}", terminal.isEmpty())
        assertEquals("complete", cache.resolvePlayFile("a", "e1")?.readText())
        assertEquals(listOf("/token-1", "/token-2", "/token-3"), List(3) {
            server.takeRequest(1, TimeUnit.SECONDS)?.path?.substringBefore('?')
        })
        assertTrue(directory.listFiles().orEmpty().none { it.extension == "part" })
        assertTrue(comments.isEmpty())
        job.cancelAndJoin()
    }

    @Test
    fun losingWifiDuringTransferPreservesTheTaskAndResumesWhenAllowed() = runBlocking {
        server.enqueue(MockResponse().setBody("a".repeat(16384)).throttleBody(1024, 300, TimeUnit.MILLISECONDS))
        success("second attempt")
        val queue = queue()
        queue.enqueue(listOf(episode(1)), 480, false)
        val job = queue.start(scope, network)
        withTimeout(5_000) { queue.progress.first { rows -> rows.values.any { it.bytes > 0 && it.total > it.bytes } } }
        network.value = DownloadNetwork.WAIT_WIFI
        withTimeout(5_000) { queue.network.first { it == DownloadNetwork.WAIT_WIFI } }
        assertFalse(cache.isReady("a", "e1"))
        assertEquals(DownloadStatus.QUEUED, store.read().single().status)
        assertEquals(1, server.requestCount)
        network.value = DownloadNetwork.READY
        queue.until { it.isEmpty() }
        assertEquals("second attempt", cache.resolvePlayFile("a", "e1")?.readText())
        assertEquals(2, server.requestCount)
        job.cancelAndJoin()
    }

    @Test
    fun approvalIsPerBatchSurvivesRestartAndCannotSilentlyAffectOtherSelections() = runBlocking {
        val lookup: suspend (DownloadTask) -> StreamInfo? = {
            when (it.allowHigher) {
                null -> throw NeedsDownloadApproval(1080)
                false -> null
                true -> stream(it.id)
            }
        }
        val first = queue(resolve = lookup)
        first.enqueue(listOf(episode(1), episode(2)), 480, false)
        first.enqueue(listOf(episode(1, "b")), 480, false)
        val job = first.start(scope, network)
        first.until { it.size == 3 && it.all { item -> item.status == DownloadStatus.QUALITY } }
        job.cancelAndJoin()
        assertEquals(0, server.requestCount)
        val saved = store.read()
        assertEquals(1080, saved.first().offered)
        first.answerQuality(saved.first().batch, true)
        assertNull(store.read().last().allowHigher)
        first.answerQuality(saved.last().batch, false)
        success()
        success()
        val second = queue(resolve = lookup)
        network.value = DownloadNetwork.OFFLINE
        val next = second.start(scope, network)
        second.until { it.size == 2 }
        network.value = DownloadNetwork.READY
        second.until { it.isEmpty() }
        assertEquals(2, server.requestCount)
        assertFalse(cache.isReady("b", "e1"))
        next.cancelAndJoin()
    }

    @Test
    fun answeringWhileNextResolutionIsInFlightDoesNotStrandTheBatch() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val answer = CompletableDeferred<Unit>()
        val queue = queue {
            if (it.allowHigher == null) {
                if (it.request.episodeNumber == 2) {
                    entered.complete(Unit)
                    answer.await()
                }
                throw NeedsDownloadApproval(720)
            }
            check(it.allowHigher)
            stream(it.id)
        }
        success()
        success()
        queue.enqueue(listOf(episode(1), episode(2)), 480, false)
        val job = queue.start(scope, network)
        withTimeout(5_000) { entered.await() }
        queue.answerQuality(queue.tasks.value.first().batch, true)
        answer.complete(Unit)
        queue.until { it.isEmpty() }
        assertEquals(2, cache.listReady().size)
        job.cancelAndJoin()
    }

    @Test
    fun pausedAndCancelledItemsStayStoppedAcrossNetworkChangesAndRestart() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val queue = queue { started.complete(Unit); awaitCancellation() }
        queue.enqueue(listOf(episode(1), episode(2)), 480, false)
        val job = queue.start(scope, network, parallelAllowed = flowOf(false))
        withTimeout(5_000) { started.await() }
        queue.pause { true }
        queue.cancel { it.request.episodeNumber == 1 }
        network.value = DownloadNetwork.OFFLINE
        job.cancelAndJoin()
        network.value = DownloadNetwork.READY
        val next = queue()
        val runner = next.start(scope, network)
        val paused = next.until { it.size == 1 }.single()
        assertEquals(DownloadStatus.PAUSED, paused.status)
        assertEquals(2, paused.request.episodeNumber)
        assertEquals(listOf("a::e1"), resolved.toList())
        next.cancel { true }
        assertTrue(store.read().isEmpty())
        runner.cancelAndJoin()
    }

    @Test
    fun budgetIncludesBothPartialFilesUntilTheyBecomePlayable() = runBlocking {
        val totalFree = 2L * 1024 * 1024 * 1024
        var more = false
        val target = VideoCacheManager(
            directory,
            freeSpaceProvider = {
                totalFree - directory.listFiles().orEmpty()
                    .filter { it.extension in setOf("part", "mp4") }.sumOf { it.length() }
            },
            storeMore = { more },
        )
        val autoLimit = target.budgetBytes()
        val largerLimit = target.budgetBytes(true)
        slowClip()
        slowClip()
        val queue = queue(target)
        queue.enqueue(listOf(episode(1), episode(2)), 480, false)
        val runner = queue.start(scope, network)
        withTimeout(5_000) {
            queue.progress.first { rows -> rows.size == 2 && rows.values.all { it.bytes > 0 } }
        }
        assertEquals(0, target.listReady().size)
        assertTrue(target.freeSpaceBytes() < totalFree)
        assertEquals(autoLimit, target.budgetBytes())
        more = true
        assertTrue(largerLimit > autoLimit)
        assertEquals(largerLimit, target.budgetBytes())
        queue.until { it.isEmpty() }
        assertEquals(largerLimit, target.budgetBytes())
        assertEquals(2, target.listReady().size)
        runner.cancelAndJoin()
    }

    @Test
    fun twoDownloadsCannotReserveTheSameRemainingBytesAndUnknownLengthIsBounded() = runBlocking {
        val headroom = VideoCacheManager.STORAGE_HEADROOM_BYTES
        val writing = CompletableDeferred<Unit>()
        free = headroom + 16 * 1024
        slowClip()
        val first = checkNotNull(cache.enqueue(episode(1), stream("one")) { written, _ ->
            free = headroom + 16 * 1024 - written
            writing.complete(Unit)
        })
        withTimeout(4_000) { writing.await() }
        success("second")
        val second = checkNotNull(cache.enqueue(episode(2), stream("two")))
        assertTrue(VideoCacheManager.isNoSpace(checkNotNull(runCatching { second.await() }.exceptionOrNull())))
        first.cancelAndJoin()
        free = headroom + 1024
        server.enqueue(MockResponse().setChunkedBody("x".repeat(4096), 512))
        val chunked = checkNotNull(cache.enqueue(episode(3), stream("three")) { written, _ ->
            free = headroom + 1024 - written
        })
        assertTrue(VideoCacheManager.isNoSpace(checkNotNull(runCatching { chunked.await() }.exceptionOrNull())))
        assertTrue(free >= headroom)
        assertTrue(directory.listFiles().orEmpty().none { it.extension == "part" })
        free = headroom + 1024 // 删除未完成文件后可用空间恢复。
        success("fits")
        checkNotNull(cache.enqueue(episode(2), stream("retry"))).await()
        assertEquals("fits", cache.resolvePlayFile("a", "e2")?.readText())
        assertTrue(directory.listFiles().orEmpty().none { it.extension == "part" })
    }

    @Test
    fun fileAlreadyWrittenToDiskDoesNotRequireSpaceForASecondCopy() = runBlocking {
        val bytes = "x".repeat(8192)
        free = VideoCacheManager.STORAGE_HEADROOM_BYTES + bytes.length
        success(bytes)
        val job = cache.enqueue(episode(1), stream("first")) { written, _ ->
            free = VideoCacheManager.STORAGE_HEADROOM_BYTES + bytes.length - written
        }
        checkNotNull(job).await()
        assertTrue(cache.isReady("a", "e1"))
        assertEquals(VideoCacheManager.STORAGE_HEADROOM_BYTES, free)
    }

    @Test
    fun backupSurvivesAProcessDeathBetweenTwoRenames() {
        val item = DownloadTask(episode(1), "test-batch", 480, false, false)
        store.write(listOf(item))
        assertTrue(file.renameTo(File(file.parentFile, file.name + ".bak")))
        File(file.parentFile, file.name + ".tmp").writeText("[invalid")
        assertEquals(listOf(item), store.read())
    }

    @Test
    fun lowStoragePauseAndCancelPreserveOtherSeries() = runBlocking {
        free = 1
        val queue = queue()
        queue.enqueue(listOf(episode(1)), 480, false)
        queue.enqueue(listOf(episode(1, "b")), 480, false)
        queue.pause { it.request.seriesId == "b" }
        val job = queue.start(scope, network)
        queue.until { it.first().status == DownloadStatus.NO_SPACE }
        assertTrue(resolved.isEmpty())
        queue.cancel { it.request.seriesId == "a" }
        assertEquals(DownloadStatus.PAUSED, store.read().single().status)
        free = 512L * 1024 * 1024
        success()
        queue.resume { true }
        queue.until { it.isEmpty() }
        assertEquals(listOf("b::e1"), resolved.toList())
        assertTrue(store.read().isEmpty())
        job.cancelAndJoin()
    }
}
