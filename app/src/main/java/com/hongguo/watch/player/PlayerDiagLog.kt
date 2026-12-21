package com.hongguo.watch.player

import android.content.Context
import android.os.SystemClock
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
    private val uploading = AtomicBoolean(false)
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

    private val firstFrame = FirstFrameTimer()
    private val firstPlayback = FirstFrameTimer()
    private var lookupRef = "-"
    val firstFrameMs: Long get() = firstFrame.elapsedMs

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

    fun clearSession() {
        lastVideoDecoder = ""
        lastAudioDecoder = ""
        lastCodec = ""
        lastQuality = ""
        lastVideoMode = ""
        firstFrame.clear()
        firstPlayback.clear()
    }

    /** Random per playback request. Never derived from an episode, account or device. */
    fun beginLookup() {
        lookupRef = java.util.UUID.randomUUID().toString().take(8)
        i("playback begin ref=$lookupRef")
    }

    fun markPlayStart(codec: String, quality: String, mode: String) {
        val now = SystemClock.elapsedRealtime()
        firstFrame.start(now)
        firstPlayback.start(now)
        lastVideoDecoder = ""
        lastAudioDecoder = ""
        lastCodec = codec
        lastQuality = quality
        lastVideoMode = mode
        i("session start codec_id=$codec q=$quality mode=$mode ref=$lookupRef")
    }

    fun markFirstFrame() {
        val ms = firstFrame.rendered(SystemClock.elapsedRealtime()) ?: return
        i("first frame after ${ms}ms decoder=$lastVideoDecoder ref=$lookupRef")
    }

    fun markPlaying() {
        val ms = firstPlayback.rendered(SystemClock.elapsedRealtime()) ?: return
        i("video playing after ${ms}ms ref=$lookupRef")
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

    /** Stored locally; only the existing manual diagnostic action can transmit it. */
    internal fun castControl(details: JSONObject) {
        appendEventLine(CastDiagDetails.clean(details)?.let { buildEventLine("cast_control", it) })
    }

    fun i(msg: String) { Log.i(TAG, append("I", msg)) }

    fun w(msg: String) { Log.w(TAG, append("W", msg)) }

    fun e(msg: String, err: Throwable? = null) {
        Log.e(TAG, append("E", if (err != null) "$msg | ${err.javaClass.simpleName}" else msg))
    }

    /** Single flight also covers activity recreation and the optional text export. */
    fun uploadDiagnostics(context: Context, reason: String): DiagUploader.Result = withUploadLock {
        if (DiagUploader.hasTerminalEndpoint()) {
            uploadToTerminal(context.applicationContext, reason)
        } else {
            DiagUploader.uploadPaste(buildReport(context.applicationContext, reason))
        }
    }

    internal fun <T> withUploadLock(block: () -> T): T {
        if (!uploading.compareAndSet(false, true)) {
            throw DiagUploader.UploadFailedException("诊断日志正在上传中")
        }
        return try {
            block()
        } finally {
            uploading.set(false)
        }
    }

    /** 粘贴降级用的人类可读报告。 */
    private fun buildReport(context: Context, reason: String): String {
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
        body.forEach { sb.appendLine(DiagPrivacy.message(it)) }
        return sb.toString()
    }

    /**
     * 自建通道上传：附带 device_profile / manual_upload，分批 POST，成功批从本机删除。
     * 未配置 [BuildConfig.DIAG_UPLOAD_URL] 时抛错，由调用方改走粘贴。
     */
    private fun uploadToTerminal(context: Context, reason: String): DiagUploader.Result {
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

        val header = listOfNotNull(
            buildEventLine("device_profile", profile),
            buildEventLine("manual_upload", JSONObject().put("reason", reason.take(48))),
        )
        if (header.size != 2) throw DiagUploader.UploadFailedException("无法生成诊断摘要")
        val pending = synchronized(fileLock) { disk.snapshot() }
        // No lock while redacting older records or waiting for the network.
        val uploadHeader = header + touchEventLines()
        val plan = DiagUploadPlan(uploadHeader, pending.lines)
        if (plan.events.size == header.size) return DiagUploader.Result(url = "", channel = "terminal")
        var accepted = 0
        return DiagUploader.uploadEvents(
            installId = id,
            eventLines = plan.events,
            onBatchAccepted = { consumed ->
                accepted += consumed
                val through = plan.rawThrough(accepted)
                val matched = synchronized(fileLock) { disk.acknowledge(pending, through) }
                if (!matched) throw DiagUploader.UploadFailedException("本机日志已变化，已保留未确认的记录")
            },
        )
    }

    private fun append(level: String, msg: String): String {
        val safe = DiagPrivacy.message(msg)
        val time = synchronized(timeFmt) { timeFmt.format(Date()) }
        val display = "$time $level/$TAG: $safe"
        synchronized(lines) {
            lines.addLast(display)
            while (lines.size > CAPACITY) lines.removeFirst()
        }
        val details = JSONObject()
            .put("level", level)
            .put("tag", TAG)
            .put("message", safe)
        appendEventLine(buildEventLine("debug_log", details))
        return safe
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

    internal fun touchEventLines(entries: List<PanelTouchTrace.Entry> = PanelTouchTrace.snapshot()): List<String> = entries.map { entry ->
        val details = JSONObject().put("panel", entry.panel.name).put("event", entry.event.name)
            .put("focused", entry.focused)
        entry.button?.let { details.put("button", it.name) }
        entry.region?.let { details.put("region", it.name) }
        JSONObject().put("time", entry.time).put("name", "ui_touch").put("details", details).toString()
    }

    private fun buildEventLine(name: String, details: JSONObject?): String? {
        if (!name.matches(SAFE_EVENT_NAME)) return null
        return try {
            JSONObject()
                .put("time", System.currentTimeMillis())
                .put("name", name)
                .put("details", if (name == "debug_log") details else sanitizeDetails(details))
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
                is String -> safe.put(key, DiagPrivacy.message(value))
            }
        }
        return safe
    }

    private fun displayLineFromStored(raw: String): String {
        val t = raw.trim()
        if (!t.startsWith("{")) return DiagPrivacy.message(t)
        return try {
            val obj = JSONObject(DiagPrivacy.pendingEvent(t) ?: return "[omitted]")
            val name = obj.optString("name")
            val details = obj.optJSONObject("details")
            when (name) {
                "debug_log" -> {
                    val level = details?.optString("level").orEmpty().ifBlank { "I" }
                    val msg = details?.optString("message").orEmpty()
                    "${synchronized(timeFmt) { timeFmt.format(Date(obj.optLong("time"))) }} $level/$TAG: $msg"
                }
                else -> "$name ${details?.toString() ?: ""}".trim()
            }
        } catch (_: Exception) {
            "[omitted]"
        }
    }

    private object FileCompat {
        fun legacyPlainLog(filesDir: java.io.File) = java.io.File(filesDir, "player_diag.log")
    }

    private val SAFE_EVENT_NAME = Regex("""[a-z0-9_.-]{1,48}""")
    private val SAFE_KEY = Regex("""[a-zA-Z0-9_.-]{1,48}""")

    const val TAG = "HgWatchPlayer"
}

/** Monotonic timestamps, one measurement per stream even after seeking or surface recreation. */
internal class FirstFrameTimer {
    private var startedAt = -1L

    @Volatile
    var elapsedMs = -1L
        private set

    fun clear() = start(-1L)

    @Synchronized
    fun start(now: Long) {
        startedAt = now
        elapsedMs = -1L
    }

    @Synchronized
    fun rendered(now: Long): Long? {
        if (startedAt < 0 || elapsedMs >= 0 || now < startedAt) return null
        elapsedMs = now - startedAt
        return elapsedMs
    }
}
