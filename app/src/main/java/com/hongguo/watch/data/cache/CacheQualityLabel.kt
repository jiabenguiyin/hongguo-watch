// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.data.cache

/**
 * 离线/播放清晰度文案：
 * - 剥掉历史静默越级「（兼容）」误导后缀
 * - 本集知情越级标注：「（硬扛）」= fragile/手表软解；「（临时）」= 手机/车机等高端
 */
object CacheQualityLabel {
    /** 本集知情越级括号备注（与静默「兼容」区分）。 */
    enum class EpisodeNote(val label: String) {
        /** fragile / 手表：软解硬扛 */
        HARD_CARRY("硬扛"),
        /** 非 fragile 高端：无指定上限时本集临时越级 */
        TEMPORARY("临时"),
        ;

        companion object {
            /** fragile 或手表形态 → 硬扛；手机/车机等高端 → 临时。 */
            fun forDevice(fragileSoc: Boolean, watchLike: Boolean): EpisodeNote =
                if (fragileSoc || watchLike) HARD_CARRY else TEMPORARY
        }
    }

    private val COMPAT_SUFFIX = Regex("[（(]\\s*兼容\\s*[）)]")
    private val EPISODE_NOTE_SUFFIX = Regex(
        "[（(]\\s*(${EpisodeNote.entries.joinToString("|") { Regex.escape(it.label) }})\\s*[）)]",
    )

    /** 展示与落盘：去掉「兼容」，保留「硬扛」/「临时」。 */
    fun sanitize(raw: String): String =
        COMPAT_SUFFIX.replace(raw.trim(), "").trim()

    /** `${height}p` 或 `${height}p（硬扛|临时）`。 */
    fun formatHeight(height: Int, note: EpisodeNote? = null): String {
        val h = height.coerceIn(240, 1080)
        return if (note != null) "${h}p（${note.label}）" else "${h}p"
    }

    @Deprecated("Use formatHeight(height, note)", ReplaceWith("formatHeight(height, if (hardCarry) EpisodeNote.HARD_CARRY else null)"))
    fun formatHeight(height: Int, hardCarry: Boolean): String =
        formatHeight(height, if (hardCarry) EpisodeNote.HARD_CARRY else null)

    /** 加上本集知情备注；会先剥「兼容」与旧备注再贴 [note]。 */
    fun withEpisodeNote(raw: String, note: EpisodeNote): String {
        val cleaned = sanitize(raw)
        if (cleaned.isEmpty()) return cleaned
        val bare = EPISODE_NOTE_SUFFIX.replace(cleaned, "").trim()
        val h = heightOrZero(bare.ifBlank { cleaned })
        return if (h > 0) formatHeight(h, note) else "${bare.ifBlank { cleaned }}（${note.label}）"
    }

    @Deprecated("Use withEpisodeNote(raw, EpisodeNote.HARD_CARRY)")
    fun withHardCarry(raw: String): String = withEpisodeNote(raw, EpisodeNote.HARD_CARRY)

    fun isHardCarry(raw: String): Boolean =
        episodeNoteOf(raw) == EpisodeNote.HARD_CARRY

    fun isTemporary(raw: String): Boolean =
        episodeNoteOf(raw) == EpisodeNote.TEMPORARY

    fun episodeNoteOf(raw: String): EpisodeNote? {
        val m = EPISODE_NOTE_SUFFIX.find(sanitize(raw)) ?: return null
        val label = m.groupValues.getOrNull(1) ?: return null
        return EpisodeNote.entries.firstOrNull { it.label == label }
    }

    /** 从标签中解析清晰度数；无法解析则 0。 */
    fun heightOrZero(raw: String): Int =
        Regex("(\\d{3,4})").find(sanitize(raw))?.value?.toIntOrNull() ?: 0

    /** 该缓存档是否高于用户清晰度上限（用于诊断/拒收静默越级包）。 */
    fun exceedsCap(raw: String, maxHeight: Int): Boolean {
        val h = heightOrZero(raw)
        return h > 0 && maxHeight > 0 && h > maxHeight
    }
}
