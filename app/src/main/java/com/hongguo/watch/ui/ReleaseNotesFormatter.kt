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
    private val inlineMark = Regex("""\*\*([^*\n]+)\*\*|`([^`\n]+)`""")
    private val headingMark = Regex("""^(#{1,6})(?=[\s　]|$|[一-龥]|\*\*)(.*)$""")
    private val headingEnd = Regex("""(?:^|[\s　]+)#+$""")
    private val markersOnly = Regex("""[#*\s　]+""")

    data class Colors(
        val heading: Int,
        val body: Int,
        val muted: Int,
    )

    private sealed class Block {
        data class Heading(val text: String, val scale: Float) : Block()
        data class Bullet(val text: String) : Block()
        data class Body(val text: String, val muted: Boolean) : Block()
        data object Blank : Block()
    }

    fun format(raw: String, colors: Colors): CharSequence {
        val blocks = parseBlocks(raw)
        if (blocks.isEmpty()) return ""

        val out = SpannableStringBuilder()
        for (block in blocks) {
            when (block) {
                is Block.Blank -> appendBlank(out)
                is Block.Heading -> appendHeading(out, block.text, colors.heading, block.scale)
                is Block.Bullet -> appendBullet(out, block.text, colors.body)
                is Block.Body -> appendBody(
                    out,
                    block.text,
                    if (block.muted) colors.muted else colors.body,
                )
            }
        }
        return out.trimEnd()
    }

    /** 纯文本排版（JVM 单测用）：标题/列表/段落结构与 [format] 一致。 */
    internal fun formatPlain(raw: String): String {
        val blocks = parseBlocks(raw)
        if (blocks.isEmpty()) return ""
        val out = StringBuilder()
        for (block in blocks) {
            when (block) {
                is Block.Blank -> appendBlank(out)
                is Block.Heading -> {
                    appendBlockBreak(out)
                    out.append(plainInline(block.text))
                }
                is Block.Bullet -> {
                    appendBlockBreak(out)
                    out.append("· ").append(plainInline(block.text))
                }
                is Block.Body -> {
                    appendBlockBreak(out)
                    out.append(plainInline(block.text))
                }
            }
        }
        return out.toString().trimEnd()
    }

    private fun parseBlocks(raw: String): List<Block> {
        val source = prepare(raw)
        if (source.isBlank()) return emptyList()

        val blocks = ArrayList<Block>()
        var previousBlank = true
        for (rawLine in source.lineSequence()) {
            val trimmed = rawLine.trimEnd().trim()
            if (trimmed.isEmpty()) {
                if (!previousBlank && blocks.isNotEmpty()) {
                    blocks.add(Block.Blank)
                    previousBlank = true
                }
                continue
            }
            if (trimmed.startsWith("<!--")) continue
            previousBlank = false

            when {
                trimmed.startsWith("### ") ->
                    blocks.add(Block.Heading(trimmed.removePrefix("### ").trim(), 1.05f))
                trimmed.startsWith("## ") ->
                    blocks.add(Block.Heading(trimmed.removePrefix("## ").trim(), 1.12f))
                trimmed.startsWith("# ") ->
                    blocks.add(Block.Heading(trimmed.removePrefix("# ").trim(), 1.18f))
                isBullet(trimmed) -> blocks.add(Block.Bullet(bulletText(trimmed)))
                else -> blocks.add(Block.Body(trimmed, isMutedLine(trimmed)))
            }
        }
        while (blocks.isNotEmpty() && blocks.last() is Block.Blank) {
            blocks.removeAt(blocks.lastIndex)
        }
        return blocks
    }

    /** 版本列表和说明页使用纯文本标题，保留 #153 等正常编号。 */
    internal fun title(raw: String): String {
        val line = raw.trim()
        val name = headingMark.matchEntire(line)?.groupValues?.get(2)
            ?.trim()?.replace(headingEnd, "") ?: line
        return plainInline(name).trim().takeUnless(markersOnly::matches).orEmpty()
    }

    private fun normalizeLine(raw: String): String? {
        val line = raw.trim()
        if (line.isEmpty()) return ""
        val heading = headingMark.matchEntire(line)
        if (heading != null) {
            val name = title(line)
            if (name.isEmpty()) return null
            return heading.groupValues[1].take(3) + " " + name
        }
        val content = if (isBullet(line)) bulletText(line) else line
        return line.takeUnless { markersOnly.matches(content) }
    }

    /** 先归一化标题，再提取更新段，避免空标题、安装包和链接进入更新弹窗。 */
    internal fun prepare(raw: String): String {
        val normalized = raw.removePrefix("\uFEFF").replace("\r\n", "\n").replace('\r', '\n').trim()
        if (normalized.isEmpty()) return ""
        val withoutComments = normalized
            .replace(Regex("<!--[\\s\\S]*?-->"), "")
            .lineSequence().mapNotNull(::normalizeLine).joinToString("\n")
            .trim()
        val section = extractSection(withoutComments, "更新内容")
            ?: extractSection(withoutComments, "更新")
        if (section != null && section.isBlank()) return ""
        val focused = section?.let { "## 更新内容\n$it" } ?: withoutComments
        return focused.take(MAX_CHARS)
    }

    private fun extractSection(body: String, title: String): String? {
        val header = Regex("^##\\s*${Regex.escape(title)}\\s*$", RegexOption.MULTILINE)
        val match = header.find(body) ?: return null
        val start = match.range.last + 1
        val rest = body.substring(start)
        val next = Regex("^##\\s+\\S+", RegexOption.MULTILINE).find(rest)
        return (if (next != null) rest.substring(0, next.range.first) else rest).trim()
    }

    private fun isBullet(line: String): Boolean {
        if (line.startsWith("- ") || line.startsWith("* ") || line.startsWith("• ")) return true
        return line.length > 2 && line[0].isDigit() && line[1] == '.' && line[2].isWhitespace()
    }

    private fun bulletText(line: String): String = when {
        line.startsWith("- ") || line.startsWith("* ") || line.startsWith("• ") -> line.drop(2).trim()
        else -> line.dropWhile { it.isDigit() || it == '.' }.trim()
    }

    private fun isMutedLine(line: String): Boolean {
        val lower = line.lowercase()
        return lower.endsWith(".apk") ||
            line.contains("versionCode") ||
            line.contains("Android 7.0+") ||
            line.contains("覆盖安装")
    }

    private fun appendBlank(out: SpannableStringBuilder) {
        if (out.isNotEmpty() && out.last() != '\n') out.append('\n')
        out.append('\n')
    }

    private fun appendBlank(out: StringBuilder) {
        if (out.isNotEmpty() && out.last() != '\n') out.append('\n')
        out.append('\n')
    }

    private fun appendBlockBreak(out: SpannableStringBuilder) {
        if (out.isNotEmpty() && out.last() != '\n') out.append('\n')
    }

    private fun appendBlockBreak(out: StringBuilder) {
        if (out.isNotEmpty() && out.last() != '\n') out.append('\n')
    }

    private fun plainInline(text: String) =
        inlineMark.replace(text) { it.groupValues[1].ifEmpty { it.groupValues[2] } }

    private fun appendInline(out: SpannableStringBuilder, text: String) {
        var cursor = 0
        for (match in inlineMark.findAll(text)) {
            out.append(text, cursor, match.range.first)
            val start = out.length
            val bold = match.groupValues[1]
            out.append(bold.ifEmpty { match.groupValues[2] })
            if (bold.isNotEmpty()) {
                out.setSpan(StyleSpan(Typeface.BOLD), start, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            cursor = match.range.last + 1
        }
        out.append(text, cursor, text.length)
    }

    private fun appendHeading(
        out: SpannableStringBuilder,
        text: String,
        color: Int,
        scale: Float,
    ) {
        if (text.isEmpty()) return
        appendBlockBreak(out)
        val start = out.length
        appendInline(out, text)
        out.setSpan(StyleSpan(Typeface.BOLD), start, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        out.setSpan(RelativeSizeSpan(scale), start, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        out.setSpan(ForegroundColorSpan(color), start, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    }

    private fun appendBullet(out: SpannableStringBuilder, text: String, color: Int) {
        appendBlockBreak(out)
        val start = out.length
        out.append("· ")
        appendInline(out, text)
        out.setSpan(
            LeadingMarginSpan.Standard(0, 0),
            start,
            out.length,
            Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
        )
        out.setSpan(ForegroundColorSpan(color), start, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    }

    private fun appendBody(out: SpannableStringBuilder, text: String, color: Int) {
        appendBlockBreak(out)
        val start = out.length
        appendInline(out, text)
        out.setSpan(ForegroundColorSpan(color), start, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    }

    private fun SpannableStringBuilder.trimEnd(): CharSequence {
        while (isNotEmpty() && this[length - 1].isWhitespace()) {
            delete(length - 1, length)
        }
        return this
    }
}
