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
        val job = first.start(scope, network)
        first.until { it.size == 49 }
        withTimeout(4_000) { first.progress.first { it?.id == "a::e2" } }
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
        assertEquals(listOf("e1", "e2", "e3"), comments.toList())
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
        withTimeout(5_000) { queue.progress.first { it != null && it.bytes > 0 && it.total > it.bytes } }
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
        val next = second.start(scope, network)
        withTimeout(5_000) { second.progress.first { it != null } }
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
        val job = queue.start(scope, network)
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
