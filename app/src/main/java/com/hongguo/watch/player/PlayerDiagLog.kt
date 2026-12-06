package com.hongguo.watch.player

import android.content.Context
import android.util.Log
import com.hongguo.watch.BuildConfig
import com.hongguo.watch.data.DiagUploader
import com.hongguo.watch.upstream.LadderEntryDiag
import com.hongguo.watch.upstream.LadderParseResult
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentLinkedDeque
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * HgWatchPlayer 诊断：内存环形缓冲 + 本机 NDJSON 落盘。
 * 自建上传：`POST {base}/terminal/upload/diagnostics`；未配置则粘贴降级。
 */
object PlayerDiagLog {
    private const val CAPACITY = 360
    private val lines = ConcurrentLinkedDeque<String>()
    private val timeFmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)
    private val diskIo = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "hg-diag-log").apply { priority = Thread.MIN_PRIORITY }
    }
    private val initialized = AtomicBoolean(false)
    private val crashCaptureInstalled = AtomicBoolean(false)
    private val fileLock = Any()

    @Volatile
    private var store: DiagLogStore? = null

    @Volatile
    private var installIdValue: String = ""

    @Volatile
    var lastVideoDecoder: String = ""
        private set

    @Volatile
    var lastAudioDecoder: String = ""
        private set

    @Volatile
    var lastCodec: String = ""
        private set

    @Volatile
    var lastQuality: String = ""
        private set

    @Volatile
    var lastVideoMode: String = ""
        private set

    @Volatile
    var firstFrameMs: Long = -1L
        private set

    @Volatile
    var playStartedAtMs: Long = 0L
        private set

    fun installId(): String = installIdValue

    /** 冷启动灌回本机日志；可重复调用，仅首次生效。 */
    fun initialize(context: Context) {
        if (!initialized.compareAndSet(false, true)) return
        val filesDir = context.applicationContext.filesDir
        // 兼容旧文件名：若仅有 player_diag.log 则继续用，新安装用 diagnostics.ndjson
        val ndjson = DiagLogStore.defaultFile(filesDir)
        val legacy = FileCompat.legacyPlainLog(filesDir)
        val diskFile = when {
            ndjson.isFile -> ndjson
            legacy.isFile && !ndjson.isFile -> legacy
            else -> ndjson
        }
        val disk = DiagLogStore(diskFile)
        store = disk
        installIdValue = DiagLogStore.loadOrCreateInstallId(DiagLogStore.installIdFile(filesDir))
        diskIo.execute {
            synchronized(fileLock) {
                val persisted = disk.readAllLines()
                if (persisted.isEmpty()) {
                    appendEventLine(buildEventLine("app_start", JSONObject().put("cold_start", true)))
                    return@execute
                }
                synchronized(lines) {
                    lines.clear()
                    persisted.takeLast(CAPACITY).forEach { raw ->
                        lines.addLast(displayLineFromStored(raw))
                    }
                }
                appendEventLine(buildEventLine("app_start", JSONObject().put("cold_start", true)))
            }
        }
    }

    /**
     * 未捕获 Java 异常同步写入 `app_crash` 后交给原 handler。
     * 原生 SIGSEGV / OOM killer 仍抓不到，需 logcat/tombstone。
     */
    fun installCrashCapture(context: Context) {
        if (!initialized.get()) initialize(context)
        if (!crashCaptureInstalled.compareAndSet(false, true)) return
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            runCatching { persistCrashSync(thread, throwable) }
            previous?.uncaughtException(thread, throwable)
        }
    }

    private fun persistCrashSync(thread: Thread, throwable: Throwable) {
        val disk = store ?: return
        val stack = runCatching {
            throwable.stackTraceToString().replace('\n', ' ').take(1_800)
        }.getOrDefault(throwable.javaClass.name)
        val details = JSONObject()
            .put("thread", thread.name.take(48))
            .put("type", throwable.javaClass.name.take(96))
            .put("message", sanitizeMessage(throwable.message.orEmpty()))
            .put("stack", sanitizeMessage(stack))
        val line = buildEventLine("app_crash", details) ?: return
        // 崩溃路径必须同步落盘，异步线程来不及
        synchronized(fileLock) {
            disk.appendLine(line)
        }
    }

    fun clearSession() {
        lastVideoDecoder = ""
        lastAudioDecoder = ""
        lastCodec = ""
        lastQuality = ""
        lastVideoMode = ""
        firstFrameMs = -1L
        playStartedAtMs = System.currentTimeMillis()
    }

    fun markPlayStart(codec: String, quality: String, mode: String) {
        playStartedAtMs = System.currentTimeMillis()
        firstFrameMs = -1L
        lastVideoDecoder = ""
        lastAudioDecoder = ""
        lastCodec = codec
        lastQuality = quality
        lastVideoMode = mode
        i("session start codec_id=$codec q=$quality mode=$mode")
    }

    fun markFirstFrame() {
        if (playStartedAtMs > 0L) {
            firstFrameMs = System.currentTimeMillis() - playStartedAtMs
        }
        i("first frame after ${firstFrameMs}ms decoder=$lastVideoDecoder")
    }

    fun markVideoDecoder(name: String) {
        lastVideoDecoder = name
        i("video decoder=$name")
    }

    fun markAudioDecoder(name: String) {
        lastAudioDecoder = name
        i("audio decoder=$name")
    }

    fun logLadder(result: LadderParseResult, maxQuality: Int, preferAvc: Boolean, avcOnly: Boolean) {
        i(result.summaryLine(maxQuality, preferAvc, avcOnly))
        result.diag.forEach { entry: LadderEntryDiag -> i(entry.toLogLine()) }
    }

    fun i(msg: String) = append("I", msg).also { Log.i(TAG, msg) }

    fun w(msg: String) = append("W", msg).also { Log.w(TAG, msg) }

    fun e(msg: String, err: Throwable? = null) {
        append("E", if (err != null) "$msg | ${err.javaClass.simpleName}: ${err.message}" else msg)
        if (err != null) Log.e(TAG, msg, err) else Log.e(TAG, msg)
    }

    /** 粘贴降级用的人类可读报告。 */
    fun buildReport(context: Context, reason: String): String {
        if (!initialized.get()) initialize(context)
        flushDiskQueue()
        val device = WatchDecodePolicy.deviceSnapshot(context)
        val sb = StringBuilder(12_288)
        sb.appendLine("hongguo-watch diagnostic")
        sb.appendLine("version=${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
        sb.appendLine("install_id=${installIdValue.ifBlank { "-" }}")
        sb.appendLine("reason=$reason")
        sb.appendLine("time=${SimpleDateFormat("yyyy-MM-dd HH:mm:ss Z", Locale.US).format(Date())}")
        sb.appendLine("--- device ---")
        device.forEach { (k, v) -> sb.appendLine("$k=$v") }
        sb.appendLine("--- playback ---")
        sb.appendLine("codec=$lastCodec")
        sb.appendLine("quality=$lastQuality")
        sb.appendLine("videoMode=$lastVideoMode")
        sb.appendLine("videoDecoder=$lastVideoDecoder")
        sb.appendLine("audioDecoder=$lastAudioDecoder")
        sb.appendLine("firstFrameMs=$firstFrameMs")
        sb.appendLine("--- mediacodec avc/hevc ---")
        runCatching { MediaCodecCaps.summaryLines() }
            .getOrElse { listOf("decoder enum failed: ${it.message}") }
            .forEach { sb.appendLine(it) }
        sb.appendLine("--- log ---")
        val reportLines = synchronized(lines) { lines.toList() }
        val body = if (reportLines.isNotEmpty()) {
            reportLines
        } else {
            store?.readAllLines()?.takeLast(CAPACITY)?.map(::displayLineFromStored).orEmpty()
        }
        body.forEach { sb.appendLine(it) }
        return sb.toString()
    }

    /**
     * 自建通道上传：附带 device_profile / manual_upload，分批 POST，成功批从本机删除。
     * 未配置 [BuildConfig.DIAG_UPLOAD_URL] 时抛错，由调用方改走粘贴。
     */
    fun uploadToTerminal(context: Context, reason: String): DiagUploader.Result {
        if (!initialized.get()) initialize(context)
        flushDiskQueue()
        val disk = store ?: throw DiagUploader.UploadFailedException("诊断存储未初始化")
        val id = installIdValue.ifBlank {
            throw DiagUploader.UploadFailedException("缺少安装标识")
        }

        val profile = JSONObject()
        WatchDecodePolicy.deviceSnapshot(context).forEach { (k, v) ->
            if (k.matches(SAFE_KEY) && v.length <= 120) profile.put(k, v.take(120))
        }
        profile.put("version_name", BuildConfig.VERSION_NAME)
        profile.put("version_code", BuildConfig.VERSION_CODE)
        profile.put("codec", lastCodec)
        profile.put("quality", lastQuality)
        profile.put("videoMode", lastVideoMode)
        profile.put("videoDecoder", lastVideoDecoder.take(80))
        profile.put("audioDecoder", lastAudioDecoder.take(80))
        profile.put("firstFrameMs", firstFrameMs)

        synchronized(fileLock) {
            appendEventLineLocked(buildEventLine("device_profile", profile))
            appendEventLineLocked(
                buildEventLine(
                    "manual_upload",
                    JSONObject().put("reason", reason.take(48)),
                ),
            )
        }

        val pending = synchronized(fileLock) { disk.readAllLines() }
        // 仅上传可解析为 JSON 的 NDJSON；旧纯文本文件则整包粘贴侧处理
        val ndjsonLines = pending.filter { line ->
            val t = line.trim()
            t.startsWith("{") && t.endsWith("}")
        }
        if (ndjsonLines.isEmpty()) {
            throw DiagUploader.UploadFailedException("暂无可上传的日志")
        }

        return DiagUploader.uploadEvents(
            installId = id,
            eventLines = ndjsonLines,
            onBatchAccepted = { consumed ->
                synchronized(fileLock) {
                    disk.removeFirstLines(consumed)
                }
            },
        )
    }

    private fun append(level: String, msg: String) {
        val display = "${timeFmt.format(Date())} $level/$TAG: $msg"
        synchronized(lines) {
            lines.addLast(display)
            while (lines.size > CAPACITY) lines.removeFirst()
        }
        val details = JSONObject()
            .put("level", level)
            .put("tag", TAG)
            .put("message", sanitizeMessage(msg))
        val event = buildEventLine("debug_log", details) ?: return
        diskIo.execute {
            synchronized(fileLock) {
                appendEventLineLocked(event)
            }
        }
    }

    private fun appendEventLine(line: String?) {
        if (line.isNullOrBlank()) return
        diskIo.execute {
            synchronized(fileLock) {
                appendEventLineLocked(line)
            }
        }
    }

    private fun appendEventLineLocked(line: String?) {
        if (line.isNullOrBlank()) return
        store?.appendLine(line)
    }

    private fun flushDiskQueue() {
        runCatching {
            diskIo.submit { }.get(2, java.util.concurrent.TimeUnit.SECONDS)
        }
    }

    private fun buildEventLine(name: String, details: JSONObject?): String? {
        if (!name.matches(SAFE_EVENT_NAME)) return null
        return try {
            JSONObject()
                .put("time", System.currentTimeMillis())
                .put("name", name)
                .put("details", sanitizeDetails(details))
                .toString()
        } catch (_: Exception) {
            null
        }
    }

    private fun sanitizeDetails(source: JSONObject?): JSONObject {
        val safe = JSONObject()
        if (source == null) return safe
        val names = source.names() ?: return safe
        for (i in 0 until minOf(names.length(), 30)) {
            val key = names.optString(i, "")
            if (!key.matches(SAFE_KEY)) continue
            when (val value = source.opt(key)) {
                is Boolean, is Number -> safe.put(key, value)
                is String -> safe.put(key, sanitizeMessage(value))
            }
        }
        return safe
    }

    private fun sanitizeMessage(value: String): String {
        var trimmed = value.replace('\n', ' ').replace('\r', ' ').trim()
        if ((trimmed.startsWith("{") || trimmed.startsWith("[")) && trimmed.length > 32) {
            return "[structured payload omitted length=${trimmed.length}]"
        }
        // 压缩 URL 为 host+path 量级：去掉 query
        trimmed = trimmed.replace(Regex("""https?://([^/\s]+)(/[^\s?]*)?[^\s]*""")) { m ->
            val host = m.groupValues.getOrNull(1).orEmpty()
            val path = m.groupValues.getOrNull(2).orEmpty().ifBlank { "/" }
            "$host$path"
        }
        trimmed = trimmed.replace(Regex("""(?i)\b(Bearer\s+)[A-Za-z0-9._~+/=-]+"""), "$1[redacted]")
        trimmed = trimmed.replace(
            Regex(
                """(?i)((?:cookie|token|authorization|password|passwd|pwd|access[_-]?key)\s*[=:]\s*)(\S+)""",
            ),
            "$1[redacted]",
        )
        return if (trimmed.length <= 240) trimmed else trimmed.substring(0, 240)
    }

    private fun displayLineFromStored(raw: String): String {
        val t = raw.trim()
        if (!t.startsWith("{")) return t
        return try {
            val obj = JSONObject(t)
            val name = obj.optString("name")
            val details = obj.optJSONObject("details")
            when (name) {
                "debug_log" -> {
                    val level = details?.optString("level").orEmpty().ifBlank { "I" }
                    val msg = details?.optString("message").orEmpty()
                    "${timeFmt.format(Date(obj.optLong("time")))} $level/$TAG: $msg"
                }
                else -> "$name ${details?.toString() ?: ""}".trim()
            }
        } catch (_: Exception) {
            t.take(200)
        }
    }

    private object FileCompat {
        fun legacyPlainLog(filesDir: java.io.File) = java.io.File(filesDir, "player_diag.log")
    }

    private val SAFE_EVENT_NAME = Regex("""[a-z0-9_.-]{1,48}""")
    private val SAFE_KEY = Regex("""[a-zA-Z0-9_.-]{1,48}""")

    const val TAG = "HgWatchPlayer"
}
