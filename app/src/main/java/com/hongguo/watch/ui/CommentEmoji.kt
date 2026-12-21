package com.hongguo.watch.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.drawable.BitmapDrawable
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ImageSpan
import android.util.LruCache
import android.widget.TextView
import com.hongguo.watch.upstream.DanmakuEmoji
import org.json.JSONObject
import kotlin.math.roundToInt

/**
 * 评论/剧评/弹幕正文表情：把 `[笑哭]` 一类短码渲成官方红果贴图（[assets/comment_emoji]）。
 *
 * 图源与短码表从官方 APK `com.phoenix.read` 提取（`emoji_config.json` +
 * `emoji_dr_{id}` 本地 drawable / Gecko `emoji` channel），不以抖音/Fluent 等第三方包为准。
 *
 * 部分上游正文已是 Unicode（历史弹幕扩展或客户端已替换），对官方短码名对应的字形
 * 再反查贴图，避免仍显示系统 emoji。弹幕 Overlay 无 ImageSpan，改走 [canvasRuns] /
 * [measureCanvasWidth] / [drawCanvas]，贴图边长同样跟 Paint.textSize 走。
 *
 * ImageSpan 边长必须跟周围 [TextView.getTextSize] 走（含显示字号/无障碍缩放），
 * 勿钉死固定 dp——高密度表盘上固定上限会把表情压成半个字高。
 */
object CommentEmoji {
    private const val ASSET_DIR = "comment_emoji"
    private const val MAP_FILE = "$ASSET_DIR/map.json"
    /** 贴图略大于字号，避免 webp 相对 CJK 显小。 */
    private const val SIZE_FACTOR = 1.15f

    @Volatile
    private var nameToFile: Map<String, String>? = null

    @Volatile
    private var glyphToFile: Map<String, String>? = null
    // lazy：纯字号推导可在 JVM 单测里调用，避免类加载即触碰 android.util.LruCache
    private val bitmaps by lazy { LruCache<String, Bitmap>(64) }

    /** 规划结果：文字段或贴图文件名（缺图时由调用方剥掉）。 */
    sealed class PlannedRun {
        data class Text(val value: String) : PlannedRun()

        data class Sticker(val file: String) : PlannedRun()
    }

    /** Canvas 可绘段：文字或已解码贴图。 */
    sealed class CanvasRun {
        data class Text(val value: String) : CanvasRun()

        data class Sticker(val bitmap: Bitmap, val sizePx: Int) : CanvasRun()
    }

    /** 由正文 [TextView] 当前字号推导贴图边长（px）。 */
    fun sizePx(textSizePx: Float): Int =
        (textSizePx * SIZE_FACTOR).roundToInt().coerceAtLeast(1)

    /** 便捷入口：贴图边长跟 [textView] 字号对齐。 */
    fun spannable(
        textView: TextView,
        text: String,
    ): CharSequence = spannable(textView.context, text, sizePx(textView.textSize))

    fun spannable(
        context: Context,
        text: String,
        sizePx: Int,
    ): CharSequence {
        if (text.isEmpty()) return text
        val spanSize = sizePx.coerceAtLeast(1)
        val map = map(context)
        if (map.isEmpty()) return text
        val glyphs = glyphMap(context)
        val hasTag =
            text.indexOf('[') >= 0 || text.indexOf('【') >= 0 || text.indexOf('［') >= 0
        if (!hasTag && glyphs.isEmpty()) return text
        if (!hasTag && glyphs.keys.none { text.contains(it) }) return text

        val out = SpannableStringBuilder(text)
        if (hasTag) {
            for (match in TAG.findAll(text).toList().asReversed()) {
                val name = match.groupValues.drop(1).firstOrNull { it.isNotEmpty() } ?: continue
                val file = map[name] ?: map[name.lowercase()] ?: map[name.uppercase()] ?: continue
                applySpan(context, out, match.range.first, match.range.last + 1, file, spanSize)
            }
        }
        // 长字形优先，避免 ❤️ 被拆成 ❤
        for (glyph in glyphs.keys.sortedByDescending { it.length }) {
            val file = glyphs[glyph] ?: continue
            var from = 0
            while (true) {
                val idx = out.indexOf(glyph, from)
                if (idx < 0) break
                val end = idx + glyph.length
                // 已是 ImageSpan 覆盖则跳过
                if (!splitsEmoji(out, idx, end) && out.getSpans(idx, end, ImageSpan::class.java).isEmpty()) {
                    applySpan(context, out, idx, end, file, spanSize)
                }
                from = end
            }
        }
        return out
    }

    fun mappedCount(context: Context): Int = map(context).size

    /**
     * 弹幕 Canvas：按官方表拆段。有贴图 → 文件名；无贴图的已知短码 → Unicode；
     * 未知表情占位剥掉；数字括号保留。已是 Unicode 的官方字形再反查贴图。
     */
    fun planRuns(
        text: String,
        nameToFile: Map<String, String>,
        glyphToFile: Map<String, String>,
    ): List<PlannedRun> {
        if (text.isEmpty()) return emptyList()
        val afterTags = planTagRuns(text, nameToFile)
        if (glyphToFile.isEmpty()) return afterTags
        return afterTags.flatMap { run ->
            when (run) {
                is PlannedRun.Sticker -> listOf(run)
                is PlannedRun.Text -> splitTextByGlyphs(run.value, glyphToFile)
            }
        }
    }

    /** 加载贴图并生成 Canvas 段；缺资源的贴纸段直接剥掉。 */
    fun canvasRuns(
        context: Context,
        text: String,
        textSizePx: Float,
    ): List<CanvasRun> {
        if (text.isEmpty()) return emptyList()
        val spanSize = sizePx(textSizePx)
        val planned = planRuns(text, map(context), glyphMap(context))
        if (planned.isEmpty()) return emptyList()
        val out = ArrayList<CanvasRun>(planned.size)
        val textBuf = StringBuilder()
        fun flushText() {
            if (textBuf.isNotEmpty()) {
                out += CanvasRun.Text(textBuf.toString())
                textBuf.clear()
            }
        }
        for (run in planned) {
            when (run) {
                is PlannedRun.Text -> textBuf.append(run.value)
                is PlannedRun.Sticker -> {
                    val bmp = bitmap(context, run.file)
                    if (bmp != null) {
                        flushText()
                        out += CanvasRun.Sticker(bmp, spanSize)
                    }
                    // 缺图：剥掉占位，不回落成 [xx]
                }
            }
        }
        flushText()
        return out
    }

    fun measureCanvasWidth(
        paint: Paint,
        runs: List<CanvasRun>,
    ): Float {
        var width = 0f
        for (run in runs) {
            width +=
                when (run) {
                    is CanvasRun.Text -> paint.measureText(run.value)
                    is CanvasRun.Sticker -> run.sizePx.toFloat()
                }
        }
        return width
    }

    /**
     * 按基线绘制：文字走描边+填充；贴图底对齐 font descent（近似 ImageSpan.ALIGN_BOTTOM），
     * 透明度跟 [textPaint] alpha。
     */
    fun drawCanvas(
        canvas: Canvas,
        x: Float,
        baselineY: Float,
        textPaint: Paint,
        strokePaint: Paint?,
        runs: List<CanvasRun>,
        bitmapPaint: Paint,
        scratchRect: RectF? = null,
    ) {
        if (runs.isEmpty()) return
        var cursor = x
        // Most comments have one text run. A final run needs neither a cursor
        // advance nor font metrics, and the draw loop must not allocate per line.
        for (index in runs.indices) {
            when (val run = runs[index]) {
                is CanvasRun.Text -> {
                    if (run.value.isNotEmpty()) {
                        strokePaint?.let { canvas.drawText(run.value, cursor, baselineY, it) }
                        canvas.drawText(run.value, cursor, baselineY, textPaint)
                        if (index < runs.lastIndex) cursor += textPaint.measureText(run.value)
                    }
                }
                is CanvasRun.Sticker -> {
                    if (bitmapPaint.alpha != textPaint.alpha) bitmapPaint.alpha = textPaint.alpha
                    val rect = scratchRect ?: RectF()
                    val size = run.sizePx.toFloat()
                    val bottom = baselineY + textPaint.descent()
                    val top = bottom - size
                    rect.set(cursor, top, cursor + size, bottom)
                    canvas.drawBitmap(
                        run.bitmap,
                        null,
                        rect,
                        bitmapPaint,
                    )
                    cursor += size
                }
            }
        }
    }

    private fun planTagRuns(
        text: String,
        nameToFile: Map<String, String>,
    ): List<PlannedRun> {
        if (text.indexOf('[') < 0 && text.indexOf('【') < 0 && text.indexOf('［') < 0) {
            return listOf(PlannedRun.Text(text))
        }
        val out = ArrayList<PlannedRun>()
        var last = 0
        for (match in TAG.findAll(text)) {
            if (match.range.first > last) {
                out += PlannedRun.Text(text.substring(last, match.range.first))
            }
            val name = match.groupValues.drop(1).firstOrNull { it.isNotEmpty() }.orEmpty()
            val file =
                nameToFile[name]
                    ?: nameToFile[name.lowercase()]
                    ?: nameToFile[name.uppercase()]
            when {
                file != null -> out += PlannedRun.Sticker(file)
                DanmakuEmoji.keepBracketLiteral(name) -> out += PlannedRun.Text(match.value)
                else -> {
                    val glyph = DanmakuEmoji.glyph(name)
                    if (glyph != null) out += PlannedRun.Text(glyph)
                    // 未知表情名：剥掉占位
                }
            }
            last = match.range.last + 1
        }
        if (last < text.length) {
            out += PlannedRun.Text(text.substring(last))
        }
        return mergeAdjacentText(out)
    }

    /** 只替换完整字形。系统需把肤色修饰符和 ZWJ 两侧字符作为一个表情渲染。 */
    private fun splitsEmoji(text: CharSequence, start: Int, end: Int): Boolean {
        if (start > 0 && text[start - 1] == '\u200D') return true
        if (end >= text.length) return false
        val next = Character.codePointAt(text, end)
        return next in 0x1F3FB..0x1F3FF || next == 0x200D || next == 0xFE0F
    }

    private fun splitTextByGlyphs(
        text: String,
        glyphToFile: Map<String, String>,
    ): List<PlannedRun> {
        if (text.isEmpty()) return emptyList()
        if (glyphToFile.isEmpty() || glyphToFile.keys.none { text.contains(it) }) {
            return listOf(PlannedRun.Text(text))
        }
        data class Hit(val start: Int, val end: Int, val file: String)

        val hits = ArrayList<Hit>()
        for (glyph in glyphToFile.keys.sortedByDescending { it.length }) {
            val file = glyphToFile[glyph] ?: continue
            var from = 0
            while (true) {
                val idx = text.indexOf(glyph, from)
                if (idx < 0) break
                val end = idx + glyph.length
                val overlaps = hits.any { idx < it.end && end > it.start }
                if (!overlaps && !splitsEmoji(text, idx, end)) hits += Hit(idx, end, file)
                from = end
            }
        }
        if (hits.isEmpty()) return listOf(PlannedRun.Text(text))
        hits.sortBy { it.start }
        val out = ArrayList<PlannedRun>()
        var last = 0
        for (hit in hits) {
            if (hit.start > last) out += PlannedRun.Text(text.substring(last, hit.start))
            out += PlannedRun.Sticker(hit.file)
            last = hit.end
        }
        if (last < text.length) out += PlannedRun.Text(text.substring(last))
        return out
    }

    private fun mergeAdjacentText(runs: List<PlannedRun>): List<PlannedRun> {
        if (runs.size <= 1) return runs
        val out = ArrayList<PlannedRun>(runs.size)
        val buf = StringBuilder()
        fun flush() {
            if (buf.isNotEmpty()) {
                out += PlannedRun.Text(buf.toString())
                buf.clear()
            }
        }
        for (run in runs) {
            when (run) {
                is PlannedRun.Text -> buf.append(run.value)
                is PlannedRun.Sticker -> {
                    flush()
                    out += run
                }
            }
        }
        flush()
        return out
    }

    private fun applySpan(
        context: Context,
        out: SpannableStringBuilder,
        start: Int,
        end: Int,
        file: String,
        sizePx: Int,
    ) {
        val bmp = bitmap(context, file) ?: return
        val drawable =
            BitmapDrawable(context.resources, bmp).apply {
                setBounds(0, 0, sizePx, sizePx)
            }
        out.setSpan(
            ImageSpan(drawable, ImageSpan.ALIGN_BOTTOM),
            start,
            end,
            Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
        )
    }

    private fun map(context: Context): Map<String, String> {
        nameToFile?.let { return it }
        synchronized(this) {
            nameToFile?.let { return it }
            val loaded =
                runCatching {
                    context.assets.open(MAP_FILE).bufferedReader().use { reader ->
                        val root = JSONObject(reader.readText())
                        buildMap {
                            for (key in root.keys()) {
                                put(key, root.getString(key))
                            }
                        }
                    }
                }.getOrDefault(emptyMap())
            nameToFile = loaded
            return loaded
        }
    }

    private fun glyphMap(context: Context): Map<String, String> {
        glyphToFile?.let { return it }
        synchronized(this) {
            glyphToFile?.let { return it }
            val names = map(context)
            val reverse =
                buildMap {
                    for ((name, file) in names) {
                        val glyph = DanmakuEmoji.glyph(name) ?: continue
                        // 同一 Unicode 可能对应多个短码；先到先得即可
                        putIfAbsent(glyph, file)
                    }
                }
            glyphToFile = reverse
            return reverse
        }
    }

    private fun bitmap(
        context: Context,
        file: String,
    ): Bitmap? {
        bitmaps.get(file)?.let { return it }
        val decoded =
            runCatching {
                context.assets.open("$ASSET_DIR/$file").use { BitmapFactory.decodeStream(it) }
            }.getOrNull() ?: return null
        bitmaps.put(file, decoded)
        return decoded
    }

    private val TAG =
        Regex(
            """\[([^\[\]【】［］\r\n]{1,16})\]|【([^\[\]【】［］\r\n]{1,16})】|［([^\[\]【】［］\r\n]{1,16})］""",
        )
}
