// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.data.cache

/**
 * 离线缓存清晰度文案：禁止落盘/展示静默越级留下的「（兼容）」后缀。
 * 选流与播放同规——用户上限硬顶；抬档只能知情确认后写入设置。
 */
object CacheQualityLabel {
    private val COMPAT_SUFFIX = Regex("[（(]\\s*兼容\\s*[）)]")

    /** 展示与落盘共用：剥掉历史「1080p（兼容）」误导后缀。 */
    fun sanitize(raw: String): String =
        COMPAT_SUFFIX.replace(raw.trim(), "").trim()

    /** 从标签中解析清晰度数；无法解析则 0。 */
    fun heightOrZero(raw: String): Int =
        Regex("(\\d{3,4})").find(sanitize(raw))?.value?.toIntOrNull() ?: 0

    /** 该缓存档是否高于用户清晰度上限（用于诊断/拒收静默越级包）。 */
    fun exceedsCap(raw: String, maxHeight: Int): Boolean {
        val h = heightOrZero(raw)
        return h > 0 && maxHeight > 0 && h > maxHeight
    }
}
