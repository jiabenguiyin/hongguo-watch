package com.hongguo.watch.ui

import android.content.Context
import android.graphics.Rect
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.widget.ScrollView
import com.hongguo.watch.R

/** 允许抬指偏移，但不能将一次明显拖动、跨键或多指手势转成点击。 */
internal fun withinShortcutSlop(slop: Int, width: Int, height: Int, dx: Float, dy: Float): Boolean {
    val radius = minOf(slop * 5 / 3, width / 3, height / 3)
    return radius > 0 && dx * dx + dy * dy <= radius * radius
}

/** 手表上抬指时常有轻微位移。只给「我的」快捷键留余量，点击仍由原按钮在 UP 时处理。 */
class MineScrollView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = android.R.attr.scrollViewStyle,
) : ScrollView(context, attrs, defStyleAttr) {
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private val bounds = Rect()
    private val origin = IntArray(2)
    private lateinit var shortcuts: List<View>
    private var target: View? = null
    private var downX = 0f
    private var downY = 0f

    override fun onFinishInflate() {
        super.onFinishInflate()
        shortcuts = listOf(
            findViewById(R.id.mineQuickFavorites), findViewById(R.id.mineQuickHistory),
            findViewById(R.id.mineQuickOffline), findViewById(R.id.mineQuickSettings),
            findViewById(R.id.mineSettingsButton),
        )
    }

    override fun shouldDelayChildPressedState() = false

    private fun hits(view: View, event: MotionEvent): Boolean =
        view.isEnabled && view.isClickable && view.isShown && view.getGlobalVisibleRect(bounds) &&
            bounds.contains((event.rawX - origin[0]).toInt(), (event.rawY - origin[1]).toInt())

    override fun onInterceptTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                // 先让原生 ScrollView 接管未结束的惯性滚动，保留其速度跟踪和初始坐标。
                target = null
                if (super.onInterceptTouchEvent(event)) return true
                rootView.getLocationOnScreen(origin)
                downX = event.rawX
                downY = event.rawY
                target = shortcuts.firstOrNull { hits(it, event) }
                return false
            }
            MotionEvent.ACTION_MOVE -> {
                val button = target
                if (button != null && event.pointerCount == 1 && hits(button, event) &&
                    withinShortcutSlop(touchSlop, bounds.width(), bounds.height(), event.rawX - downX, event.rawY - downY)
                ) return false
                target = null
            }
            else -> target = null
        }
        return super.onInterceptTouchEvent(event)
    }
}
