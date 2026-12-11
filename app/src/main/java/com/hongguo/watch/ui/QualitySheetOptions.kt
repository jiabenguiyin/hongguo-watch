// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.ui

import com.hongguo.watch.data.SettingsStore

/**
 * 播放器画质面板：对齐官方「按 definition 有档才展示」。
 * [offeredQualities] 来自上游 video_list（含本机暂不可播的 bytevc2 档）；
 * 无档才隐藏。阶梯未就绪时回退全部 [SettingsStore.QUALITY_OPTIONS]。
 */
object QualitySheetOptions {
    /**
     * @param offeredQualities 上游声明过的清晰度（KEEP+DROP）
     * @param playableQualities 当前线路已可播 KEEP（可选；仅作 offered 为空时的回退）
     */
    fun visibleOptions(
        offeredQualities: Collection<Int>,
        playableQualities: Collection<Int> = emptyList(),
    ): List<Int> {
        val known = offeredQualities.asSequence()
            .filter { it > 0 }
            .map { SettingsStore.canonicalDecodedQuality(it) }
            .toSet()
            .ifEmpty {
                playableQualities.asSequence()
                    .filter { it > 0 }
                    .map { SettingsStore.canonicalDecodedQuality(it) }
                    .toSet()
            }
        if (known.isEmpty()) return SettingsStore.QUALITY_OPTIONS
        val exact = SettingsStore.QUALITY_OPTIONS.filter { it in known }
        if (exact.isNotEmpty()) return exact
        // 仅有非面板档（如 240p）：归到最近可选上限，避免面板全空
        return known.map { SettingsStore.normalizeQuality(it) }.toSortedSet().toList()
    }
}
