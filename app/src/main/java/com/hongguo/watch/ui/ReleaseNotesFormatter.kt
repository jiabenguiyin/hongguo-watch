// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.ui

import android.graphics.Typeface
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.LeadingMarginSpan
import android.text.style.RelativeSizeSpan
import android.text.style.StyleSpan

/**
 * 把 GitHub Release body（中文 v0.5.1 风格：`## 更新内容` / 列表 / 段落）
 * 排成手表暗色对话框可读的 Spanned，而不是 dump 原文。
 */
object ReleaseNotesFormatter {
    private const val MAX_CHARS = 6_000

    data class Colors(
        val heading: Int,
        val body: Int,
        val muted: Int,
    )

    fun format(raw: String, colors: Colors): CharSequence {
        val source = prepare(raw)
        if (source.isBlank()) return ""

        val out = SpannableStringBuilder()
        var previousBlank = true
        for (rawLine in source.lineSequence()) {
            val line = rawLine.trimEnd()
            val trimmed = line.trim()
            if (trimmed.isEmpty()) {
                if (!previousBlank && out.isNotEmpty()) {
                    out.append('\n')
                    previousBlank = true
                }
                continue
            }
            if (trimmed.startsWith("<!--")) continue

            if (!previousBlank && out.isNotEmpty()) out.append('\n')
            previousBlank = false

            when {
                trimmed.startsWith("### ") -> appendHeading(out, trimmed.removePrefix("### ").trim(), colors.heading, 1.05f)
                trimmed.startsWith("## ") -> appendHeading(out, trimmed.removePrefix("## ").trim(), colors.heading, 1.12f)
                trimmed.startsWith("# ") -> appendHeading(out, trimmed.removePrefix("# ").trim(), colors.heading, 1.18f)
                isBullet(trimmed) -> appendBullet(out, bulletText(trimmed), colors.body)
                else -> appendBody(out, trimmed, bodyColor(trimmed, colors))
            }
        }
        return out.trimEnd()
    }

    /** 对话框优先展示「更新内容」；没有该节则整篇排版（仍跳过纯安装包文件名堆）。 */
    internal fun prepare(raw: String): String {
        val normalized = raw.replace("\r\n", "\n").replace('\r', '\n').trim()
        if (normalized.isEmpty()) return ""
        val withoutComments = normalized
            .replace(Regex("<!--[\\s\\S]*?-->"), "")
            .trim()
        val section = extractSection(withoutComments, "更新内容")
            ?: extractSection(withoutComments, "更新")
        val focused = section?.let { "## 更新内容\n$it" } ?: withoutComments
        return focused.take(MAX_CHARS)
    }

    private fun extractSection(body: String, title: String): String? {
        val header = Regex("^##\\s*${Regex.escape(title)}\\s*$", RegexOption.MULTILINE)
        val match = header.find(body) ?: return null
        val start = match.range.last + 1
        val rest = body.substring(start)
        val next = Regex("^##\\s+\\S+", RegexOption.MULTILINE).find(rest)
        val chunk = (if (next != null) rest.substring(0, next.range.first) else rest).trim()
        return chunk.ifBlank { null }
    }

    private fun isBullet(line: String): Boolean {
        if (line.startsWith("- ") || line.startsWith("* ") || line.startsWith("• ")) return true
        return line.length > 2 && line[0].isDigit() && line[1] == '.' && line[2].isWhitespace()
    }

    private fun bulletText(line: String): String = when {
        line.startsWith("- ") || line.startsWith("* ") || line.startsWith("• ") -> line.drop(2).trim()
        else -> line.dropWhile { it.isDigit() || it == '.' }.trim()
    }

    private fun bodyColor(line: String, colors: Colors): Int {
        // 安装包文件名 / 页脚说明用次要色，正文更亮一点
        val lower = line.lowercase()
        return if (
            lower.endsWith(".apk") ||
            line.contains("versionCode") ||
            line.contains("Android 7.0+") ||
            line.contains("覆盖安装")
        ) {
            colors.muted
        } else {
            colors.body
        }
    }

    private fun appendHeading(
        out: SpannableStringBuilder,
        text: String,
        color: Int,
        scale: Float,
    ) {
        if (text.isEmpty()) return
        val start = out.length
        out.append(text)
        out.setSpan(StyleSpan(Typeface.BOLD), start, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        out.setSpan(RelativeSizeSpan(scale), start, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        out.setSpan(ForegroundColorSpan(color), start, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    }

    private fun appendBullet(out: SpannableStringBuilder, text: String, color: Int) {
        val start = out.length
        out.append("· ").append(text)
        out.setSpan(
            LeadingMarginSpan.Standard(0, 0),
            start,
            out.length,
            Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
        )
        out.setSpan(ForegroundColorSpan(color), start, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    }

    private fun appendBody(out: SpannableStringBuilder, text: String, color: Int) {
        val start = out.length
        out.append(text)
        out.setSpan(ForegroundColorSpan(color), start, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    }

    private fun SpannableStringBuilder.trimEnd(): CharSequence {
        while (isNotEmpty() && this[length - 1].isWhitespace()) {
            delete(length - 1, length)
        }
        return this
    }
}
