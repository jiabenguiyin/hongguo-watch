// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.data

import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class UpdateTransferTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun onlyPublicPagesCanBeRenderedOnTheWatch() {
        val repo = "https://github.com/jiabenguiyin/hongguo-watch/releases/"
        assertEquals(repo + "tag/v0.8.1", UpdatePhoneLinks.github("v0.8.1"))
        for (invalid in listOf(null, "", "../x", "v0.8.1?auth=abc", "//example.com", "1.2.3#token")) {
            assertEquals(repo + "latest", UpdatePhoneLinks.github(invalid))
        }
        val link = "https://zdmx233.lanzoub.com/ilZM34klacwf"
        assertEquals(link, UpdatePhoneLinks.lanzou(LanzouShare(link)))
        assertNull(UpdatePhoneLinks.lanzou(LanzouShare(link, "private")))
        listOf("$link?password=secret", "$link#extra", "https://other.lanzoub.com/file",
            "http://zdmx233.lanzoub.com/file", "https://zdmx233.lanzoub.com.fake/file",
            "https://guest@zdmx233.lanzoub.com/file").forEach {
            assertNull(UpdatePhoneLinks.lanzou(LanzouShare(it)))
        }
    }

    @Test fun abortHeaderWait() = checkInterruptedDownload(delayBody = false)
    @Test fun abortBodyWait() = checkInterruptedDownload(delayBody = true)

    private fun checkInterruptedDownload(delayBody: Boolean) = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val slow = MockResponse().setBody("data")
            if (delayBody) slow.setBodyDelay(2, TimeUnit.SECONDS) else slow.setHeadersDelay(2, TimeUnit.SECONDS)
            server.enqueue(slow)
            server.enqueue(MockResponse().setBody("next"))
            val target = folder.newFile("test.apk").apply { writeText("last good") }
            val url = server.url("/fixture.apk").toString()
            val progress = mutableListOf<Int>()
            fun attempt(transfer: UpdateTransfer, destination: File = target) = transfer.run {
                UpdateApkPolicy.stage(destination) { staged ->
                    UpdateApkInstaller.downloadOnce(staged, url, transfer.stopped, 4, { progress += it }, emptyMap())
                }
            }
            val old = UpdateTransfer()
            val pending = async(Dispatchers.IO) { runCatching { attempt(old) } }
            assertNotNull(server.takeRequest(4, TimeUnit.SECONDS))
            if (delayBody) kotlinx.coroutines.delay(100)
            old.cancel()
            assertTrue(withTimeout(1200L) { pending.await() }.isFailure)
            assertEquals("last good", target.readText())
            assertEquals(listOf(target), folder.root.listFiles()!!.toList())
            assertThrows(IOException::class.java) { attempt(old) }
            // 每个构建使用各自的路径，保留上一个安装包。
            val next = File(folder.root, "next.apk")
            attempt(UpdateTransfer(), next)
            assertEquals(2, server.requestCount)
            assertEquals("next", next.readText())
            assertEquals("last good", target.readText())
            assertTrue(progress.all { it in 0..99 })
        }
    }

    @Test fun truncationNeverOverwritesLastVerifiedPackage() {
        MockWebServer().use { server ->
            server.start()
            server.enqueue(MockResponse().setBody("part"))
            val file = File(folder.root, "release.apk").apply { writeText("verified") }
            val request = UpdateTransfer()
            assertThrows(IOException::class.java) {
                UpdateApkPolicy.stage(file) { temp ->
                    request.run {
                        UpdateApkInstaller.downloadOnce(temp, server.url("/file").toString(),
                            request.stopped, 100, {}, emptyMap())
                    }
                }
            }
            assertEquals("verified", file.readText())
            assertEquals(1, folder.root.listFiles()!!.size)
        }
    }
}
