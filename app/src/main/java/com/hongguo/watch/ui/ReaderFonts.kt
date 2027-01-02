// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.ui

import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.hongguo.watch.R
import com.hongguo.watch.data.reader.ReaderFontFile
import com.hongguo.watch.data.reader.ReaderFontStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

internal data class ReaderFace(val key: String, val name: String, val typeface: Typeface?)

/** Only the active face and the bundled preview are retained. Custom files stay in device-private storage. */
internal class ReaderFonts(
    private val activity: BookReaderActivity,
    private val prefs: ReadingPrefs,
    private val hint: (String) -> Unit,
    private val onChanged: () -> Unit,
) {
    private val system = ReaderFace("", "系统默认", null)
    private val bold = ReaderFace("bold", "清晰粗体", Typeface.DEFAULT_BOLD)
    private val kai by lazy {
        runCatching { Typeface.createFromAsset(activity.assets, "reader/kai.ttf") }.getOrNull()
            ?.let { ReaderFace("kai", "楷体", it) }
    }
    private val files by lazy {
        ReaderFontStore(File(activity.noBackupFilesDir, "reader-fonts")) { load(it) != null }
    }
    private var transfer: WatchPanel? = null
    private var panelJob: Job? = null
    var ready = false
        private set
    var current = system
        private set
    val shortName: String
        get() = current.name.let { if (it.length <= 10) it else it.take(9).dropLastWhile(Char::isHighSurrogate) + "…" }

    private fun dp(n: Int) = WatchUi.dp(activity, n.toFloat())

    suspend fun restore() {
        val key = prefs.fontFace
        val saved = when (key) {
            system.key -> system
            bold.key -> bold
            else -> withContext(Dispatchers.IO) {
                if (key == "kai") kai else files.find(key)?.let { file ->
                    load(file.file)?.let { ReaderFace(file.id, file.label, it) }
                }
            }
        }
        current = saved ?: system
        ready = true
        if (saved == null) {
            prefs.fontFace = system.key
            hint("所选字体不可用，已恢复系统默认")
        }
    }

    private fun load(file: File): Typeface? = runCatching {
        val face = if (Build.VERSION.SDK_INT >= 26) Typeface.Builder(file).build() else Typeface.createFromFile(file)
        if (face == null || face === Typeface.DEFAULT) return null
        val paint = Paint().apply { typeface = face; textSize = 32f }
        val metrics = paint.fontMetrics
        face.takeIf { (metrics.descent - metrics.ascent) in 16f..80f && paint.measureText("读书") > 0f }
    }.getOrNull()

    private fun choose(face: ReaderFace) {
        if (face.key == current.key) return
        current = face
        prefs.fontFace = face.key
        onChanged()
    }

    fun closeTransfer() {
        panelJob?.cancel()
        transfer?.dismiss()
        transfer = null
    }

    fun show() {
        panelJob?.cancel()
        panelJob = activity.lifecycleScope.launch {
            val (presets, imported) = withContext(Dispatchers.IO) {
                listOfNotNull(system, bold, kai) to files.list()
            }
            if (activity.isFinishing || activity.isDestroyed) return@launch
            val panel = WatchPanel(activity, activity.getText(R.string.reader_typeface))
            for (face in presets) {
                panel.fontRow(face.name, face.key == current.key, face) { choose(face) }
            }
            for (file in imported) {
                val selected = file.id == current.key
                panel.fontRow(file.label, selected, current.takeIf { selected }) { preview(file) }
            }
            panel.confirm(activity.getText(R.string.reader_phone_font)) {
                transfer = activity.showFontTransfer(files, ::preview)
            }
            panel.show()
        }
    }

    private fun WatchPanel.fontRow(label: String, selected: Boolean, face: ReaderFace?, onSelect: () -> Unit) {
        val row = LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            isFocusable = true
            isSelected = selected
            setBackgroundResource(R.drawable.bg_menu_option)
            minimumHeight = dp(40)
            setPadding(dp(10), dp(3), dp(10), dp(3))
        }
        val body = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        body.addView(TextView(context).apply {
            text = label
            includeFontPadding = false
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            textSize = 11f
            setTextColor(ContextCompat.getColor(context, if (selected) R.color.watch_rose else R.color.watch_label))
        }, -1, -2)
        body.addView(TextView(context).apply {
            setText(if (face != null) R.string.reader_font_sample else R.string.reader_font_manage)
            typeface = face?.typeface
            includeFontPadding = false
            textSize = if (face != null) 15f else 12f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setTextColor(ContextCompat.getColor(context, R.color.text_primary))
        }, -1, -2)
        row.addView(body, LinearLayout.LayoutParams(0, -2, 1f))
        if (selected) row.addView(ImageView(context).apply {
            setImageResource(R.drawable.ic_menu_checked)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }, dp(15), dp(15))
        row.setOnClickListener { dismiss(); onSelect() }
        choiceRow(row, selected)
    }

    private fun preview(file: ReaderFontFile) {
        panelJob?.cancel()
        panelJob = activity.lifecycleScope.launch {
            val face = withContext(Dispatchers.IO) { load(file.file) }
            if (activity.isFinishing || activity.isDestroyed) return@launch
            val theme = ReaderThemes.of(prefs.theme)
            WatchPanel(activity, "字体预览").apply {
                message(file.label)
                if (face != null) {
                    body(TextView(context).apply {
                        typeface = face
                        setText(R.string.reader_font_preview)
                        textSize = prefs.font.toFloat()
                        setLineSpacing(0f, 1.15f)
                        setPadding(dp(9), dp(7), dp(9), dp(7))
                        setTextColor(theme.bodyText)
                        background = GradientDrawable().apply {
                            cornerRadius = dp(12).toFloat()
                            setColor(theme.background)
                            setStroke(dp(1), theme.swatchStroke)
                        }
                    })
                    actions(if (current.key == file.id) "完成" else "使用", "移除", onDecline = {
                        dismiss()
                        confirmRemoval(file)
                    }) {
                        dismiss()
                        choose(ReaderFace(file.id, file.label, face))
                    }
                } else {
                    message("此字体无法加载，请移除后重新导入")
                    confirm("移除字体") { confirmRemoval(file) }
                }
                show()
            }
        }
    }

    private fun confirmRemoval(file: ReaderFontFile) {
        WatchPanel(activity, "移除字体").apply {
            message("移除「${file.label}」？" + if (current.key == file.id) "正文会恢复系统默认字体。" else "")
            actions("移除") {
                dismiss()
                panelJob = activity.lifecycleScope.launch {
                    val removed = withContext(Dispatchers.IO) { files.remove(file.id) }
                    if (removed && file.id == current.key) choose(system)
                    hint(if (removed) "字体已移除" else "未能移除，请重试")
                }
            }
            show()
        }
    }
}
