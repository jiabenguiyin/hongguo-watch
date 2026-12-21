// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.data.cache

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Environment
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

data class ResolvedCacheLocation(
    val configuredPath: String,
    val activeBaseDir: File,
    val kind: CacheStorageKind,
    val fallbackToInternal: Boolean,
    val fallbackReason: String = "",
    val optionIndex: Int = 1,
    val volumeTag: String = "",
) {
    val isDefaultInternal: Boolean
        get() = configuredPath.isEmpty() && !fallbackToInternal && kind == CacheStorageKind.INTERNAL
}

sealed interface SwitchCacheLocationResult {
    data class Success(
        val location: ResolvedCacheLocation,
        val migration: CacheMigrationSummary?,
    ) : SwitchCacheLocationResult

    data class AlreadyActive(
        val location: ResolvedCacheLocation,
    ) : SwitchCacheLocationResult

    data class Blocked(
        val check: WriteCheckResult,
    ) : SwitchCacheLocationResult

    data class Failed(
        val message: String,
        val lowStorage: Boolean = false,
    ) : SwitchCacheLocationResult
}

/**
 * 离线缓存存储位置管理器（视频缓存 + 离线弹幕共用根目录）。
 *
 * - 使用同步 `SharedPreferences` 持久化路径，保证冷启动 `AppContainer` 构造阶段即可立即定位到内存卡，不与后台下载队列竞态；
 * - 优先发现 `getExternalFilesDirs(null)` 下的免权限外置 SD/TF 卡应用目录，兼顾 Android 7–14；
 * - Android 10 及以下额外探测点读笔常见的非标准挂载点（如 `/mnt/extsd`、`/storage/sdcard1`），并支持手动输入任意绝对路径；
 * - 内存卡拔出或启动期未挂载时自动回退内部存储且不清空用户配置，插回后自动恢复。
 */
class CacheStorageManager(context: Context) {
    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val smart = MutableStateFlow(prefs.getBoolean(KEY_SMART_DOWNLOAD, true))
    val smartDownloads = smart.asStateFlow()

    fun setSmartDownloads(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_SMART_DOWNLOAD, enabled).apply()
        smart.value = enabled
    }

    var storeMore: Boolean
        get() = prefs.getBoolean(KEY_STORE_MORE, false)
        set(value) { prefs.edit().putBoolean(KEY_STORE_MORE, value).apply() }

    fun internalBaseDir(): File = appContext.filesDir

    fun configuredPath(): String = prefs.getString(KEY_CUSTOM_BASE_PATH, "").orEmpty().trim()

    fun appOwnedBaseDirs(): List<File> {
        val result = ArrayList<File>()
        result += appContext.filesDir
        runCatching { appContext.getExternalFilesDirs(null) }
            .getOrNull()
            ?.filterNotNull()
            ?.forEach { result += it }
        return result
    }

    fun hasLegacyWritePermission(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Build.VERSION.SDK_INT > 29) {
            return true
        }
        return ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.WRITE_EXTERNAL_STORAGE,
        ) == PackageManager.PERMISSION_GRANTED
    }

    fun needsPermissionFor(targetDir: File): Boolean =
        CacheStoragePolicy.needsLegacyStoragePermission(
            sdkInt = Build.VERSION.SDK_INT,
            targetDir = targetDir,
            appOwnedDirs = appOwnedBaseDirs(),
        ) && !hasLegacyWritePermission()

    /**
     * 解析当前生效的缓存根目录。
     * 若用户配置的外置卡/自定义目录此时不可写（如拔卡、开机挂载延迟），自动回退内部存储但不擦除配置。
     */
    fun resolveActiveLocation(): ResolvedCacheLocation {
        val internal = internalBaseDir()
        val configured = configuredPath()
        if (configured.isEmpty()) {
            return ResolvedCacheLocation(
                configuredPath = "",
                activeBaseDir = internal,
                kind = CacheStorageKind.INTERNAL,
                fallbackToInternal = false,
            )
        }
        val target = File(configured)
        if (CacheStoragePolicy.isSameLocation(target, internal)) {
            return ResolvedCacheLocation(
                configuredPath = "",
                activeBaseDir = internal,
                kind = CacheStorageKind.INTERNAL,
                fallbackToInternal = false,
            )
        }
        val check = checkTargetPath(target)
        if (!check.ok) {
            return ResolvedCacheLocation(
                configuredPath = configured,
                activeBaseDir = internal,
                kind = CacheStorageKind.INTERNAL,
                fallbackToInternal = true,
                fallbackReason = check.detail,
            )
        }
        val matched = discoverPresetOptions().firstOrNull {
            CacheStoragePolicy.isSameLocation(it.baseDir, target)
        }
        return if (matched != null) {
            ResolvedCacheLocation(
                configuredPath = configured,
                activeBaseDir = target,
                kind = matched.kind,
                fallbackToInternal = false,
                optionIndex = matched.index,
                volumeTag = matched.volumeTag,
            )
        } else {
            ResolvedCacheLocation(
                configuredPath = configured,
                activeBaseDir = target,
                kind = CacheStorageKind.CUSTOM,
                fallbackToInternal = false,
            )
        }
    }

    /** 枚举本机可用的预设缓存位置（默认内部存储 + 免权限扩展/外置 SD 卡目录 + 老系统常见 TF 卡挂载点）。 */
    fun discoverPresetOptions(): List<CacheStorageOption> {
        val options = ArrayList<CacheStorageOption>()
        val seenCanonical = HashSet<String>()
        val coveredMountRoots = HashSet<String>()

        val internal = internalBaseDir()
        val internalTotal = safeTotalBytes(internal)
        seenCanonical += CacheStoragePolicy.canonicalOrAbsolute(internal)
        options += CacheStorageOption(
            kind = CacheStorageKind.INTERNAL,
            baseDir = internal,
            freeBytes = safeAvailableBytes(internal),
            totalBytes = internalTotal,
            removable = false,
            requiresPermission = false,
        )

        val externalDirs = runCatching { appContext.getExternalFilesDirs(null) }
            .getOrNull()
            .orEmpty()
        var sdCount = 0
        externalDirs.forEachIndexed { idx, dir ->
            if (dir == null) return@forEachIndexed
            val canonical = CacheStoragePolicy.canonicalOrAbsolute(dir)
            if (!seenCanonical.add(canonical)) return@forEachIndexed
            val state = runCatching { Environment.getExternalStorageState(dir) }
                .getOrDefault(Environment.MEDIA_UNKNOWN)
            val usable = when (state) {
                Environment.MEDIA_MOUNTED -> true
                Environment.MEDIA_UNKNOWN -> CacheStoragePolicy.probeWritable(dir).ok
                else -> false
            }
            if (!usable) return@forEachIndexed
            val removable = runCatching { Environment.isExternalStorageRemovable(dir) }
                .getOrElse { idx > 0 }
            val isSd = removable || idx > 0
            if (isSd) sdCount++
            extractMountRoot(dir)?.let { coveredMountRoots += it }
            options += CacheStorageOption(
                kind = if (isSd) CacheStorageKind.EXTERNAL_SD else CacheStorageKind.EXTERNAL_APP,
                baseDir = dir,
                freeBytes = safeAvailableBytes(dir),
                totalBytes = safeTotalBytes(dir),
                removable = isSd,
                requiresPermission = false,
                index = if (isSd) sdCount else 1,
                volumeTag = if (isSd) extractVolumeTag(dir) else "",
            )
        }

        // Android 10 及以下点读笔 / 老手表常见非标准外置 TF 卡挂载点（未注册到 StorageManager 的情况）
        if (Build.VERSION.SDK_INT <= 29) {
            discoverLegacyRemovableMounts(coveredMountRoots, internalTotal).forEach { mountRoot ->
                val candidate = File(mountRoot, LEGACY_SD_FOLDER_NAME)
                val canonical = CacheStoragePolicy.canonicalOrAbsolute(candidate)
                if (!seenCanonical.add(canonical)) return@forEach
                sdCount++
                options += CacheStorageOption(
                    kind = CacheStorageKind.EXTERNAL_SD,
                    baseDir = candidate,
                    freeBytes = safeAvailableBytes(mountRoot),
                    totalBytes = safeTotalBytes(mountRoot),
                    removable = true,
                    requiresPermission = !hasLegacyWritePermission(),
                    index = sdCount,
                    volumeTag = mountRoot.name,
                )
            }
        }

        return options
    }

    /** 检查目标路径是否可写；在 Android 11+ 拦截外部私有目录以外的路径时返回清晰分区存储提示。 */
    fun checkTargetPath(targetDir: File): WriteCheckResult {
        if (needsPermissionFor(targetDir)) {
            return WriteCheckResult(
                ok = false,
                failure = WriteCheckFailure.PERMISSION_DENIED,
                detail = "需要存储读写权限",
            )
        }
        val probe = CacheStoragePolicy.probeWritable(targetDir)
        if (probe.ok) return probe
        val isAppOwned = appOwnedBaseDirs().any {
            CacheStoragePolicy.isAncestorOrSame(it, targetDir)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && !isAppOwned) {
            return WriteCheckResult(
                ok = false,
                failure = WriteCheckFailure.SCOPED_STORAGE_BLOCKED,
                detail = probe.detail,
            )
        }
        return probe
    }

    /**
     * 切换离线缓存根目录（可选先迁移旧缓存并删除旧文件释放内置空间）。
     * 调用方应先确认没有正在下载或排队的任务。
     */
    suspend fun switchLocation(
        targetBaseDir: File?,
        migrateExisting: Boolean,
        videoCache: VideoCacheManager,
        danmakuCache: DanmakuCacheStore,
    ): SwitchCacheLocationResult = withContext(Dispatchers.IO) {
        val internal = internalBaseDir()
        val target = targetBaseDir ?: internal
        val isDefault = CacheStoragePolicy.isSameLocation(target, internal)

        if (!isDefault) {
            val check = checkTargetPath(target)
            if (!check.ok) {
                return@withContext SwitchCacheLocationResult.Blocked(check)
            }
        }

        val currentBase = videoCache.rootDirectory().parentFile ?: internal
        val sameAsActive = CacheStoragePolicy.isSameLocation(currentBase, target)
        if (sameAsActive) {
            persistPath(if (isDefault) "" else target.absolutePath)
            return@withContext SwitchCacheLocationResult.AlreadyActive(resolveActiveLocation())
        }

        var migration: CacheMigrationSummary? = null
        if (migrateExisting) {
            try {
                migration = CacheStoragePolicy.migrateCacheDirectories(
                    fromBase = currentBase,
                    toBase = target,
                    availableBytesProvider = { safeAvailableBytes(it) },
                )
            } catch (io: IOException) {
                return@withContext SwitchCacheLocationResult.Failed(
                    message = io.message.orEmpty(),
                    lowStorage = VideoCacheManager.isNoSpace(io),
                )
            }
        }

        try {
            videoCache.switchRootDirectory(File(target, VideoCacheManager.DIR_NAME))
            danmakuCache.switchRootDirectory(File(target, DanmakuCacheStore.DIR_NAME))
            persistPath(if (isDefault) "" else target.absolutePath)
            SwitchCacheLocationResult.Success(
                location = resolveActiveLocation(),
                migration = migration,
            )
        } catch (io: IOException) {
            SwitchCacheLocationResult.Failed(
                message = io.message.orEmpty(),
                lowStorage = VideoCacheManager.isNoSpace(io),
            )
        }
    }

    private fun persistPath(path: String) {
        prefs.edit().putString(KEY_CUSTOM_BASE_PATH, path).commit()
    }

    private fun discoverLegacyRemovableMounts(
        coveredMountRoots: Set<String>,
        internalTotalBytes: Long,
    ): List<File> {
        val candidates = LinkedHashMap<String, File>()

        fun consider(dir: File) {
            if (!dir.exists() || !dir.isDirectory) return
            val canonical = CacheStoragePolicy.canonicalOrAbsolute(dir)
            if (canonical in coveredMountRoots || canonical in candidates) return
            if (coveredMountRoots.any { canonical.startsWith("$it/") || it.startsWith("$canonical/") }) return
            val total = safeTotalBytes(dir)
            if (total <= 0L) return
            // 避免把内置存储的别名挂载（如 /storage/sdcard0）误判成外置内存卡
            if (internalTotalBytes > 0L && total == internalTotalBytes &&
                (dir.name.equals("sdcard0", ignoreCase = true) || dir.name.equals("sdcard", ignoreCase = true))
            ) {
                return
            }
            candidates[canonical] = dir
        }

        runCatching {
            File("/storage").listFiles()?.forEach { child ->
                val name = child.name
                if (name == "emulated" || name == "self" || name == "enc_emulated" || name.startsWith(".")) {
                    return@forEach
                }
                consider(child)
            }
        }
        LEGACY_MOUNT_HINTS.forEach { path -> consider(File(path)) }
        return candidates.values.toList()
    }

    private fun extractMountRoot(appExternalDir: File): String? {
        val path = CacheStoragePolicy.canonicalOrAbsolute(appExternalDir)
        val marker = "/Android/data/"
        val idx = path.indexOf(marker)
        return if (idx > 0) path.substring(0, idx) else null
    }

    private fun extractVolumeTag(appExternalDir: File): String {
        val root = extractMountRoot(appExternalDir) ?: return ""
        val name = File(root).name
        return if (name.isBlank() || name == "0" || name == "emulated") "" else name
    }

    private fun safeAvailableBytes(dir: File): Long =
        runCatching { VideoCacheManager.availableBytes(dir) }.getOrDefault(0L)

    private fun safeTotalBytes(dir: File): Long =
        runCatching { VideoCacheManager.totalBytes(dir) }.getOrDefault(0L)

    companion object {
        private const val PREFS_NAME = "cache_storage_prefs"
        private const val KEY_SMART_DOWNLOAD = "smart_video_download"
        private const val KEY_STORE_MORE = "store_more_videos"
        private const val KEY_CUSTOM_BASE_PATH = "custom_base_path"
        private const val LEGACY_SD_FOLDER_NAME = "HongguoWatch"
        private val LEGACY_MOUNT_HINTS = listOf(
            "/mnt/extsd",
            "/mnt/external_sd",
            "/mnt/sdcard1",
            "/mnt/sdcard2",
            "/mnt/tfcard",
            "/storage/sdcard1",
            "/storage/extSdCard",
        )
    }
}
