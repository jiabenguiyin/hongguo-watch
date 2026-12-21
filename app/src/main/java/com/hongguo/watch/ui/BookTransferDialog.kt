// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.ui

import android.graphics.Bitmap
import android.graphics.Color
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.view.Gravity
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.hongguo.watch.R
import com.hongguo.watch.data.reader.BookShelf
import com.hongguo.watch.data.reader.BookTransfer
import com.hongguo.watch.data.reader.ImportResult
import com.hongguo.watch.data.reader.InvalidBook
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.Inet4Address

internal fun readerQr(url: String, size: Int): Bitmap {
    val code = QRCodeWriter().encode(url, BarcodeFormat.QR_CODE, size, size, mapOf(EncodeHintType.MARGIN to 4))
    return Bitmap.createBitmap(
        IntArray(size * size) { i -> if (code[i % size, i / size]) Color.BLACK else Color.WHITE },
        size, size, Bitmap.Config.RGB_565,
    )
}

/** QR code is generated locally and never put in the event log. Dismissal interrupts accept/read. */
internal fun BookshelfActivity.showTransfer(
    shelf: BookShelf,
    onBook: (ImportResult) -> Unit,
): WatchPanel {
    val panel = WatchPanel(this, getText(R.string.reader_phone))
    val body = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER
    }
    val qr = ImageView(this).apply {
        contentDescription = "用手机扫码传书"
        scaleType = ImageView.ScaleType.FIT_CENTER
    }
    val hint = TextView(this).apply {
        text = "正在准备…"
        gravity = Gravity.CENTER
        setTextColor(ContextCompat.getColor(context, R.color.watch_label))
        textSize = 11f
        setPadding(0, WatchUi.dp(context, 4f), 0, 0)
    }
    body.addView(qr, LinearLayout.LayoutParams(-1, 0, 1f))
    body.addView(hint, -1, -2)
    panel.listBody(body)
    panel.show()
    var server: BookTransfer? = null
    val timeout = lifecycleScope.launch {
        delay(3 * 60_000L)
        if (panel.isShowing) {
            server?.close()
            qr.visibility = View.GONE
            hint.text = "二维码已过期，返回后重新传书"
        }
    }
    val running = lifecycleScope.launch {
        fun error(text: String) {
            qr.visibility = View.GONE
            hint.text = text
        }
        try {
            val result = withContext(Dispatchers.IO) {
                val cm = getSystemService(ConnectivityManager::class.java)
                // Some watches keep the paired phone as the default route even on local Wi-Fi.
                @Suppress("DEPRECATION")
                val addr = cm?.allNetworks?.firstNotNullOfOrNull { net ->
                    if (cm.getNetworkCapabilities(net)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) != true) {
                        return@firstNotNullOfOrNull null
                    }
                    cm.getLinkProperties(net)?.linkAddresses?.map { it.address }
                        ?.filterIsInstance<Inet4Address>()?.firstOrNull { it.isSiteLocalAddress }
                }
                    ?: throw InvalidBook("请让手表和手机连接同一家庭 Wi-Fi 后重试")
                val page = resources.openRawResource(R.raw.reader_transfer).use { it.readBytes() }
                BookTransfer(addr, shelf, page).use { receiver ->
                    val size = minOf(resources.displayMetrics.widthPixels, resources.displayMetrics.heightPixels)
                        .coerceIn(200, 560)
                    val image = readerQr(receiver.url, size)
                    withContext(Dispatchers.Main) {
                        server = receiver
                        qr.setImageBitmap(image)
                        hint.text = "同一 Wi-Fi 扫码 · 3 分钟有效\n仅在可信网络下使用"
                    }
                    receiver.receive {
                        hint.post {
                            if (panel.isShowing) {
                                qr.visibility = View.GONE
                                hint.text = "正在接收，请保持页面打开"
                            }
                        }
                    }
                }
            }
            if (panel.isShowing) {
                panel.dismiss()
                onBook(result)
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (issue: InvalidBook) {
            error(issue.message ?: "无法导入这本书")
        } catch (_: Exception) {
            if (timeout.isActive) error("传书失败，请检查 Wi-Fi 或使用本地文件")
        } finally {
            timeout.cancel()
            server?.close()
        }
    }
    panel.setOnDismissListener {
        timeout.cancel()
        running.cancel()
        server?.close()
    }
    return panel
}
