// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.ui

import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.common.BitMatrix
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel

/** 仅编码已核对的创作者公开主页。离线生成，不附带账号、设备标识或订单信息。 */
internal object AfdianProfile {
    const val URL = "https://ifdian.net/a/hongguowatch"

    fun qr(size: Int): BitMatrix = QRCodeWriter().encode(
        URL, BarcodeFormat.QR_CODE, size, size,
        mapOf(EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.M, EncodeHintType.MARGIN to 4),
    )
}
