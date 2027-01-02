// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.ui

import android.graphics.Bitmap
import android.graphics.Color
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.view.doOnPreDraw
import androidx.lifecycle.lifecycleScope
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.hongguo.watch.R
import com.hongguo.watch.data.reader.BookShelf
import com.hongguo.watch.data.reader.BookTransfer
import com.hongguo.watch.data.reader.FontTransfer
import com.hongguo.watch.data.reader.ImportResult
import com.hongguo.watch.data.reader.InvalidReaderFile
import com.hongguo.watch.data.reader.ReaderFontFile
import com.hongguo.watch.data.reader.ReaderFontStore
import com.hongguo.watch.data.reader.ReaderTransfer
import com.hongguo.watch.data.reader.TransferKind
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.net.Inet4Address
import kotlin.coroutines.resume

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
): WatchPanel = showReaderTransfer(TransferKind.BOOK, getText(R.string.reader_phone),
    { address, form -> BookTransfer(address, shelf, form) }, onBook)

internal fun BookReaderActivity.showFontTransfer(
    store: ReaderFontStore,
    onFont: (ReaderFontFile) -> Unit,
): WatchPanel = showReaderTransfer(TransferKind.FONT, getText(R.string.reader_phone_font),
    { address, form -> FontTransfer(address, store, form) }, onFont)

private fun <T : Any> WatchDisplayActivity.showReaderTransfer(
    kind: TransferKind,
    title: CharSequence,
    open: (Inet4Address, ByteArray) -> ReaderTransfer<T>,
    onReceived: (T) -> Unit,
): WatchPanel {
    val panel = WatchPanel(this, title)
    val body = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER
    }
    val qr = ImageView(this).apply {
        contentDescription = "用手机扫码上传${kind.noun}"
        scaleType = ImageView.ScaleType.CENTER_INSIDE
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
    var server: ReaderTransfer<T>? = null
    val timeout = lifecycleScope.launch {
        delay(3 * 60_000L)
        if (panel.isShowing) {
            server?.close()
            panel.window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            qr.visibility = View.GONE
            hint.text = "二维码已过期，请返回后重新扫码"
        }
    }
    val running = lifecycleScope.launch {
        fun error(text: String) {
            panel.window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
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
                    ?: throw InvalidReaderFile("请让手表和手机连接同一家庭 Wi-Fi 后重试")
                val template = resources.openRawResource(R.raw.reader_transfer).bufferedReader().use { it.readText() }
                open(addr, kind.form(template)).use { receiver ->
                    // 按标题、提示和圆屏安全边距之外的实际像素生成，避免整屏二维码再缩小。
                    val size = withContext(Dispatchers.Main) {
                        if (!timeout.isActive || !panel.isShowing) throw CancellationException()
                        server = receiver
                        panel.window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                        hint.text = "同一 Wi-Fi 扫码 · 3 分钟有效\n仅在可信网络下使用"
                        suspendCancellableCoroutine<Int> { continuation ->
                            qr.doOnPreDraw {
                                if (continuation.isActive) continuation.resume(minOf(qr.width, qr.height, 560))
                            }
                        }
                    }
                    if (size < 1) throw InvalidReaderFile("请先调小手表显示比例")
                    val image = readerQr(receiver.url, size).apply { density = Bitmap.DENSITY_NONE }
                    withContext(Dispatchers.Main) { qr.setImageBitmap(image) }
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
            if (panel.isShowing && timeout.isActive) {
                panel.dismiss()
                onReceived(result)
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (issue: InvalidReaderFile) {
            if (timeout.isActive) error(issue.message ?: "无法导入${kind.noun}")
        } catch (_: Exception) {
            if (timeout.isActive) error("传输失败，请检查 Wi-Fi 后重试")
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
