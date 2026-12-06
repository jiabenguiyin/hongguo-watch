package com.hongguo.watch.diag

import android.Manifest
import android.app.ActivityManager
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import android.os.Environment
import android.os.StatFs
import androidx.core.content.ContextCompat
import org.json.JSONObject
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.nio.charset.StandardCharsets
import java.util.UUID

internal data class CollectResult(
    val installId: String,
    val eventLines: List<String>,
    val summary: String,
    val reportFile: File,
    /** true = 所有 logcat 尝试均为空（常见于未授予 READ_LOGS） */
    val logcatEmpty: Boolean = false,
)

/**
 * 尽量多抓：设备画像、目标 App、logcat、ANR、tombstone、dropbox、meminfo。
 * 无 root / 无 READ_LOGS 时部分项会失败，失败原因写入 summary，不中断。
 */
internal class DiagCollector(private val context: Context) {
    fun collect(): CollectResult {
        val installId = loadOrCreateInstallId()
        val events = ArrayList<String>(64)
        val notes = ArrayList<String>(32)

        fun addEvent(name: String, details: JSONObject) {
            events += JSONObject()
                .put("time", System.currentTimeMillis())
                .put("name", name)
                .put("details", details)
                .toString()
        }

        val profile = deviceProfile()
        addEvent("device_profile", profile)
        notes += "device ok model=${profile.optString("model")} mem=${profile.optString("memClassMb")} abi=${profile.optString("abi")}"

        CrashCapture.consumePending(context)?.let { pending ->
            events += pending
            notes += "pending_crash attached"
        }

        val pkg = packageSnapshot(BuildConfig.TARGET_APP_ID)
        addEvent("target_package", pkg)
        notes += if (pkg.optBoolean("installed")) {
            "target ${BuildConfig.TARGET_APP_ID} v${pkg.optString("versionName")} (${pkg.optInt("versionCode")})"
        } else {
            "target ${BuildConfig.TARGET_APP_ID} NOT installed"
        }

        val readLogsGranted = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.READ_LOGS,
        ) == PackageManager.PERMISSION_GRANTED
        val grantCmd = "adb shell pm grant ${context.packageName} android.permission.READ_LOGS"

        addEvent(
            "diag_tool_meta",
            JSONObject()
                .put("tool", "hongguo-diagtool")
                .put("version_name", BuildConfig.VERSION_NAME)
                .put("version_code", BuildConfig.VERSION_CODE)
                .put("purpose", "qq_temp_crash_capture")
                .put("endpoint", DiagUploadEndpoint.resolve(BuildConfig.DIAG_UPLOAD_URL) ?: "")
                .put("read_logs_granted", readLogsGranted)
                .put("read_logs_grant_cmd", grantCmd),
        )
        notes += if (readLogsGranted) {
            "READ_LOGS=granted"
        } else {
            "READ_LOGS=DENIED — 需 PC: $grantCmd"
        }

        // 多种 logcat 尝试：filtered → crash buffer → 无过滤尾部 → 全 buffer
        val logAttempts = listOf(
            "logcat_crash" to listOf(
                "logcat", "-d", "-v", "threadtime",
                "*:S",
                "AndroidRuntime:E",
                "FATAL:E",
                "libc:F",
                "DEBUG:I",
                "ActivityManager:I",
                "System:E",
                "HgWatchPlayer:V",
                "NativeAbi:I",
                "hongguo:V",
            ),
            "logcat_buf_crash" to listOf(
                "logcat", "-b", "crash", "-d", "-v", "threadtime", "-t", "800",
            ),
            "logcat_tail" to listOf(
                "logcat", "-d", "-v", "threadtime", "-t", "2500",
            ),
            "logcat_all_buffers" to listOf(
                "logcat", "-b", "all", "-d", "-v", "threadtime", "-t", "1500",
            ),
        )
        var anyLogcatChars = 0
        val logcatAttemptNotes = ArrayList<String>(logAttempts.size)
        for ((name, cmd) in logAttempts) {
            val out = shellCapture(cmd, maxChars = if (name == "logcat_tail") 220_000 else 180_000)
            val note = chunkText(events, name, out.text, name)
            notes += note
            logcatAttemptNotes += note
            if (out.error != null) notes += "$name err=${out.error}"
            anyLogcatChars += out.text.trim().length
            // 权限拒绝常见文案
            if (out.text.contains("Permission denied", ignoreCase = true) ||
                out.error?.contains("Permission", ignoreCase = true) == true
            ) {
                notes += "$name PERMISSION_DENIED"
            }
        }

        val logcatEmpty = anyLogcatChars == 0
        if (logcatEmpty) {
            notes += "!!! LOGCAT_EMPTY !!! 无系统日志；侧载 App 默认读不到其它进程。请 PC 执行："
            notes += grantCmd
            notes += "然后重新：复现闪退 → 采集并上传"
            addEvent(
                "logcat_status",
                JSONObject()
                    .put("empty", true)
                    .put("loud", true)
                    .put("read_logs_granted", readLogsGranted)
                    .put("hint", "pm grant READ_LOGS required for other-app crash lines")
                    .put("grant_cmd", grantCmd)
                    .put("attempts", logcatAttemptNotes.joinToString(" | ").take(240)),
            )
        } else {
            addEvent(
                "logcat_status",
                JSONObject()
                    .put("empty", false)
                    .put("chars", anyLogcatChars)
                    .put("read_logs_granted", readLogsGranted),
            )
        }

        // dumpsys meminfo / package
        val meminfo = shellCapture(
            listOf("dumpsys", "meminfo", BuildConfig.TARGET_APP_ID),
            maxChars = 80_000,
        )
        notes += chunkText(events, "dumpsys_meminfo", meminfo.text, "dumpsys_meminfo")
        if (meminfo.error != null) notes += "meminfo err=${meminfo.error}"

        // 文件系统线索
        notes += scanPaths(
            events = events,
            label = "anr",
            eventName = "anr_file",
            paths = listOf(
                "/data/anr",
                "/data/anr/traces.txt",
                "/data/system/dropbox",
            ),
        )
        notes += scanPaths(
            events = events,
            label = "tombstone",
            eventName = "tombstone_file",
            paths = listOf(
                "/data/tombstones",
                "/data/tombstone",
                "/sdcard/tombstones",
                Environment.getExternalStorageDirectory()?.resolve("tombstones")?.absolutePath,
            ).filterNotNull(),
        )
        notes += scanPaths(
            events = events,
            label = "dropbox",
            eventName = "dropbox_file",
            paths = listOf("/data/system/dropbox"),
        )

        // 本机公共下载目录里用户可能拷过的 log
        val download = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        notes += scanPaths(
            events = events,
            label = "downloads",
            eventName = "download_log",
            paths = listOf(download?.absolutePath).filterNotNull(),
            nameHint = Regex("""(?i)(logcat|tombstone|anr|hongguo|crash|bugreport).*\.(txt|log|gz|zip)?$"""),
            maxFiles = 6,
        )

        addEvent(
            "manual_upload",
            JSONObject()
                .put("reason", "diagtool_collect")
                .put("notes", notes.joinToString(" | ").take(240)),
        )

        val report = buildString {
            appendLine("hongguo-diagtool report")
            appendLine("time=${System.currentTimeMillis()}")
            appendLine("install_id=$installId")
            appendLine("read_logs_granted=$readLogsGranted")
            if (logcatEmpty) {
                appendLine("!!! LOGCAT_EMPTY !!!")
                appendLine(grantCmd)
            }
            appendLine("--- notes ---")
            notes.forEach { appendLine(it) }
            appendLine("--- device ---")
            profile.keys().asSequence().forEach { key ->
                appendLine("$key=${profile.opt(key)}")
            }
            appendLine("--- target ---")
            pkg.keys().asSequence().forEach { key ->
                appendLine("$key=${pkg.opt(key)}")
            }
        }
        val reportFile = File(context.filesDir, "last_diag_report.txt")
        reportFile.writeText(report)

        return CollectResult(
            installId = installId,
            eventLines = events,
            summary = notes.joinToString("\n"),
            reportFile = reportFile,
            logcatEmpty = logcatEmpty,
        )
    }

    private fun deviceProfile(): JSONObject {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val mem = am?.memoryClass ?: 0
        val large = am?.largeMemoryClass ?: 0
        val metrics = context.resources.displayMetrics
        val stat = runCatching {
            val path = context.filesDir.absolutePath
            val fs = StatFs(path)
            JSONObject()
                .put("filesFreeMb", fs.availableBytes / (1024 * 1024))
                .put("filesTotalMb", fs.totalBytes / (1024 * 1024))
        }.getOrElse { JSONObject().put("fsError", it.javaClass.simpleName) }

        return JSONObject()
            .put("model", Build.MODEL.orEmpty())
            .put("brand", Build.BRAND.orEmpty())
            .put("manufacturer", Build.MANUFACTURER.orEmpty())
            .put("device", Build.DEVICE.orEmpty())
            .put("product", Build.PRODUCT.orEmpty())
            .put("hardware", Build.HARDWARE.orEmpty())
            .put("board", Build.BOARD.orEmpty())
            .put("abi", Build.SUPPORTED_ABIS.joinToString(","))
            .put("sdk", Build.VERSION.SDK_INT)
            .put("release", Build.VERSION.RELEASE.orEmpty())
            .put("screen", "${metrics.widthPixels}x${metrics.heightPixels}")
            .put("density", metrics.density)
            .put("memClassMb", mem)
            .put("largeMemClassMb", large)
            .put("lowRam", am?.isLowRamDevice == true)
            .put("tool", "diagtool")
            .put("filesFreeMb", stat.opt("filesFreeMb"))
            .put("filesTotalMb", stat.opt("filesTotalMb"))
    }

    private fun packageSnapshot(packageName: String): JSONObject {
        val pm = context.packageManager
        return try {
            val info = if (Build.VERSION.SDK_INT >= 33) {
                pm.getPackageInfo(
                    packageName,
                    PackageManager.PackageInfoFlags.of(0),
                )
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageInfo(packageName, 0)
            }
            val appInfo = info.applicationInfo
            JSONObject()
                .put("installed", true)
                .put("package", packageName)
                .put("versionName", info.versionName.orEmpty())
                .put(
                    "versionCode",
                    if (Build.VERSION.SDK_INT >= 28) info.longVersionCode.toInt() else {
                        @Suppress("DEPRECATION")
                        info.versionCode
                    },
                )
                .put("firstInstall", info.firstInstallTime)
                .put("lastUpdate", info.lastUpdateTime)
                .put("targetSdk", appInfo?.targetSdkVersion ?: -1)
                .put("minSdk", if (Build.VERSION.SDK_INT >= 24) appInfo?.minSdkVersion ?: -1 else -1)
                .put(
                    "nativeLibDir",
                    appInfo?.nativeLibraryDir.orEmpty(),
                )
                .put(
                    "flagsDebuggable",
                    ((appInfo?.flags ?: 0) and ApplicationInfo.FLAG_DEBUGGABLE) != 0,
                )
        } catch (_: PackageManager.NameNotFoundException) {
            JSONObject().put("installed", false).put("package", packageName)
        } catch (error: Exception) {
            JSONObject()
                .put("installed", false)
                .put("package", packageName)
                .put("error", error.javaClass.simpleName + ":" + (error.message ?: "").take(80))
        }
    }

    private data class ShellOut(val text: String, val error: String?)

    private fun shellCapture(command: List<String>, maxChars: Int): ShellOut {
        return try {
            val proc = ProcessBuilder(command)
                .redirectErrorStream(true)
                .start()
            val text = BufferedReader(
                InputStreamReader(proc.inputStream, StandardCharsets.UTF_8),
            ).use { reader ->
                buildString {
                    val buf = CharArray(8_192)
                    var total = 0
                    while (total < maxChars) {
                        val n = reader.read(buf)
                        if (n <= 0) break
                        val remain = maxChars - total
                        append(buf, 0, minOf(n, remain))
                        total += minOf(n, remain)
                    }
                }
            }
            // API 24–25 无 Process.isAlive() / destroyForcibly()（API 26+）。
            // 用 exitValue()：未退出抛 IllegalThreadStateException。
            val deadline = System.currentTimeMillis() + 4_000L
            while (!processHasExited(proc) && System.currentTimeMillis() < deadline) {
                Thread.sleep(50L)
            }
            if (!processHasExited(proc)) {
                runCatching { proc.destroy() }
                Thread.sleep(100L)
                if (!processHasExited(proc)) {
                    // 仍挂起：再 destroy；勿调 destroyForcibly（API 26）
                    runCatching { proc.destroy() }
                    return ShellOut(text, "timeout")
                }
            }
            val code = runCatching { proc.exitValue() }.getOrDefault(-1)
            ShellOut(text, if (code == 0 || text.isNotBlank()) null else "exit=$code")
        } catch (error: Exception) {
            ShellOut("", error.javaClass.simpleName + ":" + (error.message ?: "").take(80))
        }
    }

    /** minSdk 24 安全：勿用 Process.isAlive()（API 26）。 */
    private fun processHasExited(proc: Process): Boolean {
        return try {
            proc.exitValue()
            true
        } catch (_: IllegalThreadStateException) {
            false
        }
    }

    private fun chunkText(
        events: MutableList<String>,
        prefix: String,
        text: String,
        eventName: String,
        chunkSize: Int = 6_000,
    ): String {
        if (text.isBlank()) return "$prefix empty"
        val chunks = text.chunked(chunkSize)
        val limit = minOf(chunks.size, 40)
        for (i in 0 until limit) {
            val details = JSONObject()
                .put("part", i + 1)
                .put("parts", limit)
                .put("bytes", chunks[i].length)
                .put("text", chunks[i])
            events += JSONObject()
                .put("time", System.currentTimeMillis())
                .put("name", eventName)
                .put("details", details)
                .toString()
        }
        return "$prefix parts=$limit chars=${text.length}"
    }

    private fun scanPaths(
        events: MutableList<String>,
        label: String,
        eventName: String,
        paths: List<String>,
        nameHint: Regex? = null,
        maxFiles: Int = 8,
        maxFileChars: Int = 24_000,
    ): String {
        val found = ArrayList<String>()
        val files = ArrayList<File>()
        for (path in paths) {
            val root = File(path)
            if (!root.exists()) {
                found += "$path missing"
                continue
            }
            if (root.isFile) {
                files += root
            } else if (root.isDirectory) {
                val listed = root.listFiles()?.sortedByDescending { it.lastModified() }.orEmpty()
                found += "$path entries=${listed.size}"
                for (f in listed) {
                    if (!f.isFile) continue
                    if (nameHint != null && !nameHint.containsMatchIn(f.name)) continue
                    files += f
                }
            }
        }
        var attached = 0
        for (file in files.take(maxFiles)) {
            val readable = file.canRead()
            val body = if (readable) {
                runCatching { file.readText(Charsets.UTF_8).take(maxFileChars) }
                    .getOrElse { "read_error=${it.javaClass.simpleName}" }
            } else {
                "unreadable"
            }
            val details = JSONObject()
                .put("path", file.absolutePath.take(180))
                .put("name", file.name.take(80))
                .put("size", file.length())
                .put("mtime", file.lastModified())
                .put("readable", readable)
                .put("text", body)
            events += JSONObject()
                .put("time", System.currentTimeMillis())
                .put("name", eventName)
                .put("details", details)
                .toString()
            attached += 1
        }
        return "$label attached=$attached (${found.joinToString("; ").take(120)})"
    }

    private fun loadOrCreateInstallId(): String {
        val file = File(context.filesDir, "diag_install_id")
        runCatching {
            if (file.isFile) {
                val existing = file.readText().trim()
                if (existing.isNotEmpty()) return existing
            }
        }
        // 尽量与主 App 同一 install_id，便于诊断中心并排
        val sharedCandidates = listOf(
            "/data/data/${BuildConfig.TARGET_APP_ID}/files/diag_install_id",
            context.applicationInfo.dataDir + "/../${BuildConfig.TARGET_APP_ID}/files/diag_install_id",
        )
        for (path in sharedCandidates) {
            val other = File(path)
            val id = runCatching { if (other.canRead()) other.readText().trim() else "" }.getOrDefault("")
            if (id.isNotEmpty()) {
                runCatching { file.writeText(id) }
                return id
            }
        }
        val id = "diag-" + UUID.randomUUID().toString()
        runCatching { file.writeText(id) }
        return id
    }
}
