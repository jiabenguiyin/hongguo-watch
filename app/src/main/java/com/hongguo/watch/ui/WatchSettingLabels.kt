package com.hongguo.watch.ui

import android.content.Context
import android.text.Layout
import android.util.AttributeSet
import android.view.Gravity
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView

/** 同行能完整放下时右对齐状态，否则把它移到标题下，避免标题只剩一两个字。 */
class WatchSettingLabels(context: Context, attrs: AttributeSet) : LinearLayout(context, attrs) {
    private val gap = WatchUi.dp(context, 4f)

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val title = getChildAt(0) as TextView
        val value = getChildAt(1) as TextView
        val width = MeasureSpec.getSize(widthMeasureSpec) - paddingLeft - paddingRight
        val textWidth = Layout.getDesiredWidth(title.text, title.paint) +
            Layout.getDesiredWidth(value.text, value.paint)
        val stacked = textWidth + gap > width
        orientation = if (stacked) VERTICAL else HORIZONTAL
        (title.layoutParams as LayoutParams).apply {
            this.width = if (stacked) ViewGroup.LayoutParams.MATCH_PARENT else 0
            weight = if (stacked) 0f else 1f
        }
        (value.layoutParams as LayoutParams).apply {
            marginStart = if (stacked) 0 else gap
            topMargin = if (stacked) gap / 2 else 0
        }
        value.gravity = if (stacked) Gravity.START else Gravity.END
        if (value.maxWidth != width) value.maxWidth = width.coerceAtLeast(0)
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }
}
