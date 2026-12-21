package com.hongguo.watch.data

import java.io.File
import java.util.concurrent.TimeUnit

/** 安装 APK 的有效期与视频离线缓存无关。只在新进程启动时回收，不在安装中启动计时器。 */
internal object UpdateApkPolicy {
    val retentionMs = TimeUnit.DAYS.toMillis(1)

    fun expired(lastUsed: Long, now: Long): Boolean =
        lastUsed > 0L && now - lastUsed >= retentionMs

    fun alreadyInstalled(
        installedCode: Long,
        installedName: String,
        candidateCode: Long,
        candidateName: String?,
    ): Boolean = candidateCode > 0 && (installedCode > candidateCode ||
        (installedCode == candidateCode && installedName == candidateName))

    /** 同名热修复的每个构建使用独立路径，避免重试时覆盖已交给系统的文件。 */
    fun storageName(name: String, versionCode: Int?, digest: String?): String {
        val hash = digest?.takeIf { it.matches(Regex("[0-9a-fA-F]{64}")) }?.take(16)?.lowercase()
        val key = hash ?: versionCode?.takeIf { it > 0 }?.toString() ?: return name
        return "${name.dropLast(4)}-$key.apk"
    }

    /** 100% 留给已经通过完整性及包信息校验、可供安装的文件。 */
    fun progress(complete: Long, total: Long): Int = if (total > 0L) {
        ((complete * 100L) / total).coerceIn(0, 99).toInt()
    } else {
        (complete / (256L * 1024L)).coerceIn(0, 99).toInt()
    }

    // 与目标在同一个目录，重命名失败时不向最终路径逐字节复制。
    inline fun stage(target: File, writeAndVerify: (File) -> Unit) {
        val staged = File.createTempFile("incoming-", ".apk", target.parentFile)
        try {
            writeAndVerify(staged)
            if (!staged.renameTo(target)) throw java.io.IOException("无法保存安装包，请检查剩余空间")
        } finally {
            staged.delete()
        }
    }
}
