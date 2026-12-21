package com.hongguo.watch.data

import android.content.ContentResolver
import android.content.ContentValues
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import androidx.annotation.RequiresApi
import java.io.File
import java.io.IOException

/** 只有用户主动选择另存时才写入公共目录，导出文件不参与应用内更新清理。 */
internal object UpdateApkExport {
    @RequiresApi(29)
    fun toDownloads(resolver: ContentResolver, file: File, displayName: String): Uri {
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
            put(MediaStore.MediaColumns.MIME_TYPE, UpdateApkInstaller.APK_MIME)
            put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: throw IOException("下载目录不可用")
        try {
            copy(resolver, file, uri)
            val publish = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
            if (resolver.update(uri, publish, null, null) != 1) throw IOException("保存未完成")
            return uri
        } catch (e: Exception) {
            runCatching { resolver.delete(uri, null, null) }
            throw e
        }
    }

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
