// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.data.cache

/**
 * 离线/播放清晰度文案：
 * - 剥掉历史静默越级「（兼容）」误导后缀
 * - 知情本集硬扛保留/标注「（硬扛）」
 */
object CacheQualityLabel {
    const val HARD_CARRY_NOTE = "硬扛"

    private val COMPAT_SUFFIX = Regex("[（(]\\s*兼容\\s*[）)]")
    private val HARD_CARRY_SUFFIX = Regex("[（(]\\s*${HARD_CARRY_NOTE}\\s*[）)]")

    /** 展示与落盘：去掉「兼容」，保留「硬扛」。 */
    fun sanitize(raw: String): String =
        COMPAT_SUFFIX.replace(raw.trim(), "").trim()

    /** `${height}p` 或 `${height}p（硬扛）`。 */
    fun formatHeight(height: Int, hardCarry: Boolean = false): String {
        val h = height.coerceIn(240, 1080)
        return if (hardCarry) "${h}p（$HARD_CARRY_NOTE）" else "${h}p"
    }

    /** 在已有标签上加「（硬扛）」；已有则保持；会先剥「兼容」。 */
    fun withHardCarry(raw: String): String {
        val cleaned = sanitize(raw)
        if (cleaned.isEmpty()) return cleaned
        if (HARD_CARRY_SUFFIX.containsMatchIn(cleaned)) return cleaned
        val h = heightOrZero(cleaned)
        return if (h > 0) formatHeight(h, hardCarry = true) else "$cleaned（$HARD_CARRY_NOTE）"
    }

    fun isHardCarry(raw: String): Boolean =
        HARD_CARRY_SUFFIX.containsMatchIn(sanitize(raw))

    /** 从标签中解析清晰度数；无法解析则 0。 */
    fun heightOrZero(raw: String): Int =
        Regex("(\\d{3,4})").find(sanitize(raw))?.value?.toIntOrNull() ?: 0

    /** 该缓存档是否高于用户清晰度上限（用于诊断/拒收静默越级包）。 */
    fun exceedsCap(raw: String, maxHeight: Int): Boolean {
        val h = heightOrZero(raw)
        return h > 0 && maxHeight > 0 && h > maxHeight
    }
}
