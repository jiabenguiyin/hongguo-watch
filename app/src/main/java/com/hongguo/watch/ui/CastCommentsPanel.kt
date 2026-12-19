// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.ui

import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.hongguo.watch.R
import com.hongguo.watch.cast.CastState
import com.hongguo.watch.data.ContentRepository
import com.hongguo.watch.data.model.Episode
import com.hongguo.watch.upstream.EpisodeComments
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

internal data class CastCommentEpisode(val seriesId: String, val episodeId: String, val number: Int)

internal fun castCommentEpisode(state: CastState, episodes: List<Episode>): CastCommentEpisode? {
    if (state.loadingIndex != null || state.closing || state.completed || state.exit != null) return null
    val episode = episodes.getOrNull(state.progress?.index ?: return null) ?: return null
    if (episode.seriesId.isBlank() || episode.id.isBlank()) return null
    return CastCommentEpisode(episode.seriesId, episode.id, episode.number)
}

internal fun castCommentSessionDone(state: CastState): Boolean =
    state.closing || state.exit != null || (state.completed && !state.decidingNext && state.loadingIndex == null)

internal class CastCommentPageGate {
    private var generation = 0L

    fun invalidate() { generation++ }
    fun ticket() = generation
    fun current(ticket: Long) = generation == ticket

    fun accepts(
        ticket: Long, target: CastCommentEpisode, displayed: CastCommentEpisode?,
        receiverEpisode: CastCommentEpisode?, showing: Boolean,
    ): Boolean = showing && current(ticket) && target == displayed && target == receiverEpisode
}

/** The panel consumes only cast identity; it has no playback or transport controls. */
internal class CastCommentsPanel(
    private val host: PlayerActivity,
    private val repository: ContentRepository,
    private val currentEpisode: () -> CastCommentEpisode?,
    private val onClosed: () -> Unit,
) {
    private val sheet = WatchPanel(host, host.getText(R.string.cast_comments))
    private val status = TextView(host).apply {
        gravity = Gravity.CENTER
        minHeight = WatchUi.dp(host, 40f)
        setPadding(WatchUi.dp(host, 6f), 0, WatchUi.dp(host, 6f), 0)
        setTextColor(ContextCompat.getColor(host, R.color.watch_label))
        textSize = 12f
    }
    private val episodeLabel = TextView(host).apply {
        gravity = Gravity.CENTER
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        setTextSize(12f)
        setPadding(0, 0, 0, WatchUi.dp(host, 3f))
        setTextColor(ContextCompat.getColor(host, R.color.watch_label))
    }
    private val adapter = EpisodeCommentAdapter(onFooterRetry = { load(append = true) })
    private val listPages = WatchListPages(adapter::commentCount) {
        if (adapter.hasMorePages) EpisodeComments.PAGE_SIZE + PREFETCH_ROWS else 0
    }
    private val list = RecyclerView(host).apply {
        layoutManager = watchListLayout(sheet.surface, listPages)
        adapter = this@CastCommentsPanel.adapter
        itemAnimator = null
        clipToPadding = false
        overScrollMode = View.OVER_SCROLL_NEVER
        enableRectangularMotion()
        addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                val manager = layoutManager as? LinearLayoutManager ?: return
                if (dy > 0 && manager.findLastVisibleItemPosition() >= this@CastCommentsPanel.adapter.commentCount() - PREFETCH_ROWS) {
                    load(append = true)
                }
            }
        })
    }
    private var request: Job? = null
    private val gate = CastCommentPageGate()
    private var episode: CastCommentEpisode? = null
    private var cursor = ""
    private var loading = false

    init {
        val bodyContainer = FrameLayout(host).apply {
            addView(list, FrameLayout.LayoutParams(-1, -1))
            addView(status, FrameLayout.LayoutParams(-1, -2, Gravity.CENTER))
        }
        val content = LinearLayout(host).apply {
            orientation = LinearLayout.VERTICAL
            addView(episodeLabel, -1, -2)
            addView(bodyContainer, LinearLayout.LayoutParams(-1, 0, 1f))
        }
        sheet.listBody(content, scrollBody = list)
        status.setOnClickListener { if (adapter.commentCount() == 0) load(append = false) }
        sheet.setOnDismissListener {
            gate.invalidate()
            request?.cancel()
            onClosed()
        }
    }

    fun show(initial: CastCommentEpisode) {
        sheet.show()
        update(initial)
    }

    fun dismiss() = sheet.dismiss()

    fun update(next: CastCommentEpisode?) {
        if (episode == next) return
        gate.invalidate()
        request?.cancel()
        request = null
        loading = false
        episode = next
        cursor = ""
        adapter.clear()
        adapter.setFooterState(EpisodeCommentAdapter.FooterState.HIDDEN)
        list.scrollToPosition(0)
        episodeLabel.text = next?.let { host.getString(R.string.cast_comments_episode, it.number) }.orEmpty()
        if (next == null) {
            status.setText(R.string.cast_comments_waiting)
            status.visibility = View.VISIBLE
            list.visibility = View.GONE
        } else {
            load(append = false)
        }
    }

    private fun load(append: Boolean) {
        val target = episode ?: return
        val pageCursor = if (append) cursor.takeIf(String::isNotBlank) ?: return else ""
        if (loading || !sheet.isShowing) return
        val ticket = gate.ticket()
        loading = true
        if (append) {
            adapter.setFooterState(EpisodeCommentAdapter.FooterState.LOADING)
        } else {
            status.setText(R.string.comments_loading_more)
            status.visibility = View.VISIBLE
            list.visibility = View.GONE
        }
        request = host.lifecycleScope.launch {
            try {
                val page = repository.episodeComments(target.seriesId, target.episodeId, pageCursor)
                if (!gate.accepts(ticket, target, episode, currentEpisode(), sheet.isShowing)) return@launch
                cursor = page.nextCursor.takeIf { page.hasMore && it != pageCursor }.orEmpty()
                adapter.submit(page.items, append = append)
                adapter.setFooterState(if (cursor.isEmpty()) EpisodeCommentAdapter.FooterState.END else EpisodeCommentAdapter.FooterState.HIDDEN)
                val empty = adapter.commentCount() == 0
                status.setText(R.string.comments_empty)
                status.visibility = if (empty) View.VISIBLE else View.GONE
                list.visibility = if (empty) View.GONE else View.VISIBLE
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                if (!gate.accepts(ticket, target, episode, currentEpisode(), sheet.isShowing)) return@launch
                if (append) {
                    adapter.setFooterState(EpisodeCommentAdapter.FooterState.ERROR)
                } else {
                    status.setText(R.string.comments_load_failed)
                    status.visibility = View.VISIBLE
                    list.visibility = View.GONE
                }
            } finally {
                if (gate.current(ticket)) loading = false
            }
        }
    }

    private companion object {
        const val PREFETCH_ROWS = 3
    }
}
