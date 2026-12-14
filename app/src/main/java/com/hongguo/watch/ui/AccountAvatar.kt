package com.hongguo.watch.ui

import android.widget.ImageView
import coil.dispose
import coil.load
import coil.transform.CircleCropTransformation
import com.hongguo.watch.R

/** 登录态用账号头像替换品牌占位；失败或未登录回落 [R.drawable.ic_brand_mark]。 */
internal fun ImageView.bindAccountAvatar(avatarUrl: String?, fallback: Int = R.drawable.ic_brand_mark) {
    val url = avatarUrl?.trim().orEmpty()
    if (url.isEmpty()) {
        dispose()
        setImageResource(fallback)
        return
    }
    load(url) {
        placeholder(fallback)
        error(fallback)
        transformations(CircleCropTransformation())
    }
}
