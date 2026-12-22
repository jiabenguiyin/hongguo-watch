package com.hongguo.watch.data

import android.content.ContentResolver
import android.net.Uri
import androidx.annotation.RequiresApi
import java.io.File
import java.io.IOException

/** 只有用户主动选择另存时才写入公共目录，导出文件不参与应用内更新清理。 */
internal object UpdateApkExport {
    @RequiresApi(29)
    fun toDownloads(resolver: ContentResolver, file: File, displayName: String): Uri =
        writeDownload(resolver, displayName, UpdateApkInstaller.APK_MIME) { copy(resolver, file, it) }

    fun copy(resolver: ContentResolver, file: File, uri: Uri) {
        val expected = file.length()
        if (expected <= 0L) throw IOException("安装包不存在")
        val written = file.inputStream().use { input ->
            val stream = resolver.openOutputStream(uri, "w") ?: throw IOException("文件不可写")
            stream.use { input.copyTo(it, 32 * 1024) }
        }
        if (written != expected) throw IOException("文件复制不完整")
    }

    /** 公共目录副本可被移动或修改。安装前重新核对实际内容，不依赖文件名。 */
    fun matches(resolver: ContentResolver, uri: Uri, file: File, expectedSha256: String?): Boolean {
        val digest = expectedSha256?.trim()?.takeIf { it.isNotEmpty() }
            ?: UpdateApkInstaller.sha256Hex(file) ?: return false
        val saved = resolver.openInputStream(uri)?.use { UpdateApkInstaller.sha256Hex(it, file.length()) }
        return saved != null && digest.equals(saved, ignoreCase = true)
    }
}
