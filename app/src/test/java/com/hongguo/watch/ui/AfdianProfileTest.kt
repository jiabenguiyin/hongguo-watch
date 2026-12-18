package com.hongguo.watch.ui

import com.google.zxing.BinaryBitmap
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import org.junit.Assert.assertEquals
import org.junit.Test

class AfdianProfileTest {
    @Test
    fun watchQrDecodesToThePublicProfileWithoutTrackingOrPaymentParameters() {
        for (size in listOf(115, 153, 184, 208, 223, 280)) {
            val qr = AfdianProfile.qr(size)
            assertEquals(size, qr.width)
            assertEquals(size, qr.height)
            val pixels = IntArray(size * size) { if (qr[it % size, it / size]) 0 else 0xffffff }
            val image = BinaryBitmap(HybridBinarizer(RGBLuminanceSource(size, size, pixels)))
            assertEquals("https://ifdian.net/a/hongguowatch", QRCodeReader().decode(image).text)
        }
    }
}
