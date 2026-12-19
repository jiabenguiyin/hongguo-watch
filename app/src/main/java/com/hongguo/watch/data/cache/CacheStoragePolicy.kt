// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.data.cache

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.nio.charset.StandardCharsets

enum class CacheStorageKind {
    /** 默认应用私有内部存储 (`context.filesDir`)。 */
    INTERNAL,

    /** 主外部存储的应用私有目录 (`getExternalFilesDirs(null)[0]`)，免权限。 */
    EXTERNAL_APP,

    /** 外置 SD / TF 内存卡（应用目录免权限，或 Android ≤ 10 挂载根目录）。 */
    EXTERNAL_SD,

    /** 用户手动输入的自定义绝对路径。 */
    CUSTOM,
}

data class CacheStorageOption(
    val kind: CacheStorageKind,
    val baseDir: File,
    val freeBytes: Long,
    val totalBytes: Long,
    val removable: Boolean,
    val requiresPermission: Boolean,
    val index: Int = 1,
    val volumeTag: String = "",
)

enum class WriteCheckFailure {
    INVALID_PATH,
    NOT_WRITABLE,
    PERMISSION_DENIED,
    SCOPED_STORAGE_BLOCKED,
}

data class WriteCheckResult(
    val ok: Boolean,
    val failure: WriteCheckFailure? = null,
    val detail: String = "",
)

data class CacheMigrationSummary(
    val videoFilesCopied: Int,
    val danmakuFilesCopied: Int,
    val copiedBytes: Long,
)

/**
 * 离线缓存路径规范化、可写性探测、SD 卡安全落盘（FAT32/exFAT/FUSE 兼容）及跨目录迁移策略。
 * 纯 JVM 实现，不依赖 Android Framework，便于完整单元测试覆盖。
 */
object CacheStoragePolicy {
    private const val INDEX_NAME = "index.json"
    private const val PROBE_PREFIX = ".hg_write_probe_"
    private const val MIGRATE_TMP_SUFFIX = ".migtmp"
    private const val COPY_BUF_BYTES = 128 * 1024

    /** 迁移后在目标磁盘额外保留的余量，防止把 SD 卡塞满到 0 字节导致系统异常。 */
    const val MIGRATION_HEADROOM_BYTES: Long = 16L * 1024L * 1024L

    private val FORBIDDEN_SYSTEM_PREFIXES = listOf(
        "/proc",
        "/sys",
        "/dev",
        "/system",
        "/vendor",
        "/apex",
        "/etc",
    )

    /**
     * 规范化用户输入的自定义绝对路径；不合法返回 null。
     * 拒绝相对路径、包含 `.`/`..` 的路径穿越、控制字符、根目录 `/` 及系统只读分区。
     */
    fun normalizeCustomPath(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        if (trimmed.any { it == '\u0000' || it == '\r' || it == '\n' }) return null
        if (!trimmed.startsWith('/')) return null
        val segments = trimmed.split('/').filter { it.isNotEmpty() }
        if (segments.isEmpty()) return null
        if (segments.any { it == "." || it == ".." }) return null
        val normalized = "/" + segments.joinToString("/")
        if (FORBIDDEN_SYSTEM_PREFIXES.any { prefix ->
                normalized == prefix || normalized.startsWith("$prefix/")
            }
        ) {
            return null
        }
        return normalized
    }

    fun canonicalOrAbsolute(file: File): String =
        runCatching { file.canonicalFile.path }.getOrElse { file.absoluteFile.path }

    fun isSameLocation(a: File, b: File): Boolean =
        canonicalOrAbsolute(a) == canonicalOrAbsolute(b)

    /** 判断 [ancestor] 是否与 [candidate] 相同，或是其上级目录。 */
    fun isAncestorOrSame(ancestor: File, candidate: File): Boolean {
        val a = canonicalOrAbsolute(ancestor).trimEnd(File.separatorChar)
        val c = canonicalOrAbsolute(candidate).trimEnd(File.separatorChar)
        if (a == c) return true
        if (a.isEmpty()) return c.startsWith(File.separator)
        return c.startsWith(a + File.separatorChar)
    }

    /**
     * 判断迁移源目录与目标目录是否重叠（同目录，或彼此的 video_cache/danmaku_cache 存在包含关系）。
     * 注意：允许从 `filesDir` 迁到 `filesDir/sub`（子目录不与 `filesDir/video_cache` 重叠），
     * 但严禁迁进 `filesDir/video_cache/...` 防止递归拷贝或误删源文件。
     */
    fun pathsOverlap(fromBase: File, toBase: File): Boolean {
        if (isSameLocation(fromBase, toBase)) return true
        val fromVideo = File(fromBase, VideoCacheManager.DIR_NAME)
        val toVideo = File(toBase, VideoCacheManager.DIR_NAME)
        val fromDanmaku = File(fromBase, DanmakuCacheStore.DIR_NAME)
        val toDanmaku = File(toBase, DanmakuCacheStore.DIR_NAME)
        return isAncestorOrSame(fromVideo, toBase) ||
            isAncestorOrSame(fromDanmaku, toBase) ||
            isAncestorOrSame(toVideo, fromBase) ||
            isAncestorOrSame(toDanmaku, fromBase) ||
            isAncestorOrSame(fromVideo, toVideo) ||
            isAncestorOrSame(toVideo, fromVideo) ||
            isAncestorOrSame(fromDanmaku, toDanmaku) ||
            isAncestorOrSame(toDanmaku, fromDanmaku)
    }

    /**
     * Android 6–10（API 23–29）向应用私有目录之外的自定义路径写入时，需要动态申请 `WRITE_EXTERNAL_STORAGE`。
     * 应用私有目录（`filesDir` 与 `getExternalFilesDirs`）在所有 Android 版本上均免权限。
     */
    fun needsLegacyStoragePermission(
        sdkInt: Int,
        targetDir: File,
        appOwnedDirs: List<File>,
    ): Boolean {
        if (appOwnedDirs.any { isAncestorOrSame(it, targetDir) }) return false
        return sdkInt in 23..29
    }

    /**
     * 实测目录是否可创建、写入、回读并删除临时探针文件。
     * 只看 `File.canWrite()` 在老版本点读笔 / 魔改 ROM 的 FUSE SD 卡上经常误报，必须实际落盘验证。
     */
    fun probeWritable(dir: File): WriteCheckResult {
        return try {
            if (dir.exists() && !dir.isDirectory) {
                return WriteCheckResult(false, WriteCheckFailure.NOT_WRITABLE, "目标路径是文件，不是文件夹")
            }
            if (!dir.exists() && !dir.mkdirs() && !dir.isDirectory) {
                return WriteCheckResult(false, WriteCheckFailure.NOT_WRITABLE, "无法创建目录")
            }
            val videoDir = File(dir, VideoCacheManager.DIR_NAME)
            if (videoDir.exists() && !videoDir.isDirectory) {
                return WriteCheckResult(false, WriteCheckFailure.NOT_WRITABLE, "video_cache 同名文件冲突")
            }
            val danmakuDir = File(dir, DanmakuCacheStore.DIR_NAME)
            if (danmakuDir.exists() && !danmakuDir.isDirectory) {
                return WriteCheckResult(false, WriteCheckFailure.NOT_WRITABLE, "danmaku_cache 同名文件冲突")
            }
            val probe = File(dir, "$PROBE_PREFIX${System.nanoTime()}")
            try {
                val payload = "ok".toByteArray(StandardCharsets.UTF_8)
                FileOutputStream(probe).use { out ->
                    out.write(payload)
                    out.flush()
                    runCatching { out.fd.sync() }
                }
                if (!probe.isFile || probe.length() != payload.size.toLong()) {
                    return WriteCheckResult(false, WriteCheckFailure.NOT_WRITABLE, "写入校验失败")
                }
                val readBack = probe.readText(StandardCharsets.UTF_8)
                if (readBack != "ok") {
                    return WriteCheckResult(false, WriteCheckFailure.NOT_WRITABLE, "回读校验失败")
                }
                WriteCheckResult(ok = true)
            } finally {
                runCatching { probe.delete() }
            }
        } catch (sec: SecurityException) {
            WriteCheckResult(false, WriteCheckFailure.PERMISSION_DENIED, sec.message.orEmpty())
        } catch (io: IOException) {
            WriteCheckResult(false, WriteCheckFailure.NOT_WRITABLE, io.message.orEmpty())
        }
    }

    /**
     * FAT32 / exFAT / FUSE 外置卡安全替换文件：
     * 1. 首选同目录 `renameTo`（ext4/f2fs 下一次系统调用原子完成）；
     * 2. 目标已存在且文件系统禁止覆盖式重命名时，通过 `.bak` 中转交换，断电不丢旧文件；
     * 3. 仍失败时回退为字节复制 + 长度校验，确保不会因 `AtomicMoveNotSupportedException` 落盘失败。
     */
    @Throws(IOException::class)
    fun safeReplaceFile(sourceTmp: File, target: File) {
        if (!sourceTmp.isFile) {
            throw IOException("临时文件不存在: ${sourceTmp.name}")
        }
        val expectedSize = sourceTmp.length()
        target.parentFile?.mkdirs()
        if (sourceTmp.renameTo(target)) {
            return
        }
        val backup = File(target.parentFile, "${target.name}.bak")
        var movedOldToBackup = false
        try {
            if (target.exists()) {
                if (backup.exists()) backup.delete()
                if (target.renameTo(backup)) {
                    movedOldToBackup = true
                    if (sourceTmp.renameTo(target)) {
                        runCatching { backup.delete() }
                        return
                    }
                    // 换名失败，恢复旧文件后再尝试复制回退
                    backup.renameTo(target)
                    movedOldToBackup = false
                }
            }
            copyFileWithVerify(sourceTmp, target, expectedSize)
            runCatching { sourceTmp.delete() }
            if (movedOldToBackup) runCatching { backup.delete() }
        } catch (err: IOException) {
            if (movedOldToBackup && !target.exists() && backup.isFile) {
                runCatching { backup.renameTo(target) }
            }
            throw err
        }
    }

    /**
     * 将旧目录下的离线视频与离线弹幕迁移至新目录：
     * - 先校验路径不重叠、目标可写、目标空间充足；
     * - 仅复制完整文件（跳过 `.part`/`.tmp`/`.migtmp`）；
     * - 若目标已存在旧的 `video_cache/index.json`，按剧集+分集 ID 合并索引，不覆盖已有缓存；
     * - 任一步失败自动清理本次新创建的残留文件并保留源目录不动；
     * - 全部校验完成后再删除源目录已迁移文件，立刻释放点读笔/手表极小的内置存储。
     */
    @Throws(IOException::class)
    fun migrateCacheDirectories(
        fromBase: File,
        toBase: File,
        availableBytesProvider: (File) -> Long = { VideoCacheManager.availableBytes(it) },
        headroomBytes: Long = MIGRATION_HEADROOM_BYTES,
    ): CacheMigrationSummary {
        if (pathsOverlap(fromBase, toBase)) {
            throw IOException("目标路径与当前缓存目录重叠")
        }
        val probe = probeWritable(toBase)
        if (!probe.ok) {
            throw IOException(probe.detail.ifBlank { "目标目录不可写" })
        }

        val srcVideoDir = File(fromBase, VideoCacheManager.DIR_NAME)
        val dstVideoDir = File(toBase, VideoCacheManager.DIR_NAME)
        val srcDanmakuDir = File(fromBase, DanmakuCacheStore.DIR_NAME)
        val dstDanmakuDir = File(toBase, DanmakuCacheStore.DIR_NAME)

        val srcVideoFiles = srcVideoDir.listFiles()
            ?.filter { file ->
                file.isFile &&
                    file.name != INDEX_NAME &&
                    !file.name.endsWith(".part") &&
                    !file.name.endsWith(".tmp") &&
                    !file.name.endsWith(MIGRATE_TMP_SUFFIX) &&
                    !file.name.endsWith(".bak") &&
                    file.length() > 0L
            }
            .orEmpty()
        val srcIndexFile = File(srcVideoDir, INDEX_NAME).takeIf { it.isFile && it.length() > 0L }
        val srcDanmakuFiles = srcDanmakuDir.listFiles()
            ?.filter { file ->
                file.isFile &&
                    file.name.endsWith(".json") &&
                    !file.name.endsWith(".tmp") &&
                    !file.name.endsWith(MIGRATE_TMP_SUFFIX) &&
                    file.length() > 0L
            }
            .orEmpty()

        val requiredBytes = srcVideoFiles.sumOf { it.length() } +
            (srcIndexFile?.length() ?: 0L) +
            srcDanmakuFiles.sumOf { it.length() }

        if (requiredBytes == 0L) {
            return CacheMigrationSummary(videoFilesCopied = 0, danmakuFilesCopied = 0, copiedBytes = 0L)
        }

        val freeBytes = runCatching { availableBytesProvider(toBase) }.getOrDefault(0L)
        if (freeBytes < requiredBytes + headroomBytes) {
            throw IOException(VideoCacheManager.ERR_LOW_STORAGE)
        }

        if (srcVideoFiles.isNotEmpty() || srcIndexFile != null) {
            if (!dstVideoDir.exists() && !dstVideoDir.mkdirs() && !dstVideoDir.isDirectory) {
                throw IOException("无法创建目标视频缓存目录")
            }
        }
        if (srcDanmakuFiles.isNotEmpty()) {
            if (!dstDanmakuDir.exists() && !dstDanmakuDir.mkdirs() && !dstDanmakuDir.isDirectory) {
                throw IOException("无法创建目标弹幕缓存目录")
            }
        }

        val newlyCreatedTargets = ArrayList<File>()
        val tempFiles = ArrayList<File>()
        var copiedBytes = 0L

        try {
            for (src in srcVideoFiles) {
                val dst = File(dstVideoDir, src.name)
                val existedBefore = dst.exists()
                copyIntoTargetAtomically(src, dst, tempFiles)
                if (!existedBefore) newlyCreatedTargets += dst
                copiedBytes += src.length()
            }

            if (srcIndexFile != null) {
                val dstIndex = File(dstVideoDir, INDEX_NAME)
                val existedBefore = dstIndex.exists()
                val mergedText = mergeVideoIndexes(
                    existingDstIndex = dstIndex.takeIf { it.isFile },
                    migratedSrcIndex = srcIndexFile,
                    dstVideoDir = dstVideoDir,
                )
                val indexTmp = File(dstVideoDir, "$INDEX_NAME$MIGRATE_TMP_SUFFIX")
                tempFiles += indexTmp
                indexTmp.writeText(mergedText, StandardCharsets.UTF_8)
                safeReplaceFile(indexTmp, dstIndex)
                if (!existedBefore) newlyCreatedTargets += dstIndex
                copiedBytes += srcIndexFile.length()
            }

            for (src in srcDanmakuFiles) {
                val dst = File(dstDanmakuDir, src.name)
                val existedBefore = dst.exists()
                copyIntoTargetAtomically(src, dst, tempFiles)
                if (!existedBefore) newlyCreatedTargets += dst
                copiedBytes += src.length()
            }
        } catch (err: Throwable) {
            tempFiles.forEach { runCatching { it.delete() } }
            newlyCreatedTargets.forEach { runCatching { it.delete() } }
            if (err is IOException) throw err
            throw IOException("迁移离线缓存失败: ${err.message}", err)
        }

        // 所有目标文件落盘并校验完毕后，再清理源目录中的已迁移文件，确保中断时源数据零损失。
        srcVideoFiles.forEach { runCatching { it.delete() } }
        srcIndexFile?.let { runCatching { it.delete() } }
        srcDanmakuFiles.forEach { runCatching { it.delete() } }

        return CacheMigrationSummary(
            videoFilesCopied = srcVideoFiles.size,
            danmakuFilesCopied = srcDanmakuFiles.size,
            copiedBytes = copiedBytes,
        )
    }

    /** 合并目标已有索引与迁移源索引（同一剧集分集以刚迁移的记录为准，并过滤目标不存在的坏记录）。 */
    private fun mergeVideoIndexes(
        existingDstIndex: File?,
        migratedSrcIndex: File,
        dstVideoDir: File,
    ): String {
        val mergedById = LinkedHashMap<String, JSONObject>()

        fun ingest(file: File?) {
            if (file == null || !file.isFile) return
            val arr = runCatching { JSONArray(file.readText(StandardCharsets.UTF_8)) }.getOrNull() ?: return
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val seriesId = obj.optString("seriesId").trim()
                val episodeId = obj.optString("episodeId").trim()
                val fileName = obj.optString("fileName").trim()
                if (seriesId.isEmpty() || episodeId.isEmpty() || fileName.isEmpty()) continue
                val actualFile = File(dstVideoDir, fileName)
                if (!actualFile.isFile || actualFile.length() <= 0L) continue
                val id = VideoCacheEntry.cacheId(seriesId, episodeId)
                mergedById[id] = JSONObject(obj.toString()).put("sizeBytes", actualFile.length())
            }
        }

        ingest(existingDstIndex)
        ingest(migratedSrcIndex)

        val out = JSONArray()
        mergedById.values.forEach { out.put(it) }
        return out.toString()
    }

    @Throws(IOException::class)
    private fun copyIntoTargetAtomically(src: File, dst: File, tempFiles: MutableList<File>) {
        val expectedSize = src.length()
        val tmp = File(dst.parentFile, "${dst.name}$MIGRATE_TMP_SUFFIX")
        tempFiles += tmp
        copyFileWithVerify(src, tmp, expectedSize)
        safeReplaceFile(tmp, dst)
        if (!dst.isFile || dst.length() != expectedSize) {
            throw IOException("校验目标文件大小不一致: ${dst.name}")
        }
    }

    @Throws(IOException::class)
    private fun copyFileWithVerify(src: File, dst: File, expectedSize: Long) {
        FileInputStream(src).use { input ->
            FileOutputStream(dst).use { output ->
                val buffer = ByteArray(COPY_BUF_BYTES)
                var total = 0L
                while (true) {
                    val read = input.read(buffer)
                    if (read <= 0) break
                    output.write(buffer, 0, read)
                    total += read
                }
                output.flush()
                runCatching { output.fd.sync() }
                if (total != expectedSize || dst.length() != expectedSize) {
                    throw IOException("复制文件不完整: ${src.name}")
                }
            }
        }
    }

    /** 紧凑展示长路径，适配小屏手表与点读笔，保留开头卷标与末尾目录名。 */
    fun formatCompactPath(path: String, maxChars: Int = 28): String {
        val clean = path.trim()
        if (clean.length <= maxChars || maxChars < 10) return clean
        val headLen = (maxChars - 3) / 2
        val tailLen = maxChars - 3 - headLen
        return clean.take(headLen) + "..." + clean.takeLast(tailLen)
    }
}
