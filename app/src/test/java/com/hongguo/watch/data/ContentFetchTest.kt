package com.hongguo.watch.data

import com.hongguo.watch.upstream.ApiHostHealth
import com.hongguo.watch.upstream.RequestScope
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test

class ContentFetchTest {
    @Test fun cancellationAbortsOnlyTheBlockedPageAndFreesTheCall() = runBlocking {
        MockWebServer().use { server ->
            val client = OkHttpClient.Builder().retryOnConnectionFailure(false).build()
            server.start()
            server.enqueue(MockResponse().setBody("late").setBodyDelay(2, TimeUnit.SECONDS))
            server.enqueue(MockResponse().setBody("ok"))
            fun get() = client.newCall(Request.Builder().url(server.url("/fixture")).build())
            val slow = get()
            val job = async(Dispatchers.IO) {
                ContentFetch.run("推荐", 10000L) { RequestScope.execute(slow) { it.body!!.string() } }
            }
            assertNotNull(server.takeRequest(3, TimeUnit.SECONDS))
            val next = ContentFetch.run("分类", 3000L) { RequestScope.execute(get()) { it.body!!.string() } }
            withTimeout(1400L) { job.cancelAndJoin() }
            assertTrue(slow.isCanceled())
            assertEquals("ok", next)
        }
    }

    @Test fun oneSharedTimeBudgetCoversMultipleRoutes() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            repeat(2) { server.enqueue(MockResponse().setBody("late").setBodyDelay(2, TimeUnit.SECONDS)) }
            val client = OkHttpClient.Builder().retryOnConnectionFailure(false).build()
            val begin = System.nanoTime()
            val failed = runCatching {
                ContentFetch.run("章节", 460L) {
                    repeat(2) {
                        try {
                            ContentFetch.attempt(300L) {
                                val call = client.newCall(Request.Builder().url(server.url("/chapter")).build())
                                RequestScope.execute(call) { response -> response.body!!.string() }
                            }
                        } catch (error: Exception) { ContentFetch.ensureRetryAllowed(error) }
                    }
                    throw SocketTimeoutException("timeout")
                }
            }.exceptionOrNull()
            val ms = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - begin)
            assertTrue("unexpected result $failed", failed is IOException)
            assertTrue("unbounded request $ms ms", ms < 1500L)
            assertTrue(server.requestCount in 1..2)
        }
    }

    @Test fun contentCooldownIsScopedAndExplicitDenialsStopImmediately() {
        val health = ApiHostHealth { 2L }
        val hosts = listOf("a", "b")
        fun ordered(route: String) = health.ordered(hosts) { UpstreamTelemetryRoutes.contentKey(route, it) }
        repeat(2) {
            health.record(UpstreamTelemetryRoutes.contentKey("chapter","a"), "timeout")
            health.record(UpstreamTelemetryRoutes.contentKey("bookmall_tab","a"), "none")
        }
        assertEquals(hosts.reversed(), ordered("chapter"))
        assertEquals(hosts, ordered("bookmall_tab"))
        assertEquals(hosts, ordered("category_landpage"))
        for (error in listOf(IOException("HTTP 403"), IOException("HTTP 429"), CancellationException("cancelled"))) {
            assertSame(error, runCatching { ContentFetch.ensureRetryAllowed(error) }.exceptionOrNull())
        }
        ContentFetch.ensureRetryAllowed(SocketTimeoutException("timeout"))
    }
}
