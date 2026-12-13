package com.hongguo.watch.data.cache

import com.hongguo.watch.data.model.StreamInfo
import kotlinx.coroutines.Job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.asResponseBody
import okio.Buffer
import okio.ForwardingSource
import okio.buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class VideoCacheCancellationTest {
    @get:Rule val tmp = TemporaryFolder()

    // 在第二次读取（EOF）前暂停。此时首块已写入 .part，文件仍然打开。
    private class Transfer(token: String) : ForwardingSource(Buffer().writeUtf8(token)) {
        val written = CountDownLatch(1)
        val resume = CountDownLatch(1)

        override fun read(sink: Buffer, byteCount: Long): Long {
            val count = super.read(sink, byteCount)
            if (count == -1L) {
                written.countDown()
                check(resume.await(20, TimeUnit.SECONDS)) { "未收到恢复下载信号" }
            }
            return count
        }
    }

    private val transfers = ConcurrentHashMap<String, Transfer>()
    private val jobs = mutableListOf<Job>()
    private val dir by lazy { tmp.newFolder("video_cache") }
    private val manager by lazy {
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val transfer = transfers.getValue(request.url.pathSegments.last())
            Response.Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body(transfer.buffer().asResponseBody())
                .build()
        }.build()
        VideoCacheManager(
            rootDir = dir,
            http = http,
            budgetProvider = { 1024L * 1024 * 1024 },
            freeSpaceProvider = { 4L * 1024 * 1024 * 1024 },
        )
    }

    private fun start(series: String, token: String = series, queued: Boolean = false): Job {
        val transfer = Transfer(token)
        transfers[token] = transfer
        val job = checkNotNull(
            manager.enqueue(
                VideoCacheRequest(series, "ep1", series, 1),
                StreamInfo("https://cache.invalid/$token", quality = "480p"),
            ),
        )
        jobs += job
        if (!queued) assertTrue("等待 $token 写入超时", transfer.written.await(5, TimeUnit.SECONDS))
        return job
    }

    private suspend fun finish(token: String, job: Job) {
        transfers.getValue(token).resume.countDown()
        withTimeout(5_000) { job.join() }
    }

    private fun parts() = dir.listFiles().orEmpty().filter { it.name.endsWith(".part") }

    private suspend fun drainTransfers() {
        transfers.values.forEach { it.resume.countDown() }
        withTimeout(5_000) { jobs.joinAll() }
    }

    @After
    fun tearDown() = runBlocking { drainTransfers() }

    @Test
    fun cancelSeriesLeavesOtherSeriesPartAndDownloadIntact() = runBlocking {
        val a = start("a")
        val b = start("b")
        assertEquals(2, parts().size)
        assertEquals(1, manager.cancelSeriesDownloads("a"))
        finish("a", a)

        assertTrue(a.isCancelled)
        assertFalse(manager.isReady("a", "ep1"))
        assertEquals("b", parts().single().readText())
        assertEquals(1, manager.activeDownloadCountForSeries("b"))
        finish("b", b)
        assertEquals("b", manager.resolvePlayFile("b", "ep1")?.readText())
        assertTrue(parts().isEmpty())
    }

    @Test
    fun cancelledJobFinishingCannotUnregisterOrOverwriteRetry() = runBlocking {
        val old = start("a", "old")
        assertEquals(1, manager.cancelSeriesDownloads("a"))
        val retry = start("a", "retry")
        finish("old", old)

        assertTrue(manager.isCaching("a", "ep1"))
        assertFalse(manager.isReady("a", "ep1"))
        assertEquals("retry", parts().single().readText())
        finish("retry", retry)
        assertEquals("retry", manager.resolvePlayFile("a", "ep1")?.readText())
        assertEquals(0, manager.activeDownloadCount())
        assertTrue(parts().isEmpty())
    }

    @Test
    fun cancelAllStopsBothRunningAndQueuedJobsWithoutPublishingPartialFiles() = runBlocking {
        start("a")
        start("b")
        start("c", queued = true)
        assertEquals(3, manager.cancelAllDownloads())
        drainTransfers()

        assertTrue(jobs.all { it.isCancelled })
        assertEquals(1L, transfers.getValue("c").written.count)
        assertEquals(0, manager.activeDownloadCount())
        assertTrue(manager.listReady().isEmpty())
        assertTrue(parts().isEmpty())
        assertTrue(dir.listFiles().orEmpty().none { it.extension == "mp4" })
    }
}
