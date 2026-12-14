package com.hongguo.watch.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import androidx.core.content.ContextCompat
import androidx.core.view.updateLayoutParams
import androidx.recyclerview.widget.RecyclerView
import coil.dispose
import coil.load
import coil.size.Precision
import coil.transform.CircleCropTransformation
import com.hongguo.watch.R
import com.hongguo.watch.data.CoverUrls
import com.hongguo.watch.databinding.ItemCommentFooterBinding
import com.hongguo.watch.databinding.ItemEpisodeCommentBinding
import com.hongguo.watch.upstream.EpisodeComment
import com.hongguo.watch.upstream.EpisodeCommentImage
import com.hongguo.watch.upstream.RelativeCommentTime

/**
 * 分集/剧评列表（靠拢官方排版）：
 * 作者与日期在首行，正文和附图通栏显示，展开、赞与踩在末行。
 * 列表底部可挂分页状态行（加载中 / 失败重试 / 没有更多了）。
 */
class EpisodeCommentAdapter(
    private val onImageClick: (EpisodeCommentImage) -> Unit = {},
    /** 点赞/取消点赞。为 null 时隐藏赞/踩按钮。 */
    private val onLikeClick: ((EpisodeComment) -> Unit)? = null,
    /** 点踩（已赞时会先取消赞）。为 null 且 [onLikeClick] 也为 null 时隐藏按钮。 */
    private val onDislikeClick: ((EpisodeComment) -> Unit)? = null,
    /** 底部「加载失败，点此重试」点击回调。 */
    private val onFooterRetry: () -> Unit = {},
) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
    enum class FooterState {
        HIDDEN,
        LOADING,
        ERROR,
        END,
    }

    private val items = mutableListOf<EpisodeComment>()
    private val expanded = mutableSetOf<String>()
    private var nowMs: Long = System.currentTimeMillis()
    private var footerState: FooterState = FooterState.HIDDEN

    private val diggActionsEnabled: Boolean
        get() = onLikeClick != null || onDislikeClick != null

    private fun hasFooter(): Boolean = items.isNotEmpty() && footerState != FooterState.HIDDEN

    fun commentCount(): Int = items.size

    /** 未翻到底时用接口总数稳定指示条；到末页后以实际可读条目为准。 */
    internal fun estimatedRows(total: Int): Int =
        if (footerState == FooterState.END) itemCount else maxOf(itemCount, total)

    fun setFooterState(state: FooterState) {
        val hadFooter = hasFooter()
        footerState = state
        val nowHasFooter = hasFooter()
        when {
            !hadFooter && nowHasFooter -> notifyItemInserted(items.size)
            hadFooter && !nowHasFooter -> notifyItemRemoved(items.size)
            hadFooter && nowHasFooter -> notifyItemChanged(items.size)
        }
    }

    /**
     * @deprecated 写入未接前不要打开赞/踩按钮；保留空实现以免旧调用编译失败。
     */
    @Deprecated("Digg chrome only shows when like/dislike handlers are set", ReplaceWith(""))
    fun setShowDiggActions(@Suppress("UNUSED_PARAMETER") show: Boolean) {
        // no-op：登录态不足以展示可点赞外观；需真实 onLikeClick/onDislikeClick
    }

    /**
     * @param diggOverrides 本会话已成功点赞/取消的本地态；刷新列表时覆盖服务端字段，
     * 避免游客缓存或延迟导致 `user_digged` 丢失。
     */
    fun submit(
        comments: List<EpisodeComment>,
        append: Boolean = false,
        diggOverrides: Map<String, Boolean> = emptyMap(),
    ) {
        fun applyOverride(row: EpisodeComment): EpisodeComment {
            val digged = diggOverrides[row.id] ?: return row
            if (row.userDigged == digged) return row
            val count =
                when {
                    digged && !row.userDigged -> row.diggCount + 1
                    !digged && row.userDigged -> (row.diggCount - 1).coerceAtLeast(0)
                    else -> row.diggCount
                }
            return row.copy(
                userDigged = digged,
                userDisliked = if (digged) false else row.userDisliked,
                diggCount = count,
            )
        }
        if (!append) {
            items.clear()
            expanded.clear()
            footerState = FooterState.HIDDEN
        }
        if (append) {
            val seen = items.mapTo(HashSet()) { it.id }
            val fresh = comments.map(::applyOverride).filter { seen.add(it.id) }
            if (fresh.isEmpty()) return
            val start = items.size
            items += fresh
            notifyItemRangeInserted(start, fresh.size)
        } else {
            items += comments.map(::applyOverride)
            notifyDataSetChanged()
        }
    }

    fun clear() {
        items.clear()
        expanded.clear()
        footerState = FooterState.HIDDEN
        notifyDataSetChanged()
    }

    /** 乐观更新或回滚赞/踩态。 */
    fun patch(commentId: String, transform: (EpisodeComment) -> EpisodeComment) {
        val index = items.indexOfFirst { it.id == commentId }
        if (index < 0) return
        items[index] = transform(items[index])
        notifyItemChanged(index)
    }

    fun find(commentId: String): EpisodeComment? = items.firstOrNull { it.id == commentId }

    /** DEBUG/抓图：返回首条评论的附图或贴纸。 */
    fun firstImageOrSticker(): EpisodeCommentImage? {
        for (item in items) {
            item.images.firstOrNull()?.let { return it }
            item.stickers.firstOrNull()?.let { return it }
        }
        return null
    }

    /** DEBUG/抓图：首条带附图/贴纸的评论下标，没有则 -1。 */
    fun firstImageOrStickerIndex(): Int {
        for (i in items.indices) {
            val item = items[i]
            if (item.images.isNotEmpty() || item.stickers.isNotEmpty()) return i
        }
        return -1
    }

    fun refreshClock(now: Long = System.currentTimeMillis()) {
        nowMs = now
        if (items.isNotEmpty()) notifyItemRangeChanged(0, items.size)
    }

    override fun getItemCount(): Int = items.size + if (hasFooter()) 1 else 0

    override fun getItemViewType(position: Int): Int =
        if (position < items.size) VIEW_TYPE_COMMENT else VIEW_TYPE_FOOTER

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return if (viewType == VIEW_TYPE_FOOTER) {
            FooterHolder(ItemCommentFooterBinding.inflate(inflater, parent, false))
        } else {
            Holder(ItemEpisodeCommentBinding.inflate(inflater, parent, false))
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        when (holder) {
            is Holder -> holder.bind(items[position])
            is FooterHolder -> holder.bind(footerState)
        }
    }

    inner class FooterHolder(
        private val binding: ItemCommentFooterBinding,
    ) : RecyclerView.ViewHolder(binding.root) {
        fun bind(state: FooterState) {
            val ctx = binding.root.context
            when (state) {
                FooterState.LOADING -> {
                    binding.commentFooterSpinner.visibility = View.VISIBLE
                    binding.commentFooterText.text = ctx.getString(R.string.comment_footer_loading)
                    binding.commentFooterText.setTextColor(ContextCompat.getColor(ctx, R.color.text_secondary))
                    binding.commentFooterRoot.setOnClickListener(null)
                    binding.commentFooterRoot.isClickable = false
                }
                FooterState.ERROR -> {
                    binding.commentFooterSpinner.visibility = View.GONE
                    binding.commentFooterText.text = ctx.getString(R.string.comment_footer_retry)
                    binding.commentFooterText.setTextColor(ContextCompat.getColor(ctx, R.color.accent))
                    binding.commentFooterRoot.isClickable = true
                    binding.commentFooterRoot.setOnClickListener { onFooterRetry() }
                }
                FooterState.END -> {
                    binding.commentFooterSpinner.visibility = View.GONE
                    binding.commentFooterText.text = ctx.getString(R.string.comment_footer_end)
                    binding.commentFooterText.setTextColor(ContextCompat.getColor(ctx, R.color.text_secondary))
                    binding.commentFooterRoot.setOnClickListener(null)
                    binding.commentFooterRoot.isClickable = false
                }
                FooterState.HIDDEN -> {
                    binding.commentFooterSpinner.visibility = View.GONE
                    binding.commentFooterText.text = ""
                    binding.commentFooterRoot.setOnClickListener(null)
                    binding.commentFooterRoot.isClickable = false
                }
            }
        }
    }

    inner class Holder(
        private val binding: ItemEpisodeCommentBinding,
    ) : RecyclerView.ViewHolder(binding.root) {
        init {
            binding.commentBottom.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> fitActions() }
        }

        /** 极窄或放大字号时把赞踩移到下一行，保留“展开”和实际数量的可读性。 */
        private fun fitActions() = with(binding) {
            val gap = (commentActions.layoutParams as LinearLayout.LayoutParams).marginStart
            val labelWidth = commentExpandToggle.paint.measureText(commentExpandToggle.text.toString())
            val stack = commentExpandToggle.visibility == View.VISIBLE &&
                commentActions.visibility == View.VISIBLE && commentBottom.width > 0 &&
                commentActions.width + gap + labelWidth > commentBottom.width
            val direction = if (stack) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
            if (commentBottom.orientation != direction) {
                commentBottom.orientation = direction
                commentExpandToggle.updateLayoutParams<LinearLayout.LayoutParams> {
                    width = if (stack) LinearLayout.LayoutParams.MATCH_PARENT else 0
                    weight = if (stack) 0f else 1f
                }
            }
        }

        fun bind(item: EpisodeComment) {
            bindAvatar(item.avatarUrl)
            binding.commentAuthor.text = item.author
            val open = item.id in expanded
            val hasText = item.content.isNotBlank()
            binding.commentBody.visibility = if (hasText) View.VISIBLE else View.GONE
            if (hasText) {
                binding.commentBody.maxLines = if (open) Int.MAX_VALUE else COLLAPSED_LINES
                // 贴图边长跟 commentBody 当前字号走（含显示缩放）；分集评论与剧评共用本 Adapter。
                binding.commentBody.text =
                    CommentEmoji.spannable(binding.commentBody, item.content)
                val toggleExpand = View.OnClickListener {
                    val pos = bindingAdapterPosition
                    if (pos == RecyclerView.NO_POSITION || binding.commentExpandToggle.visibility != View.VISIBLE) return@OnClickListener
                    if (item.id in expanded) expanded.remove(item.id) else expanded.add(item.id)
                    notifyItemChanged(pos)
                }
                binding.commentBody.setOnClickListener(toggleExpand)
                binding.commentExpandToggle.setOnClickListener(toggleExpand)
                binding.commentBody.tag = item.id
                if (open) {
                    binding.commentExpandToggle.visibility = View.VISIBLE
                    binding.commentExpandToggle.text =
                        binding.root.context.getString(R.string.comment_collapse)
                } else {
                    binding.commentExpandToggle.visibility = View.INVISIBLE
                    binding.commentExpandToggle.text =
                        binding.root.context.getString(R.string.comment_expand)
                    binding.commentBody.post {
                        if (binding.commentBody.tag != item.id) return@post
                        val layout = binding.commentBody.layout ?: return@post
                        val lines = layout.lineCount
                        val ellipsized = lines > 0 && (
                            lines > COLLAPSED_LINES ||
                                layout.getEllipsisCount(lines - 1) > 0
                            )
                        binding.commentExpandToggle.visibility =
                            if (ellipsized) View.VISIBLE else View.INVISIBLE
                        fitActions()
                    }
                }
            } else {
                binding.commentBody.tag = null
                binding.commentBody.setOnClickListener(null)
                binding.commentExpandToggle.setOnClickListener(null)
                binding.commentExpandToggle.visibility = View.INVISIBLE
            }
            bindSticker(item.stickers.firstOrNull())
            bindImages(item.images)
            val day = RelativeCommentTime.formatMonthDay(item.createdEpochSec)
                .ifBlank { RelativeCommentTime.format(item.createdEpochSec, nowMs) }
            binding.commentMeta.text = day
            if (diggActionsEnabled) {
                binding.commentActions.visibility = View.VISIBLE
                val compactDigg = CommentUiFormat.formatCount(item.diggCount)
                binding.commentDigg.text =
                    compactDigg.ifEmpty {
                        binding.root.context.getString(R.string.comment_like)
                    }
                val active = ContextCompat.getColor(binding.root.context, R.color.accent)
                val idle = ContextCompat.getColor(binding.root.context, R.color.text_secondary)
                binding.commentLikeHit.isSelected = item.userDigged
                binding.commentDislikeHit.isSelected = item.userDisliked
                binding.commentLikeHit.contentDescription = if (item.userDigged) {
                    binding.root.context.getString(R.string.menu_unlike)
                } else binding.root.context.getString(R.string.comment_like)
                binding.commentLikeIcon.setColorFilter(if (item.userDigged) active else idle)
                binding.commentDigg.setTextColor(if (item.userDigged) active else idle)
                binding.commentDislikeIcon.setColorFilter(if (item.userDisliked) active else idle)
                val likeHandler = onLikeClick
                if (likeHandler != null) {
                    binding.commentLikeHit.setOnClickListener { likeHandler(item) }
                } else {
                    binding.commentLikeHit.setOnClickListener(null)
                }
                val dislikeHandler = onDislikeClick
                if (dislikeHandler != null) {
                    binding.commentDislikeHit.setOnClickListener { dislikeHandler(item) }
                } else {
                    binding.commentDislikeHit.setOnClickListener(null)
                }
            } else {
                binding.commentActions.visibility = View.GONE
                binding.commentLikeHit.setOnClickListener(null)
                binding.commentDislikeHit.setOnClickListener(null)
            }
            fitActions()
        }

        private fun bindAvatar(url: String) {
            val display = CoverUrls.normalize(url).ifBlank { null }
            if (display == null) {
                binding.commentAvatar.dispose()
                binding.commentAvatar.setImageResource(R.drawable.ic_watch_avatar)
                return
            }
            binding.commentAvatar.load(display) {
                size(AVATAR_PX, AVATAR_PX)
                crossfade(false)
                placeholder(R.drawable.ic_watch_avatar)
                error(R.drawable.ic_watch_avatar)
                transformations(CircleCropTransformation())
            }
        }

        private fun bindSticker(sticker: EpisodeCommentImage?) {
            val view = binding.commentSticker
            if (sticker == null) {
                view.tag = null
                view.dispose()
                view.visibility = View.GONE
                view.setOnClickListener(null)
                return
            }
            view.visibility = View.VISIBLE
            loadWithFallback(
                view = view,
                urls = CoverUrls.candidates(sticker.thumbUrl, sticker.fullUrl),
                widthPx = STICKER_W_PX,
                heightPx = STICKER_H_PX,
            )
            view.setOnClickListener { onImageClick(sticker) }
        }

        private fun bindImages(images: List<EpisodeCommentImage>) {
            val row = binding.commentImages
            val scroll = binding.commentImagesScroll
            scroll.scrollTo(0, 0)
            row.removeAllViews()
            if (images.isEmpty()) {
                scroll.visibility = View.GONE
                return
            }
            scroll.visibility = View.VISIBLE
            val density = row.resources.displayMetrics.density
            val sizePx = (THUMB_DP * density).toInt()
            val gapPx = (4f * density).toInt()
            val inflater = LayoutInflater.from(row.context)
            for ((index, image) in images.withIndex()) {
                val thumb =
                    inflater.inflate(R.layout.item_comment_image_thumb, row, false) as ImageView
                val lp = LinearLayout.LayoutParams(sizePx, sizePx)
                if (index > 0) lp.marginStart = gapPx
                thumb.layoutParams = lp
                thumb.clipToOutline = true
                thumb.contentDescription = row.context.getString(R.string.cd_comment_image)
                loadWithFallback(
                    view = thumb,
                    urls = CoverUrls.candidates(image.thumbUrl, image.fullUrl),
                    widthPx = sizePx,
                    heightPx = sizePx,
                )
                thumb.setOnClickListener { onImageClick(image) }
                row.addView(thumb)
            }
        }

        private fun loadWithFallback(
            view: ImageView,
            urls: List<String>,
            widthPx: Int,
            heightPx: Int,
            index: Int = 0,
        ) {
            val url = urls.getOrNull(index)
            if (index == 0) view.tag = urls
            if (url == null) {
                view.setImageResource(R.drawable.bg_cover_failed)
                return
            }
            view.load(url) {
                size(widthPx, heightPx)
                // 已缓存的大图可以直接作为缩略图，避免离线时因尺寸不同又请求网络。
                precision(Precision.INEXACT)
                crossfade(false)
                placeholder(R.drawable.bg_cover_placeholder)
                error(R.drawable.bg_cover_failed)
                listener(
                    onError = { _, _ ->
                        if (index + 1 < urls.size) {
                            view.post {
                                if (view.tag === urls) loadWithFallback(view, urls, widthPx, heightPx, index + 1)
                            }
                        }
                    },
                )
            }
        }
    }

    companion object {
        private const val VIEW_TYPE_COMMENT = 0
        private const val VIEW_TYPE_FOOTER = 1
        private const val COLLAPSED_LINES = 5
        private const val THUMB_DP = 56f
        private const val AVATAR_PX = 84
        private const val STICKER_W_PX = 288
        private const val STICKER_H_PX = 216
    }
}
