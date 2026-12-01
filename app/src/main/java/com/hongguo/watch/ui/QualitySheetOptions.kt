// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.ui

import com.hongguo.watch.data.SettingsStore

/**
 * 播放器画质面板：只展示当前阶梯实际存在的档；没有的选项暂时隐藏。
 * 阶梯未就绪时回退为全部 [SettingsStore.QUALITY_OPTIONS]。
 */
object QualitySheetOptions {
    /**
     * @param ladderQualities 当前可播线路 KEEP 档的清晰度（如 360/480/720/1080）
     * @return 面板应显示的选项（子集，升序）
     */
    fun visibleOptions(ladderQualities: Collection<Int>): List<Int> {
        val known = ladderQualities.asSequence().filter { it > 0 }.toSet()
        if (known.isEmpty()) return SettingsStore.QUALITY_OPTIONS
        val exact = SettingsStore.QUALITY_OPTIONS.filter { it in known }
        if (exact.isNotEmpty()) return exact
        // 仅有 360/540 等非面板档：归到最近可选上限，避免面板全空
        return known.map { SettingsStore.normalizeQuality(it) }.toSortedSet().toList()
    }
}
