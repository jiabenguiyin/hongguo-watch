package com.hongguo.watch.diag

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 确认「进程是否结束」可用 exitValue 轮询表达，不依赖 Process.isAlive()（API 26）。
 */
class ProcessExitCompatTest {
    @Test
    fun exitValueSeesFinishedProcess() {
        val proc = ProcessBuilder("true").start()
        val deadline = System.currentTimeMillis() + 2_000L
        var code: Int? = null
        while (System.currentTimeMillis() < deadline) {
            try {
                code = proc.exitValue()
                break
            } catch (_: IllegalThreadStateException) {
                Thread.sleep(20L)
            }
        }
        assertEquals(0, code)
    }

    @Test
    fun exitValueThrowsWhileRunning() {
        val proc = ProcessBuilder("sleep", "3").start()
        try {
            var threw = false
            try {
                proc.exitValue()
            } catch (_: IllegalThreadStateException) {
                threw = true
            }
            assertTrue(threw)
        } finally {
            proc.destroy()
            // 回收：再轮询 exitValue，勿用 isAlive / waitFor(timeout)
            val deadline = System.currentTimeMillis() + 2_000L
            while (System.currentTimeMillis() < deadline) {
                try {
                    proc.exitValue()
                    break
                } catch (_: IllegalThreadStateException) {
                    Thread.sleep(20L)
                }
            }
        }
    }
}
