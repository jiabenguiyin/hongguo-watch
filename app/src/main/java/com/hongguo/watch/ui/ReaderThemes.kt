// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.ui

/**
 * 电子书三套阅读主题（夜黑 / 暖墨 / 米白）。
 *
 * 针对手表 OLED 小屏与日夜场景统一校色：
 * - 正文保持高对比度（>12:1）且避免夜间纯白在黑底上的光晕（Halation）
 * - 页眉/时间/返回图标压低一档（~5:1）不抢正文注意力
 * - 加载遮罩与退出按钮跟随主题底色，避免米白/暖墨切换章节时突然闪黑块
 */
internal data class ReaderTheme(
    val index: Int,
    val name: String,
    val summary: String,
    val background: Int,
    val bodyText: Int,
    val metaText: Int,
    val accentText: Int,
    val statusOverlay: Int,
    val statusText: Int,
    val statusButtonBg: Int,
    val statusButtonStroke: Int,
    val swatchStroke: Int,
    val lightBars: Boolean,
)

internal object ReaderThemes {
    val NIGHT = ReaderTheme(
        index = 0,
        name = "夜黑",
        summary = "纯黑省电 · 暗光柔白防眩",
        background = 0xFF000000.toInt(),
        bodyText = 0xFFD6D8E0.toInt(),
        metaText = 0xFF848794.toInt(),
        accentText = 0xFFEE748A.toInt(),
        statusOverlay = 0xE6000000.toInt(),
        statusText = 0xFFB8BAC6.toInt(),
        statusButtonBg = 0xFF1E1E24.toInt(),
        statusButtonStroke = 0xFF3A3B46.toInt(),
        swatchStroke = 0xFF434552.toInt(),
        lightBars = false,
    )

    val WARM_INK = ReaderTheme(
        index = 1,
        name = "暖墨",
        summary = "深暖低蓝光 · 久读护眼",
        background = 0xFF14110D.toInt(),
        bodyText = 0xFFDFCEB4.toInt(),
        metaText = 0xFF998973.toInt(),
        accentText = 0xFFE5A567.toInt(),
        statusOverlay = 0xE614110D.toInt(),
        statusText = 0xFFC7B59C.toInt(),
        statusButtonBg = 0xFF262019.toInt(),
        statusButtonStroke = 0xFF4A3F32.toInt(),
        swatchStroke = 0xFF5A4C3C.toInt(),
        lightBars = false,
    )

    val CREAM_PAPER = ReaderTheme(
        index = 2,
        name = "米白",
        summary = "柔和纸感 · 日间清晰锐利",
        background = 0xFFECE3D0.toInt(),
        bodyText = 0xFF292018.toInt(),
        metaText = 0xFF6B5D4F.toInt(),
        accentText = 0xFFA63343.toInt(),
        statusOverlay = 0xEAECE3D0.toInt(),
        statusText = 0xFF55473A.toInt(),
        statusButtonBg = 0xFFDDD1BA.toInt(),
        statusButtonStroke = 0xFFB8A990.toInt(),
        swatchStroke = 0xFFBBA98D.toInt(),
        lightBars = true,
    )

    val ALL: List<ReaderTheme> = listOf(NIGHT, WARM_INK, CREAM_PAPER)

    fun of(index: Int): ReaderTheme = ALL[index.coerceIn(0, ALL.lastIndex)]
}
