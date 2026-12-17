// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.ui

import androidx.annotation.StringRes
import com.hongguo.watch.R
import com.hongguo.watch.player.VideoResizeMode

@get:StringRes
internal val VideoResizeMode.labelRes: Int
    get() = when (this) {
        VideoResizeMode.FIT -> R.string.aspect_fit
        VideoResizeMode.FILL -> R.string.aspect_fill
        VideoResizeMode.STRETCH -> R.string.aspect_stretch
    }

@get:StringRes
internal val VideoResizeMode.hintRes: Int
    get() = when (this) {
        VideoResizeMode.FIT -> R.string.aspect_hint_fit
        VideoResizeMode.FILL -> R.string.aspect_hint_fill
        VideoResizeMode.STRETCH -> R.string.aspect_hint_stretch
    }
