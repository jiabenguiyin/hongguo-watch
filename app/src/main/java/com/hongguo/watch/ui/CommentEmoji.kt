package com.hongguo.watch.ui

import android.content.Context
import android.graphics.BitmapFactory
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
 * 评论/剧评正文表情：把 `[笑哭]` 一类短码渲成官方红果贴图（[assets/comment_emoji]）。
 *
 * 图源与短码表从官方 APK `com.phoenix.read` 提取（`emoji_config.json` +
 * `emoji_dr_{id}` 本地 drawable / Gecko `emoji` channel），不以抖音/Fluent 等第三方包为准。
 *
 * 部分上游正文已是 Unicode（历史弹幕扩展或客户端已替换），对官方短码名对应的字形
 * 再反查贴图，避免评论区仍显示系统 emoji。弹幕 Canvas 仍走 [DanmakuEmoji] Unicode
 *（与 Paint.textSize 同步，无 ImageSpan）。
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
    private val bitmaps by lazy { LruCache<String, android.graphics.Bitmap>(64) }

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
                if (out.getSpans(idx, end, ImageSpan::class.java).isEmpty()) {
                    applySpan(context, out, idx, end, file, spanSize)
                }
                from = end
            }
        }
        return out
    }

    fun mappedCount(context: Context): Int = map(context).size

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
    ): android.graphics.Bitmap? {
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
