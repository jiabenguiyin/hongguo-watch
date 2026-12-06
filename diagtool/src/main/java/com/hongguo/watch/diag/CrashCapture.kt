package com.hongguo.watch.diag

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 把本工具自己的未捕获异常同步写入 filesDir，下次打开可一并上传。
 * 原生 SIGSEGV / 其它进程 tombstone 仍依赖 Collector 扫路径与 logcat。
 */
internal object CrashCapture {
    private val installed = AtomicBoolean(false)

    fun install(context: Context) {
        if (!installed.compareAndSet(false, true)) return
        val app = context.applicationContext
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            runCatching { persist(app, thread, throwable) }
            previous?.uncaughtException(thread, throwable)
        }
    }

    fun pendingFile(context: Context): File =
        File(context.applicationContext.filesDir, "pending_crash.json")

    fun consumePending(context: Context): String? {
        val file = pendingFile(context)
        if (!file.isFile) return null
        return runCatching {
            val text = file.readText()
            file.delete()
            text
        }.getOrNull()
    }

    private fun persist(context: Context, thread: Thread, throwable: Throwable) {
        val stack = throwable.stackTraceToString().take(6_000)
        val obj = JSONObject()
            .put("time", System.currentTimeMillis())
            .put("name", "app_crash")
            .put(
                "details",
                JSONObject()
                    .put("source", "diagtool")
                    .put("thread", thread.name.take(48))
                    .put("type", throwable.javaClass.name.take(96))
                    .put("message", (throwable.message ?: "").take(240))
                    .put("stack", stack),
            )
        val file = pendingFile(context)
        file.parentFile?.mkdirs()
        // 同步直写，避免进程立刻退出丢日志
        file.writeText(obj.toString())
    }
}
