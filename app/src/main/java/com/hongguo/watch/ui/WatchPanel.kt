package com.hongguo.watch.ui

import android.app.Activity
import android.app.Dialog
import android.graphics.Rect
import android.graphics.Typeface
import android.text.TextUtils
import android.view.Gravity
import android.view.MotionEvent
import android.view.KeyEvent
import com.hongguo.watch.player.PanelTouchTrace
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.CheckedTextView
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import com.hongguo.watch.R
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

/** 表圈内的标题和底部操作固定，选项与表单在中间独立滚动。 */
internal class WatchPanel(activity: Activity, title: CharSequence, showBack: Boolean = true,
    private val tracePanel: PanelTouchTrace.Panel? = null,
) :
    Dialog(activity, R.style.Theme_HongguoWatch_FilterPanel) {
    private val root = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    /** 全屏弹窗根容器：供圆屏列表挂表圈圆弧进度条，避免挂在内层列表导致偏移缩放。 */
    val surface: View get() = root
    private var bodyScroll: ViewGroup? = null
    private val heading = TextView(context).apply {
        text = title
        maxLines = 2
        ellipsize = TextUtils.TruncateAt.END
        setPadding(dp(6), dp(1), dp(4), dp(1))
        gravity = Gravity.CENTER
        textSize = 14f
        typeface = Typeface.DEFAULT_BOLD
        setTextColor(ContextCompat.getColor(context, R.color.text_primary))
    }
    private val content = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    private val footer = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }

    private val scroll = ScrollView(context).apply {
        isFillViewport = false
        isVerticalScrollBarEnabled = false
        addView(content, -1, -2)
    }
    private var currentChoice: View? = null
    private var optionList = false
    private var scrollReady = false
    private val lifecycle = (activity as? LifecycleOwner)?.lifecycle
    private val closeWithPage = object : DefaultLifecycleObserver {
        override fun onDestroy(owner: LifecycleOwner) = dismiss()
    }

    override fun onStart() {
        super.onStart()
        // 阅读页的自定义亮度属于窗口。顶层弹窗若恢复系统值，夜间打开目录会突然变亮。
        val reader = ownerActivity as? BookReaderActivity
        if (reader != null) {
            window?.let { dialog ->
                dialog.attributes = dialog.attributes.apply { screenBrightness = reader.window.attributes.screenBrightness }
            }
        }
        lifecycle?.addObserver(closeWithPage)
        trace(PanelTouchTrace.Event.OPEN)
    }

    override fun onStop() {
        trace(PanelTouchTrace.Event.CLOSE)
        lifecycle?.removeObserver(closeWithPage)
        super.onStop()
    }

    private fun trace(
        event: PanelTouchTrace.Event, button: PanelTouchTrace.Button? = null,
        region: PanelTouchTrace.Region? = null, focused: Boolean = window?.decorView?.hasWindowFocus() == true,
    ) {
        val panel = tracePanel ?: return
        PanelTouchTrace.record(panel, event, focused, button, region)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        trace(PanelTouchTrace.Event.FOCUS, focused = hasFocus)
        if (hasFocus && ownerActivity?.let(WatchUi::isCompactWatch) == true) {
            window?.let(WatchUi::restoreImmersiveOnFocus)
        }
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (tracePanel != null && window?.decorView?.hasWindowFocus() == true) {
            val kind = when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> PanelTouchTrace.Event.DOWN
                MotionEvent.ACTION_UP -> PanelTouchTrace.Event.UP
                MotionEvent.ACTION_CANCEL -> PanelTouchTrace.Event.CANCEL
                else -> null
            }
            if (kind != null) {
                trace(kind, region = PanelTouchTrace.region(event.y, window?.decorView?.height ?: 0))
            }
        }
        return super.dispatchTouchEvent(event)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP) {
            trace(PanelTouchTrace.Event.BACK_KEY)
        }
        return super.dispatchKeyEvent(event)
    }

    init {
        setOwnerActivity(activity)
        ViewCompat.setAccessibilityHeading(heading, true)
        val toolbar = LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            if (showBack) {
                val backSize = resources.getDimensionPixelSize(R.dimen.watch_top_h)
                addView(ImageButton(context).apply {
                    contentDescription = context.getString(R.string.settings_back)
                    setImageResource(R.drawable.ic_nav_back)
                    setBackgroundResource(R.drawable.bg_icon_borderless)
                    setPadding(dp(7), dp(7), dp(7), dp(7))
                    setOnClickListener { trace(PanelTouchTrace.Event.CLICK, PanelTouchTrace.Button.BACK); cancel() }
                }, backSize, backSize)
                heading.gravity = Gravity.START or Gravity.CENTER_VERTICAL
            }
            addView(heading, LinearLayout.LayoutParams(0, -2, 1f))
        }
        root.addView(toolbar, -1, -2)
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f).apply {
            topMargin = context.resources.getDimensionPixelSize(R.dimen.watch_toolbar_gap)
        })
        root.addView(footer, -1, -2)
        setContentView(root)
        setOnShowListener {
            window?.apply {
                setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT)
                @Suppress("DEPRECATION")
                setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
                val controller = WindowInsetsControllerCompat(this, decorView)
                // Sticky immersion: otherwise the first tap reveals the hidden bars and is swallowed on API < 30.
                controller.systemBarsBehavior =
                    WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                controller.hide(WindowInsetsCompat.Type.systemBars())
            }
            if (!scrollReady && scroll.parent === root) {
                scroll.useWatchScroll(root, cards = optionList)
                scrollReady = true
            }
            val scrollBodies = when {
                footer.childCount > 0 -> emptyList()
                scroll.parent === root -> listOf(scroll)
                bodyScroll != null -> listOf(bodyScroll!!)
                else -> emptyList()
            }
            WatchUi.applySafePadding(
                root, topChrome = toolbar, bottomChrome = footer,
                scrollBodies = scrollBodies,
            )
            currentChoice?.let { selected ->
                scroll.post {
                    val bounds = Rect()
                    selected.getDrawingRect(bounds)
                    scroll.offsetDescendantRectToMyCoords(selected, bounds)
                    val visible = scroll.height - scroll.paddingBottom
                    if (bounds.bottom > visible) scroll.scrollTo(0, bounds.centerY() - visible / 2)
                }
            }
        }
    }

    fun body(view: View) = content.addView(view, -1, -2)

    /** 带实时预览的选项也使用圆屏逐行贴弧和选中项定位。 */
    fun choiceRow(view: View, checked: Boolean) {
        optionList = true
        if (checked) currentChoice = view
        content.addView(view, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(4) })
    }

    /** 无返回箭头的页面可提供收起入口，点击标题和图标均可操作。 */
    fun collapseAction(label: CharSequence, onClick: () -> Unit) {
        heading.setCompoundDrawablesRelativeWithIntrinsicBounds(R.drawable.ic_library_expand, 0, 0, 0)
        heading.compoundDrawablePadding = dp(3)
        heading.minHeight = context.resources.getDimensionPixelSize(R.dimen.watch_top_h)
        heading.contentDescription = "${heading.text}，$label"
        heading.isFocusable = true
        heading.setOnClickListener { onClick() }
    }

    /** 列表本身可滚动，直接占中间区域，避免与 ScrollView 嵌套后只露出一行。 */
    fun listBody(view: View, scrollBody: ViewGroup? = null) {
        bodyScroll = scrollBody
        val index = root.indexOfChild(scroll)
        val bounds = scroll.layoutParams
        root.removeView(scroll)
        root.addView(view, index, bounds)
    }

    fun message(text: CharSequence, sizeSp: Float = 12f) {
        content.addView(TextView(context).apply {
            this.text = text
            textSize = sizeSp
            includeFontPadding = false
            setTextColor(ContextCompat.getColor(context, R.color.text_primary))
            setLineSpacing(dp(2).toFloat(), 1f)
            setPadding(dp(3), dp(2), dp(3), dp(6))
        }, -1, -2)
    }

    fun option(label: CharSequence, selected: Boolean = false, traceButton: PanelTouchTrace.Button? = null, onClick: () -> Unit) {
        optionView(label, selected, traceButton, onClick)
    }

    fun optionView(
        label: CharSequence,
        selected: Boolean = false,
        traceButton: PanelTouchTrace.Button? = null,
        onClick: () -> Unit,
    ): TextView {
        optionList = true
        return addAction(content, label, selected, onClick, traceButton = traceButton)
    }

    fun optionsGrid(labels: List<CharSequence>, onClick: (Int) -> Unit) {
        optionList = true
        labels.chunked(2).forEachIndexed { index, pair ->
            val row = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
            pair.forEachIndexed { column, label ->
                addAction(row, label, primary = false, halfWidth = true, onClick = {
                    onClick(index * 2 + column)
                })
            }
            content.addView(row, -1, -2)
        }
    }

    fun choices(labels: List<CharSequence>, checked: Int, allowPairs: Boolean, onSelect: (Int) -> Unit) {
        optionList = true
        // Measure the widest *selected* label, including bold text and its tick.
        // The unchecked text alone can fit two columns while the selected month wraps.
        val available = WatchUi.windowSize(context).x - 2 * WatchUi.edgeInsetPx(context)
        val columns = if (allowPairs) {
            val probe = CheckedTextView(context).apply {
                textSize = 13f
                typeface = Typeface.DEFAULT_BOLD
                setPadding(dp(10), dp(4), dp(9), dp(4))
                setCheckMarkDrawable(R.drawable.ic_menu_checked)
            }
            val longest = labels.maxByOrNull { probe.paint.measureText(it.toString()) }
            probe.text = longest
            val unconstrained = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
            probe.measure(unconstrained, unconstrained)
            if (probe.measuredWidth + dp(5) <= (available - dp(5)) / 2) 2 else 1
        } else 1
        val rows = labels.chunked(columns)
        val rowHeight = if (rows.size >= 4 && WatchUi.useRoundLayout(context)) 33 else 39
        rows.forEachIndexed { line, items ->
            val row = LinearLayout(context)
            items.forEachIndexed { column, label ->
                val index = line * columns + column
                val entry = CheckedTextView(context).apply {
                    text = label
                    textSize = 13f
                    gravity = Gravity.CENTER_VERTICAL or Gravity.START
                    setPadding(dp(10), dp(4), dp(9), dp(4))
                    setTextColor(ContextCompat.getColor(context, R.color.text_primary))
                    isFocusable = true
                    isChecked = index == checked
                    setBackgroundResource(R.drawable.bg_menu_option)
                    if (isChecked) {
                        typeface = Typeface.DEFAULT_BOLD
                        setCheckMarkDrawable(R.drawable.ic_menu_checked)
                        currentChoice = this
                    }
                    // CheckedTextView 会按勾选图的尺寸重设最小高度，因此最后统一行高。
                    minHeight = dp(rowHeight)
                    minimumHeight = minHeight
                    setOnClickListener {
                        dismiss()
                        onSelect(index)
                    }
                }
                row.addView(entry, LinearLayout.LayoutParams(0, -2, 1f).apply {
                    topMargin = dp(4)
                    if (column > 0) marginStart = dp(5)
                })
            }
            body(row)
        }
    }

    /** 默认左键与系统返回都取消，遥控器等独立操作可显式指定左键行为。 */
    fun actions(
        accept: CharSequence,
        decline: CharSequence = context.getText(R.string.update_cancel),
        onDecline: () -> Unit = { cancel() },
        traceButtons: Pair<PanelTouchTrace.Button, PanelTouchTrace.Button>? = null,
        onAccept: () -> Unit,
    ) {
        val row = LinearLayout(context)
        addAction(row, decline, primary = false, halfWidth = true, close = false, onClick = onDecline,
            traceButton = traceButtons?.second)
        addAction(row, accept, primary = true, halfWidth = true, close = false, onClick = onAccept,
            traceButton = traceButtons?.first)
        footer.addView(row, -1, -2)
    }

    fun confirm(label: CharSequence, traceButton: PanelTouchTrace.Button? = null, onClick: () -> Unit) {
        addAction(footer, label, true, onClick, traceButton = traceButton)
    }

    fun selectionBar(toggle: () -> Unit, submit: () -> Unit): Pair<TextView, TextView> {
        val row = LinearLayout(context)
        val group = addAction(row, "", false, toggle, halfWidth = true, close = false)
        val start = addAction(row, "", true, submit, halfWidth = true, close = false)
        footer.addView(row, -1, -2)
        return group to start
    }

    private fun addAction(
        parent: LinearLayout,
        label: CharSequence,
        primary: Boolean,
        onClick: () -> Unit,
        halfWidth: Boolean = false,
        close: Boolean = true,
        traceButton: PanelTouchTrace.Button? = null,
    ): TextView {
        val button = TextView(context).apply {
            text = label
            isFocusable = true
            gravity = Gravity.CENTER
            textSize = if (halfWidth) 12f else 13f
            minHeight = resources.getDimensionPixelSize(R.dimen.watch_top_h)
            setPadding(dp(5), dp(4), dp(5), dp(4))
            setTextColor(ContextCompat.getColor(context, R.color.text_primary))
            setBackgroundResource(if (primary) R.drawable.bg_watch_primary else R.drawable.bg_watch_quiet)
            setOnClickListener {
                if (traceButton != null) trace(PanelTouchTrace.Event.CLICK, traceButton)
                if (close) dismiss()
                onClick()
            }
        }
        parent.addView(button, LinearLayout.LayoutParams(if (halfWidth) 0 else -1, -2).apply {
            topMargin = dp(3)
            if (halfWidth) {
                weight = 1f
                if (parent.childCount > 0) marginStart = dp(4)
            }
        })
        return button
    }

    private fun dp(size: Int): Int = WatchUi.dp(context, size.toFloat())
}

internal fun Activity.showWatchChoice(
    title: Int,
    labels: List<CharSequence>,
    checked: Int,
    allowPairs: Boolean = false,
    onCancel: (() -> Unit)? = null,
    onSelect: (Int) -> Unit,
) {
    WatchPanel(this, getText(title)).apply {
        choices(labels, checked, allowPairs, onSelect)
        if (onCancel != null) setOnCancelListener { onCancel() }
        show()
    }
}

internal fun Activity.confirmWatchAction(
    title: Int,
    detail: CharSequence?,
    positive: Int,
    negative: Int = R.string.update_cancel,
    onCancel: (() -> Unit)? = null,
    onConfirm: () -> Unit,
) {
    WatchPanel(this, getText(title)).apply {
        if (!detail.isNullOrBlank()) message(detail)
        if (onCancel != null) setOnCancelListener { onCancel() }
        actions(context.getText(positive), context.getText(negative)) {
            dismiss()
            onConfirm()
        }
        show()
    }
}

/** 播放或批量下载的询问必须收到肯定答复才放行，关闭或返回均等同拒绝。 */
internal suspend fun Activity.awaitWatchApproval(
    title: Int,
    detail: CharSequence,
    positive: Int,
    negative: Int,
    tracePanel: PanelTouchTrace.Panel? = null,
): Boolean = suspendCancellableCoroutine { result ->
    if (isFinishing || isDestroyed) {
        result.resume(false)
        return@suspendCancellableCoroutine
    }
    val panel = WatchPanel(this, getText(title), tracePanel = tracePanel)
    panel.message(detail)
    panel.setOnCancelListener { if (result.isActive) result.resume(false) }
    val traceButtons = tracePanel?.let { PanelTouchTrace.Button.APPROVE to PanelTouchTrace.Button.DECLINE }
    panel.actions(getText(positive), getText(negative), traceButtons = traceButtons) {
        panel.dismiss()
        if (result.isActive) result.resume(true)
    }
    panel.show()
    result.invokeOnCancellation { runOnUiThread { panel.dismiss() } }
}
