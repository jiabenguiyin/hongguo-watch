package com.hongguo.watch.ui

import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.graphics.Typeface
import android.util.TypedValue
import android.view.Gravity
import android.view.LayoutInflater
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.GridLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.hongguo.watch.R
import com.hongguo.watch.data.model.CategorySelectorGroup
import com.hongguo.watch.databinding.DialogCategoryFilterBinding

/**
 * 分类 / 漫剧 / AI剧多维筛选全屏面板。
 * 复用与 [HistoryFilterSheet] 相同的安全边距与独立滚动结构，圆方表均不遮挡芯片。
 */
object CategoryFilterSheet {
    fun show(
        context: Context,
        title: CharSequence,
        groups: List<CategorySelectorGroup>,
        initial: Map<String, String>,
        onApply: (Map<String, String>) -> Unit,
    ): Dialog {
        val dialog = Dialog(context, R.style.Theme_HongguoWatch_FilterPanel)
        val binding = DialogCategoryFilterBinding.inflate(LayoutInflater.from(context))
        dialog.setContentView(binding.root)
        dialog.setCancelable(true)
        dialog.setCanceledOnTouchOutside(true)
        binding.categoryFilterTitle.text = title

        val draft = LinkedHashMap<String, String>(initial)

        fun renderGroups() {
            val container = binding.categoryFilterGroups
            container.removeAllViews()
            groups.forEachIndexed { index, group ->
                val heading = TextView(context).apply {
                    text = group.label
                    setTextColor(context.getColor(R.color.text_primary))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                    typeface = Typeface.DEFAULT_BOLD
                    setPadding(0, if (index == 0) 0 else dp(context, 8f), 0, dp(context, 4f))
                }
                container.addView(
                    heading,
                    LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    ),
                )
                val grid = GridLayout(context).apply {
                    useDefaultMargins = true
                }
                val entries = buildList {
                    add("" to context.getString(R.string.category_filter_unlimited))
                    group.options.forEach { add(it.id to it.label) }
                }
                fillChips(
                    grid = grid,
                    entries = entries,
                    selectedId = draft[group.key].orEmpty(),
                    onSelect = { chosen ->
                        if (chosen.isEmpty()) draft.remove(group.key) else draft[group.key] = chosen
                        renderGroups()
                    },
                )
                container.addView(
                    grid,
                    LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    ),
                )
            }
        }

        renderGroups()

        binding.categoryFilterDismiss.setOnClickListener { dialog.dismiss() }
        binding.categoryFilterReset.setOnClickListener {
            draft.clear()
            renderGroups()
        }
        binding.categoryFilterApply.setOnClickListener {
            onApply(LinkedHashMap(draft))
            dialog.dismiss()
        }

        binding.categoryFilterScroll.useWatchScroll(binding.categoryFilterRoot, cards = WatchUi.useRoundLayout(context))
        binding.categoryFilterScroll.useRectangularScroll()
        dialog.setOnShowListener {
            dialog.window?.apply {
                setLayout(
                    WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.MATCH_PARENT,
                )
                val controller = androidx.core.view.WindowInsetsControllerCompat(this, decorView)
                controller.systemBarsBehavior =
                    androidx.core.view.WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                controller.hide(androidx.core.view.WindowInsetsCompat.Type.systemBars())
            }
            WatchUi.applySafePadding(
                binding.categoryFilterRoot,
                topChrome = binding.categoryFilterHeader,
                bottomChrome = binding.categoryFilterActions,
            )
            binding.categoryFilterRoot.requestApplyInsets()
        }
        dialog.show()
        return dialog
    }

    private fun fillChips(
        grid: GridLayout,
        entries: List<Pair<String, String>>,
        selectedId: String,
        onSelect: (String) -> Unit,
    ) {
        val ctx = grid.context
        val padH = dp(ctx, 6f)
        val padV = dp(ctx, 5f)
        val selectedColor = ctx.getColor(R.color.text_primary)
        val idleColor = ctx.getColor(R.color.watch_label)
        val paint = TextView(ctx).apply { textSize = 11f }.paint
        val widest = entries.maxOfOrNull { paint.measureText(it.second) } ?: 0f
        val usable = ctx.resources.displayMetrics.widthPixels - 2 * WatchUi.edgeInsetPx(ctx)
        grid.columnCount = (usable / (widest + 2 * padH + dp(ctx, 6f))).toInt().coerceIn(2, 3)
        entries.forEach { (id, label) ->
            val chip = TextView(ctx).apply {
                text = label
                gravity = Gravity.CENTER
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                setPadding(padH, padV, padH, padV)
                setBackgroundResource(R.drawable.bg_menu_option)
                minHeight = dp(ctx, 34f)
                isFocusable = true
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                isSelected = id == selectedId
                setTextColor(if (isSelected) selectedColor else idleColor)
                paint.isFakeBoldText = isSelected
                setOnClickListener { onSelect(id) }
            }
            val lp = GridLayout.LayoutParams().apply {
                width = 0
                height = ViewGroup.LayoutParams.WRAP_CONTENT
                columnSpec = GridLayout.spec(GridLayout.UNDEFINED, 1f)
                setMargins(dp(ctx, 2f), dp(ctx, 2f), dp(ctx, 2f), dp(ctx, 2f))
            }
            grid.addView(chip, lp)
        }
    }

    private fun dp(context: Context, value: Float): Int =
        TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value,
            context.resources.displayMetrics,
        ).toInt()
}
