package com.hongguo.watch.ui

import android.content.res.Configuration
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import androidx.core.view.isVisible
import androidx.core.view.updateLayoutParams
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import coil.dispose
import coil.load
import com.hongguo.watch.R
import com.hongguo.watch.data.CoverUrls
import com.hongguo.watch.databinding.PanelDiscussionBinding
import com.hongguo.watch.databinding.ViewDiscussionImageBinding
import com.hongguo.watch.upstream.EpisodeCommentImage

/** 两个入口共享展示和交互，分页、点赞及数据来源仍由对应的页面处理。 */
internal class DiscussionPanel(
    private val ui: PanelDiscussionBinding,
    private val preview: ViewDiscussionImageBinding,
) {
    private val context = ui.root.context
    private val round = WatchUi.useRoundLayout(context)
    private var totalCount = 0
    private var imageGeneration = 0
    private var candidates = emptyList<String>()

    init {
        if (round) ui.root.setBackgroundResource(R.color.bg)
        WatchUi.fitButtonLabel(ui.threadTitle)
        WatchUi.fitButtonLabel(ui.threadCount)
        preview.root.setOnClickListener { closeImage() }
        preview.photoFull.setOnClickListener { closeImage() }
        preview.photoClose.setOnClickListener { closeImage() }
        preview.photoRetry.setOnClickListener { loadImage(0, ++imageGeneration) }
        ui.root.addOnLayoutChangeListener { _, left, top, right, bottom, oldL, oldT, oldR, oldB ->
            if (right - left != oldR - oldL || bottom - top != oldB - oldT) fit()
        }
    }

    fun bind(
        adapter: EpisodeCommentAdapter,
        closeLabel: Int,
        emptyLabel: Int,
        onClose: () -> Unit,
        retry: () -> Unit,
        nextPage: () -> Unit,
    ) {
        ui.threadClose.contentDescription = context.getString(closeLabel)
        ui.threadClose.setOnClickListener { onClose() }
        ui.threadEmpty.setText(emptyLabel)
        ui.threadEmpty.setCompoundDrawablesRelativeWithIntrinsicBounds(0, R.drawable.ic_comment, 0, 0)
        ui.threadRetry.setOnClickListener { retry() }
        ui.threadList.layoutManager = watchListLayout(ui.root) { adapter.estimatedRows(totalCount) }
        ui.threadList.adapter = adapter
        ui.threadList.itemAnimator = null
        ui.threadList.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                if (dy <= 0) return
                val manager = recyclerView.layoutManager as? LinearLayoutManager ?: return
                if (manager.findLastVisibleItemPosition() >= adapter.commentCount() - 3) nextPage()
            }
        })
    }

    fun fit() {
        val window = WatchUi.windowSize(context)
        val inset = WatchUi.preferredInsets(context)
        val lp = ui.root.layoutParams as FrameLayout.LayoutParams
        if (round) {
            val preferences = WatchDisplaySettings.load(context)
            val safe = RoundListMotion.discussionInsets(
                minOf(window.x, window.y), inset, context.resources.displayMetrics.density,
                automaticSides = preferences.horizontalPercent == WatchDisplaySettings.AUTO_MARGIN,
                automaticEnds = preferences.verticalPercent == WatchDisplaySettings.AUTO_MARGIN,
            )
            // 背景和滚动视口铺满表盘。标题、卡片分别避让圆弧，不在底部截断列表。
            if (lp.height != FrameLayout.LayoutParams.MATCH_PARENT) {
                lp.height = FrameLayout.LayoutParams.MATCH_PARENT
                lp.setMargins(0, 0, 0, 0)
                ui.root.layoutParams = lp
            }
            ui.root.setPadding(0, safe.top, 0, 0)
            ui.threadHeader.setPadding(safe.heading, 0, safe.heading, 0)
            ui.threadList.setPadding(safe.card, 0, safe.card, safe.end)
            for (label in listOf(ui.threadRetry, ui.threadEmpty)) {
                label.updateLayoutParams<FrameLayout.LayoutParams> {
                    leftMargin = safe.card
                    rightMargin = safe.card
                }
            }
        } else {
            val side = dp(6)
            val bottom = maxOf(side, inset.vertical)
            val listHeight = CommentUiFormat.sheetListHeightPx(
                window.y,
                context.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE,
                context.resources.displayMetrics.density,
            )
            val height = minOf(listHeight + dp(40), window.y - bottom - dp(12)).coerceAtLeast(1)
            if (lp.leftMargin != side || lp.bottomMargin != bottom || lp.height != height) {
                lp.gravity = Gravity.BOTTOM
                lp.setMargins(side, 0, side, bottom)
                lp.height = height
                ui.root.layoutParams = lp
            }
        }
        val previewSide = if (round) maxOf(inset.horizontal, dp(8)) else dp(6)
        preview.photoRetry.maxWidth = (window.x - 2 * previewSide).coerceAtLeast(1)
        preview.photoClose.updateLayoutParams<FrameLayout.LayoutParams> {
            topMargin = maxOf(inset.top, dp(7))
            marginEnd = maxOf(inset.horizontal, dp(7))
        }
    }

    fun title(label: Int, total: Long) {
        totalCount = total.coerceIn(0, Int.MAX_VALUE.toLong()).toInt()
        ui.threadTitle.setText(label)
        ui.threadCount.text = CommentUiFormat.formatCount(total)
        ui.threadCount.isVisible = ui.threadCount.text.isNotBlank()
    }

    fun loading() = render(loading = true)
    fun error() = render(error = true)
    fun content(size: Int) = render(empty = size == 0)

    private fun render(loading: Boolean = false, empty: Boolean = false, error: Boolean = false) {
        ui.threadLoading.isVisible = loading
        ui.threadRetry.isVisible = error
        ui.threadEmpty.isVisible = empty
        ui.threadList.isVisible = !loading && !empty && !error
    }

    fun openImage(image: EpisodeCommentImage) {
        if (!ui.root.isVisible) return
        candidates = CoverUrls.candidates(image.fullUrl, image.thumbUrl)
        preview.root.isVisible = true
        preview.root.bringToFront()
        loadImage(0, ++imageGeneration)
    }

    private fun loadImage(index: Int, generation: Int) {
        if (generation != imageGeneration || !preview.root.isVisible) return
        val url = candidates.getOrNull(index)
        preview.photoRetry.isVisible = url == null
        preview.photoLoading.isVisible = url != null
        if (url == null) return
        preview.photoFull.load(url) {
            crossfade(false)
            listener(
                onSuccess = { _, _ ->
                    if (generation == imageGeneration) preview.photoLoading.isVisible = false
                },
                onError = { _, _ ->
                    preview.photoFull.post { loadImage(index + 1, generation) }
                },
            )
        }
    }

    fun closeImage() {
        if (!preview.root.isVisible) return
        imageGeneration++
        preview.root.isVisible = false
        preview.photoFull.dispose()
        preview.photoFull.setImageDrawable(null)
        candidates = emptyList()
    }

    private fun dp(value: Int) = WatchUi.dp(context, value.toFloat())
}
