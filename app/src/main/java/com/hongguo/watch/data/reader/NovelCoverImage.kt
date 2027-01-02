// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.data.reader

import android.content.Context
import android.graphics.Bitmap
import android.graphics.drawable.BitmapDrawable
import coil.imageLoader
import coil.request.ImageRequest
import coil.request.SuccessResult
import com.hongguo.watch.data.CoverUrls
import java.io.ByteArrayOutputStream

/** Use the same CDN client as the book store. */
internal suspend fun Context.novelCoverBitmap(raw: String): Bitmap? {
    val url = CoverUrls.candidates(raw).firstOrNull() ?: return null
    val request = ImageRequest.Builder(this)
        .data(url)
        .size(144, 192)
        .allowHardware(false)
        .build()
    val result = imageLoader.execute(request) as? SuccessResult ?: return null
    return (result.drawable as? BitmapDrawable)?.bitmap
}

/** Store just a watch-sized thumbnail, independent of Coil's evictable cache. */
internal suspend fun Context.novelCoverImage(raw: String): ByteArray? {
    val bitmap = novelCoverBitmap(raw) ?: return null
    val output = ByteArrayOutputStream()
    if (!bitmap.compress(Bitmap.CompressFormat.JPEG, 85, output)) return null
    return output.toByteArray()
}
