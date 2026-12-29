package com.hongguo.watch.data

import android.content.ClipData
import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.util.Log
import androidx.core.content.FileProvider
import androidx.core.content.pm.PackageInfoCompat
import com.hongguo.watch.BuildConfig
import com.hongguo.watch.upstream.RequestScope
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 将 GitHub Release APK 下载到应用私有目录，再经 FileProvider 调起系统安装。
 * 启动安装页只代表系统已收到地址，不能据此删除文件。
 */
object UpdateApkInstaller {
    private const val TAG = "UpdateApk"
    private const val DIR_NAME = "updates"
    private const val AUTHORITY_SUFFIX = ".fileprovider"
    const val APK_MIME = "application/vnd.android.package-archive"

    // 文件操作只在 IO 线程执行。清理和写入互斥，避免新任务与上个任务共享半成品。
    private val fileLock = Any()
    private val deletedOnStart = AtomicBoolean()
    private var startupChecked = false

    private val http: OkHttpClient = SharedHttpClients.newBuilder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(18, TimeUnit.SECONDS)
        .callTimeout(0, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    fun updatesDir(context: Context): File {
        val dir = File(context.filesDir, DIR_NAME)
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    /** 所有可能落下更新包的目录（files / external-files / cache）。 */
    fun candidateUpdateDirs(context: Context): List<File> {
        val app = context.applicationContext
        val dirs = ArrayList<File>(4)
        dirs.add(File(app.filesDir, DIR_NAME))
        app.getExternalFilesDir(null)?.let { dirs.add(File(it, DIR_NAME)) }
        dirs.add(File(app.cacheDir, DIR_NAME))
        app.externalCacheDir?.let { dirs.add(File(it, DIR_NAME)) }
        return dirs
    }

    /** 系统可能稍后才打开 URI，甚至为此重启提供文件的进程。只回收已装、过期和未写完的包。 */
    fun cleanupOnAppStart(context: Context): Int = synchronized(fileLock) {
        if (startupChecked) return@synchronized 0
        val app = context.applicationContext
        val now = System.currentTimeMillis()
        var removed = 0
        val shouldDelete: (File) -> Boolean = { file ->
            when {
                file.name.endsWith(".part", true) || file.name.startsWith("incoming-") -> true
                UpdateApkPolicy.expired(file.lastModified(), now) -> true
                else -> isInstalled(app, file)
            }
        }
        try {
            for (dir in candidateUpdateDirs(app)) {
                removed += clearUpdatesDirectory(dir, shouldDelete)
            }
            removed += clearOrphanUpdateFiles(app.cacheDir, shouldDelete)
            app.externalCacheDir?.let { removed += clearOrphanUpdateFiles(it, shouldDelete) }
            startupChecked = true
            if (removed > 0) deletedOnStart.set(true)
        } catch (error: Exception) {
            Log.w(TAG, "startup cleanup failed: ${error.javaClass.simpleName}")
        }
        removed
    }

    fun consumeDeletedToast(): Boolean = deletedOnStart.getAndSet(false)

    @Suppress("DEPRECATION")
    private fun isInstalled(context: Context, file: File): Boolean {
        val info = runCatching { context.packageManager.getPackageArchiveInfo(file.path, 0) }.getOrNull()
            ?: return false
        return info.packageName == context.packageName && UpdateApkPolicy.alreadyInstalled(
            BuildConfig.VERSION_CODE.toLong(), BuildConfig.VERSION_NAME,
            PackageInfoCompat.getLongVersionCode(info), info.versionName,
        )
    }

    internal fun clearUpdatesDirectory(dir: File, shouldDelete: (File) -> Boolean = { true }): Int =
        dir.listFiles()?.count { file ->
            file.isFile && isUpdateArtifactName(file.name) && shouldDelete(file) && deleteQuietly(file)
        } ?: 0

    internal fun clearOrphanUpdateFiles(dir: File?, shouldDelete: (File) -> Boolean = { true }): Int =
        dir?.listFiles()?.count { file ->
            val lower = file.name.lowercase()
            file.isFile && isUpdateArtifactName(lower) &&
                (lower.contains("hongguo") || lower.startsWith("update")) &&
                shouldDelete(file) && deleteQuietly(file)
        } ?: 0

    fun isUpdateArtifactName(name: String): Boolean {
        return name.endsWith(".apk", ignoreCase = true) ||
            name.endsWith(".part", ignoreCase = true)
    }

    private fun deleteQuietly(file: File): Boolean {
        return try {
            if (!file.exists()) return true
            if (file.delete()) return true
            // 部分手表 ROM 上刚被安装器打开过的文件需可写后再删
            file.setWritable(true)
            if (file.delete()) return true
            if (!file.exists()) return true
            Log.w(TAG, "failed to delete ${file.absolutePath}")
            false
        } catch (t: Throwable) {
            Log.w(TAG, "delete error ${file.absolutePath}: ${t.message}")
            false
        }
    }

    private fun resolveLocalFile(
        context: Context, apkName: String?, versionName: String, versionCode: Int?, digest: String?,
    ): File {
        val safe = sanitizeFileName(
            apkName?.takeIf { it.endsWith(".apk", ignoreCase = true) }
                ?: "hongguo-watch-$versionName.apk",
        )
        return File(updatesDir(context), UpdateApkPolicy.storageName(safe, versionCode, digest))
    }

    fun sanitizeFileName(name: String): String {
        val base = name.substringAfterLast('/').ifBlank { "update.apk" }
        return base.replace(Regex("[^A-Za-z0-9._-]"), "_")
    }

    /**
     * 本地缓存是否可作为安装包复用：非空，且与发布资产 [expectedSize] / [expectedSha256] 一致。
     * [expectedSize] ≤0 时只要求文件非空；有 SHA 则再核摘要。
     */
    fun isAcceptableApk(
        file: File?,
        expectedSize: Long = 0L,
        expectedSha256: String? = null,
    ): Boolean {
        if (file == null || !file.isFile || !file.exists()) return false
        val length = file.length()
        if (length <= 0L) return false
        if (expectedSize > 0L && length != expectedSize) return false
        val wantSha = expectedSha256?.trim()?.lowercase().orEmpty()
        if (wantSha.isNotEmpty()) {
            val actual = sha256Hex(file) ?: return false
            if (actual != wantSha) return false
        }
        return true
    }

    /** 计算文件 SHA-256 小写十六进制；失败返回 null。 */
    fun sha256Hex(file: File): String? {
        return try {
            FileInputStream(file).use { sha256Hex(it, file.length()) }
        } catch (_: Exception) {
            null
        }
    }

    internal fun sha256Hex(input: InputStream, expectedBytes: Long): String? {
        if (expectedBytes <= 0) return null
        val digest = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(32 * 1024)
        var remaining = expectedBytes
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            remaining -= n
            if (remaining < 0) return null
            digest.update(buf, 0, n)
        }
        if (remaining != 0L) return null
        return digest.digest().joinToString("") { b -> "%02x".format(b) }
    }

    /** 仅供按钮选择文案。真正打开或另存前仍需在 IO 线程校验。 */
    fun hasCandidate(file: File, expectedSize: Long): Boolean =
        file.isFile && file.length() > 0L && (expectedSize <= 0L || file.length() == expectedSize)

    internal class InvalidPackage(message: String) : IOException(message)

    /** 根据系统包解析结果确认目标应用、版本及签名。镜像错误页和其它 APK 都不能交给安装器。 */
    @Suppress("DEPRECATION")
    internal fun checkArchive(context: Context, file: File, versionName: String, versionCode: Int?) {
        val pm = context.packageManager
        val flags = if (Build.VERSION.SDK_INT >= 28) {
            PackageManager.GET_SIGNING_CERTIFICATES or PackageManager.GET_SIGNATURES
        } else {
            PackageManager.GET_SIGNATURES
        }
        val archive = pm.getPackageArchiveInfo(file.path, flags) ?: throw InvalidPackage("系统无法识别安装包")
        if (archive.packageName != context.packageName) throw InvalidPackage("安装包与当前应用不符")
        val code = PackageInfoCompat.getLongVersionCode(archive)
        if (archive.versionName != UpdateChecker.normalizeVersionName(versionName) ||
            (versionCode != null && code != versionCode.toLong()) || code < BuildConfig.VERSION_CODE
        ) throw InvalidPackage("安装包版本与发布信息不符")
        if (archive.applicationInfo?.minSdkVersion?.let { it > Build.VERSION.SDK_INT } == true) {
            throw InvalidPackage("当前 Android 版本过低")
        }
        val local = pm.getPackageInfo(context.packageName, flags)
        val expected = signers(local)
        if (expected.isEmpty() || signers(archive) != expected) throw InvalidPackage("安装包签名与当前应用不符")
    }

    @Suppress("DEPRECATION")
    private fun signers(info: PackageInfo) = if (Build.VERSION.SDK_INT >= 28) {
        val modern = info.signingInfo?.apkContentsSigners.orEmpty()
        if (modern.isNotEmpty()) modern.toSet() else info.signatures.orEmpty().toSet()
    } else {
        info.signatures.orEmpty().toSet()
    }

    internal fun verifiedCache(context: Context, result: UpdateChecker.Result): File? = synchronized(fileLock) {
        val file = localFile(context, result)
        if (!isAcceptableApk(file, result.apkSize, result.apkSha256)) return@synchronized null
        checkArchive(context, file, result.versionName, result.versionCode)
        file
    }

    internal fun localFile(context: Context, result: UpdateChecker.Result): File =
        resolveLocalFile(context, result.apkName, result.versionName, result.versionCode, result.apkSha256)

    /** 仅在所有检查完成后把文件发布到安装路径，错误的镜像响应不能破坏已有文件。 */
    fun download(
        context: Context,
        url: String,
        apkName: String?,
        versionName: String,
        cancel: AtomicBoolean = AtomicBoolean(false),
        urls: List<String> = listOf(url),
        expectedSize: Long = 0L,
        expectedSha256: String? = null,
        expectedVersionCode: Int? = null,
        headers: Map<String, String> = emptyMap(),
        onAttempt: (number: Int, total: Int) -> Unit = { _, _ -> },
        onProgress: (percent: Int) -> Unit = {},
    ): File = synchronized(fileLock) {
        if (cancel.get()) throw InterruptedException("cancelled")
        val target = resolveLocalFile(context, apkName, versionName, expectedVersionCode, expectedSha256)
        if (isAcceptableApk(target, expectedSize, expectedSha256)) {
            val valid = runCatching { checkArchive(context, target, versionName, expectedVersionCode) }
            if (valid.isSuccess) {
                if (cancel.get()) throw InterruptedException("cancelled")
                onProgress(100)
                return@synchronized target
            }
        }
        val candidates = urls.map { it.trim() }.filter { it.isNotEmpty() }
            .ifEmpty { listOfNotNull(url.trim().takeIf { it.isNotEmpty() }) }
        var lastError: Exception? = null
        for ((index, candidate) in candidates.withIndex()) {
            if (cancel.get()) throw InterruptedException("cancelled")
            onAttempt(index + 1, candidates.size)
            try {
                UpdateApkPolicy.stage(target) { temp ->
                    downloadOnce(temp, candidate, cancel, expectedSize, onProgress, headers)
                    if (cancel.get()) throw InterruptedException("cancelled")
                    if (!isAcceptableApk(temp, expectedSize, expectedSha256)) {
                        throw IOException("下载文件与发布包不一致")
                    }
                    checkArchive(context, temp, versionName, expectedVersionCode)
                    if (cancel.get()) throw InterruptedException("cancelled")
                }
                onProgress(100)
                return@synchronized target
            } catch (cancelled: InterruptedException) {
                throw cancelled
            } catch (error: Exception) {
                if (cancel.get()) throw InterruptedException("cancelled")
                // 字节已和官方摘要一致时，系统解析/签名错误换镜像也无法解决。
                if (error is InvalidPackage && !expectedSha256.isNullOrBlank()) throw error
                lastError = error
                Log.w(TAG, "download candidate failed: ${error.javaClass.simpleName}")
            }
        }
        throw lastError ?: IOException("没有可用的下载地址")
    }

    internal fun downloadOnce(
        partial: File,
        url: String,
        cancel: AtomicBoolean,
        expectedSize: Long,
        onProgress: (percent: Int) -> Unit,
        headers: Map<String, String>,
    ) {
        onProgress(0)
        val builder = Request.Builder()
            .url(url)
            .header("Accept", "application/octet-stream")
            .header("User-Agent", "HongguoWatch/${BuildConfig.VERSION_NAME}")
        headers.forEach { (name, value) ->
            if (name.isNotBlank() && value.isNotBlank()) builder.header(name, value)
        }
        RequestScope.execute(http.newCall(builder.get().build())) { response ->
            if (response.code != 200) throw IOException("HTTP ${response.code}")
            val body = response.body ?: throw IOException("空响应")
            val declared = body.contentLength()
            if (expectedSize > 0L && declared > 0L && declared != expectedSize) {
                throw IOException("响应长度与发布包不符")
            }
            val total = expectedSize.takeIf { it > 0L } ?: declared
            var lastPercent = 0
            var complete = 0L
            body.byteStream().use { input ->
                FileOutputStream(partial).use { output ->
                    val buf = ByteArray(32 * 1024)
                    while (true) {
                        if (cancel.get()) throw InterruptedException("cancelled")
                        val n = input.read(buf)
                        if (n < 0) break
                        complete += n
                        if (total > 0L && complete > total) throw IOException("下载超出预期大小")
                        output.write(buf, 0, n)
                        val percent = UpdateApkPolicy.progress(complete, total)
                        if (percent != lastPercent) {
                            lastPercent = percent
                            onProgress(percent)
                        }
                    }
                    if (total > 0 && complete != total) throw IOException("安装包下载不完整")
                    output.fd.sync()
                }
            }
        }
    }

    fun canRequestInstall(context: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.packageManager.canRequestPackageInstalls()
        } else {
            true
        }
    }

    fun openUnknownSourcesSettings(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val intent = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES).apply {
            data = Uri.parse("package:${context.packageName}")
            if (context !is android.app.Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
    }

    fun install(context: Context, apkFile: File) {
        if (!apkFile.exists() || apkFile.length() <= 0L) {
            throw IllegalStateException("安装包不存在")
        }
        val uri = FileProvider.getUriForFile(
            context,
            context.packageName + AUTHORITY_SUFFIX,
            apkFile,
        )
        // 重新尝试也重新计算保留期。安装系统取得的是 URI，稍后才会跨进程打开。
        apkFile.setLastModified(System.currentTimeMillis())
        requestInstall(context, uri)
    }

    internal fun requestInstall(context: Context, uri: Uri) {
        require(uri.scheme == "content")
        if (!canRequestInstall(context)) {
            openUnknownSourcesSettings(context)
            throw SecurityException("need_install_permission")
        }
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, APK_MIME)
            clipData = ClipData.newRawUri("APK", uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            if (context !is android.app.Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
    }
}
