// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.ui

import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.os.Process
import android.widget.Toast
import androidx.core.content.IntentCompat
import com.hongguo.watch.R

/** Receive one externally granted document, never a file path, web URL, or pasted text. */
class BookImportActivity : WatchDisplayActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (WatchUi.isCompactWatch(this)) WatchUi.applyImmersive(this)
        val uri = runCatching {
            when (intent.action) {
                Intent.ACTION_VIEW -> intent.data
                Intent.ACTION_SEND -> IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)
                    ?: intent.clipData?.takeIf { it.itemCount == 1 }?.getItemAt(0)?.uri
                else -> null
            }
        }.getOrNull()
        if (uri == null || uri.scheme != "content" || uri.authority.isNullOrBlank() ||
            uri.authority == "$packageName.fileprovider" ||
            intent.type !in setOf("text/plain", "application/epub+zip") ||
            checkUriPermission(uri, Process.myPid(), Process.myUid(), Intent.FLAG_GRANT_READ_URI_PERMISSION) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            Toast.makeText(this, "请从文件管理器分享可读取的 TXT 或 EPUB 文件", Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        confirmWatchAction(
            R.string.reader_import_title, "将这份电子书保存到本机书架？原文件会保留。",
            R.string.reader_add, onCancel = ::finish,
        ) {
            startActivity(Intent(this, BookshelfActivity::class.java).setData(uri)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
            finish()
        }
    }
}
