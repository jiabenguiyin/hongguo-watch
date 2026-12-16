package com.hongguo.watch.ui

import android.app.Activity
import android.app.Dialog
import android.graphics.Rect
import android.graphics.Typeface
import android.text.TextUtils
import android.view.Gravity
import android.view.View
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
internal class WatchPanel(activity: Activity, title: CharSequence, showBack: Boolean = true) :
    Dialog(activity, R.style.Theme_HongguoWatch_FilterPanel) {
    private val root = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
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
        isFillViewport = true
        isVerticalScrollBarEnabled = false
        addView(content, -1, -2)
    }
    private var currentChoice: View? = null
    private var optionList = false
    private var hasActions = false
    private var scrollReady = false
    private val lifecycle = (activity as? LifecycleOwner)?.lifecycle
    private val closeWithPage = object : DefaultLifecycleObserver {
        override fun onDestroy(owner: LifecycleOwner) = dismiss()
    }

    override fun onStart() {
        super.onStart()
        lifecycle?.addObserver(closeWithPage)
    }

    override fun onStop() {
        lifecycle?.removeObserver(closeWithPage)
        super.onStop()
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
                    setOnClickListener { cancel() }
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
                WindowInsetsControllerCompat(this, decorView).hide(WindowInsetsCompat.Type.systemBars())
            }
            if (!scrollReady && scroll.parent === root) {
                val scaleOptions = optionList || (WatchUi.isRectangularWatch(context) && hasActions)
                scroll.useWatchScroll(root, cards = scaleOptions)
                scrollReady = true
            }
            val listOnly = scroll.parent === root && footer.childCount == 0
            WatchUi.applySafePadding(
                root, topChrome = toolbar, bottomChrome = footer,
                scrollBodies = if (listOnly) listOf(scroll) else emptyList(),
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

    /** 列表本身可滚动，直接占中间区域，避免与 ScrollView 嵌套后只露出一行。 */
    fun listBody(view: View) {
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

    fun option(label: CharSequence, selected: Boolean = false, onClick: () -> Unit) {
        hasActions = true
        addAction(content, label, selected, onClick)
    }

    fun optionsGrid(labels: List<CharSequence>, onClick: (Int) -> Unit) {
        hasActions = true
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
        val paint = TextView(context).apply { textSize = 13f }.paint
        val longest = labels.maxOfOrNull { paint.measureText(it.toString()) } ?: 0f
        val available = context.resources.displayMetrics.widthPixels - 2 * WatchUi.edgeInsetPx(context)
        val columns = if (allowPairs && longest + dp(38) <= (available - dp(5)) / 2) 2 else 1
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

    /** 左键与系统返回都取消。表单在校验通过后自行关闭。 */
    fun actions(accept: CharSequence, decline: CharSequence = context.getText(R.string.update_cancel), onAccept: () -> Unit) {
        val row = LinearLayout(context)
        addAction(row, decline, primary = false, halfWidth = true, close = false, onClick = { cancel() })
        addAction(row, accept, primary = true, halfWidth = true, close = false, onClick = onAccept)
        footer.addView(row, -1, -2)
    }

    fun confirm(label: CharSequence, onClick: () -> Unit) {
        addAction(footer, label, true, onClick)
    }

    private fun addAction(
        parent: LinearLayout,
        label: CharSequence,
        primary: Boolean,
        onClick: () -> Unit,
        halfWidth: Boolean = false,
        close: Boolean = true,
    ) {
        parent.addView(TextView(context).apply {
            text = label
            isFocusable = true
            gravity = Gravity.CENTER
            textSize = if (halfWidth) 12f else 13f
            minHeight = resources.getDimensionPixelSize(R.dimen.watch_top_h)
            setPadding(dp(5), dp(4), dp(5), dp(4))
            setTextColor(ContextCompat.getColor(context, R.color.text_primary))
            setBackgroundResource(if (primary) R.drawable.bg_watch_primary else R.drawable.bg_watch_quiet)
            setOnClickListener {
                if (close) dismiss()
                onClick()
            }
        }, LinearLayout.LayoutParams(if (halfWidth) 0 else -1, -2).apply {
            topMargin = dp(3)
            if (halfWidth) {
                weight = 1f
                if (parent.childCount > 0) marginStart = dp(4)
            }
        })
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
): Boolean = suspendCancellableCoroutine { result ->
    if (isFinishing || isDestroyed) {
        result.resume(false)
        return@suspendCancellableCoroutine
    }
    val panel = WatchPanel(this, getText(title))
    panel.message(detail)
    panel.setOnCancelListener { if (result.isActive) result.resume(false) }
    panel.actions(getText(positive), getText(negative)) {
        panel.dismiss()
        if (result.isActive) result.resume(true)
    }
    panel.show()
    result.invokeOnCancellation { runOnUiThread { panel.dismiss() } }
}
