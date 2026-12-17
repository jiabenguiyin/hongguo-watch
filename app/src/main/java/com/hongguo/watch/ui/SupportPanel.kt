// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.ui

import android.content.res.Resources
import android.graphics.Bitmap
import android.graphics.BitmapRegionDecoder
import android.graphics.Color
import android.graphics.Rect
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import com.hongguo.watch.R
import com.hongguo.watch.databinding.PanelSupportBinding
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** 只在用户打开面板时本地读取。切换渠道时先清空旧码，避免标题与收款方错位。 */
internal fun AboutActivity.showSupportPanel() {
    val panel = WatchPanel(this, getText(R.string.about_support_title))
    val ui = PanelSupportBinding.inflate(layoutInflater)
    panel.listBody(ui.root)
    var wechat = true
    var expanded = false
    var renderJob: Job? = null
    var wechatImage: Bitmap? = null

    fun render() {
        val image = ui.supportQr
        val size = minOf(image.width, image.height - image.paddingBottom, 600)
        if (size <= 0) return
        val showWechat = wechat
        val label = if (showWechat) R.string.about_support_scan_wechat else R.string.about_support_scan_afdian
        ui.supportInstructions.setText(label)
        image.contentDescription = getString(
            if (expanded) R.string.about_support_shrink else R.string.about_support_enlarge,
            getString(label),
        )
        renderJob?.cancel()
        image.setImageDrawable(null)
        renderJob = lifecycleScope.launch {
            try {
                val bitmap = if (showWechat) {
                    wechatImage ?: withContext(Dispatchers.IO) { resources.wechatRewardImage() }
                        .also { wechatImage = it }
                } else withContext(Dispatchers.Default) { afdianBitmap(size) }
                image.setImageBitmap(bitmap)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                ui.supportInstructions.isVisible = true
                ui.supportInstructions.text = if (showWechat) getString(R.string.about_support_unavailable)
                    else getString(R.string.about_support_fallback, AfdianProfile.URL)
            }
        }
    }

    fun select(useWechat: Boolean) {
        wechat = useWechat
        ui.supportWechat.isSelected = wechat
        ui.supportAfdian.isSelected = !wechat
        render()
    }
    ui.supportWechat.setOnClickListener { if (!wechat) select(true) }
    ui.supportAfdian.setOnClickListener { if (wechat) select(false) }
    ui.supportQr.setOnClickListener {
        if (ui.supportQr.drawable == null && !expanded) return@setOnClickListener
        expanded = !expanded
        // 圆表的固定返回栏在上方，放大时给码的下边缘多留一点空间。
        val bottom = if (expanded && WatchUi.useRoundLayout(this)) WatchUi.dp(this, 8f) else 0
        ui.supportQr.setPadding(0, 0, 0, bottom)
        ui.supportMethods.isVisible = !expanded
        ui.supportInstructions.isVisible = !expanded
        ui.supportHint.isVisible = !expanded
    }
    ui.supportQr.addOnLayoutChangeListener { _, l, t, r, b, oldL, oldT, oldR, oldB ->
        if (r - l != oldR - oldL || b - t != oldB - oldT) render()
    }
    select(true)
    panel.setOnDismissListener { renderJob?.cancel() }
    panel.show()
}

/** 原始微信赞赏卡 1149×1149，仅读取完整码和四周白边，不重新编码或重绘微信码。 */
@Suppress("DEPRECATION")
private fun Resources.wechatRewardImage(): Bitmap = openRawResource(R.raw.wechat_reward).use { input ->
    val decoder = requireNotNull(BitmapRegionDecoder.newInstance(input, false))
    try {
        check(decoder.width == 1149 && decoder.height == 1149)
        requireNotNull(decoder.decodeRegion(Rect(310, 155, 838, 683), null)).apply {
            density = Bitmap.DENSITY_NONE
        }
    } finally {
        decoder.recycle()
    }
}

private fun afdianBitmap(size: Int): Bitmap {
    val matrix = AfdianProfile.qr(size)
    val pixels = IntArray(matrix.width * matrix.height) { index ->
        if (matrix[index % matrix.width, index / matrix.width]) Color.BLACK else Color.WHITE
    }
    return Bitmap.createBitmap(pixels, matrix.width, matrix.height, Bitmap.Config.RGB_565).apply {
        density = Bitmap.DENSITY_NONE
    }
}
