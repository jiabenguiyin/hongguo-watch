package com.hongguo.watch.ui

import android.app.Activity
import android.app.Dialog
import android.graphics.Typeface
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.hongguo.watch.R

internal class RoundWatchPanel(activity: Activity, title: CharSequence) :
    Dialog(activity, R.style.Theme_HongguoWatch_FilterPanel) {
    private val root = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    private val heading = TextView(context).apply {
        text = title
        gravity = Gravity.CENTER
        textSize = 14f
        typeface = Typeface.DEFAULT_BOLD
        setTextColor(ContextCompat.getColor(context, R.color.text_primary))
    }
    private val content = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    private val footer = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }

    init {
        root.addView(heading, -1, -2)
        root.addView(ScrollView(context).apply {
            isFillViewport = true
            isVerticalScrollBarEnabled = false
            addView(content, -1, -2)
        }, LinearLayout.LayoutParams(-1, 0, 1f).apply { topMargin = dp(4) })
        root.addView(footer, -1, -2)
        setContentView(root)
        setOnShowListener {
            window?.apply {
                setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT)
                WindowInsetsControllerCompat(this, decorView).hide(WindowInsetsCompat.Type.systemBars())
            }
            WatchUi.applySafePadding(root, topChrome = heading, bottomChrome = footer)
        }
    }

    fun message(text: CharSequence, sizeSp: Float = 12f) {
        content.addView(TextView(context).apply {
            this.text = text
            textSize = sizeSp
            includeFontPadding = false
            setTextColor(ContextCompat.getColor(context, R.color.text_primary))
            setPadding(dp(3), 0, dp(3), dp(4))
        }, -1, -2)
    }

    fun option(label: CharSequence, selected: Boolean = false, onClick: () -> Unit) {
        addAction(content, label, selected, onClick)
    }

    fun confirm(label: CharSequence, onClick: () -> Unit) {
        addAction(footer, label, true, onClick)
    }

    private fun addAction(parent: LinearLayout, label: CharSequence, primary: Boolean, onClick: () -> Unit) {
        parent.addView(TextView(context).apply {
            text = label
            isFocusable = true
            gravity = Gravity.CENTER
            textSize = 13f
            minHeight = dp(34)
            setPadding(dp(6), 0, dp(6), 0)
            setTextColor(ContextCompat.getColor(context, R.color.text_primary))
            setBackgroundResource(if (primary) R.drawable.bg_top_tab_active else R.drawable.bg_tab_bar)
            setOnClickListener {
                dismiss()
                onClick()
            }
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(3) })
    }

    private fun dp(size: Int): Int = WatchUi.dp(context, size.toFloat())
}
