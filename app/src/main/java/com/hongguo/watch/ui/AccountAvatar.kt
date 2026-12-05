package com.hongguo.watch.ui

import android.widget.ImageView
import coil.load
import coil.transform.CircleCropTransformation
import com.hongguo.watch.R

/** 登录态用账号头像替换品牌占位；失败或未登录回落 [R.drawable.ic_brand_mark]。 */
internal fun ImageView.bindAccountAvatar(avatarUrl: String?) {
    val url = avatarUrl?.trim().orEmpty()
    if (url.isEmpty()) {
        setImageResource(R.drawable.ic_brand_mark)
        return
    }
    load(url) {
        placeholder(R.drawable.ic_brand_mark)
        error(R.drawable.ic_brand_mark)
        transformations(CircleCropTransformation())
    }
}
