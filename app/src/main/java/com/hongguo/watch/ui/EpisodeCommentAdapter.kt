package com.hongguo.watch.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import androidx.recyclerview.widget.RecyclerView
import coil.load
import coil.transform.CircleCropTransformation
import com.hongguo.watch.R
import com.hongguo.watch.data.CoverUrls
import com.hongguo.watch.databinding.ItemEpisodeCommentBinding
import com.hongguo.watch.upstream.EpisodeComment
import com.hongguo.watch.upstream.EpisodeCommentImage
import com.hongguo.watch.upstream.RelativeCommentTime

/**
 * 分集评论只读列表（靠拢官方排版）：
 * 头像 | 昵称 / 正文(短码→官方贴图) / 贴纸图 / 附图 / 日期 |（登录后）点赞展示。
 * 未登录不展示赞/踩；不展示「回复」；点附图可看原图。
 */
class EpisodeCommentAdapter(
    private val onImageClick: (EpisodeCommentImage) -> Unit = {},
    /** 点赞需登录才展示；未登录整块赞/踩隐藏。 */
    private var showDiggActions: Boolean = false,
) : RecyclerView.Adapter<EpisodeCommentAdapter.Holder>() {
    private val items = mutableListOf<EpisodeComment>()
    private val expanded = mutableSetOf<String>()
    private var nowMs: Long = System.currentTimeMillis()

    fun setShowDiggActions(show: Boolean) {
        if (showDiggActions == show) return
        showDiggActions = show
        if (items.isNotEmpty()) notifyItemRangeChanged(0, items.size)
    }

    fun submit(comments: List<EpisodeComment>, append: Boolean = false) {
        if (!append) {
            items.clear()
            expanded.clear()
        }
        if (append) {
            val seen = items.mapTo(HashSet()) { it.id }
            val fresh = comments.filter { seen.add(it.id) }
            if (fresh.isEmpty()) return
            val start = items.size
            items += fresh
            notifyItemRangeInserted(start, fresh.size)
        } else {
            items += comments
            notifyDataSetChanged()
        }
    }

    fun clear() {
        items.clear()
        expanded.clear()
        notifyDataSetChanged()
    }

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

    override fun getItemCount(): Int = items.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val binding = ItemEpisodeCommentBinding.inflate(
            LayoutInflater.from(parent.context),
            parent,
            false,
        )
        return Holder(binding)
    }

    override fun onBindViewHolder(holder: Holder, position: Int) {
        holder.bind(items[position])
    }

    inner class Holder(
        private val binding: ItemEpisodeCommentBinding,
    ) : RecyclerView.ViewHolder(binding.root) {
        fun bind(item: EpisodeComment) {
            bindAvatar(item.avatarUrl)
            binding.commentAuthor.text = item.author
            val open = item.id in expanded
            val hasText = item.content.isNotBlank()
            binding.commentBody.visibility = if (hasText) View.VISIBLE else View.GONE
            if (hasText) {
                binding.commentBody.maxLines = if (open) Int.MAX_VALUE else COLLAPSED_LINES
                val emojiSize =
                    (binding.commentBody.textSize * 1.15f).toInt().coerceIn(EMOJI_MIN_PX, EMOJI_MAX_PX)
                binding.commentBody.text =
                    CommentEmoji.spannable(binding.root.context, item.content, emojiSize)
                binding.commentBody.setOnClickListener {
                    if (item.id in expanded) expanded.remove(item.id) else expanded.add(item.id)
                    notifyItemChanged(bindingAdapterPosition)
                }
            } else {
                binding.commentBody.setOnClickListener(null)
            }
            bindSticker(item.stickers.firstOrNull())
            bindImages(item.images)
            val day = RelativeCommentTime.formatMonthDay(item.createdEpochSec)
                .ifBlank { RelativeCommentTime.format(item.createdEpochSec, nowMs) }
            binding.commentMeta.text = day
            if (showDiggActions) {
                binding.commentActions.visibility = View.VISIBLE
                binding.commentDigg.text =
                    if (item.diggCount > 0) {
                        item.diggCount.toString()
                    } else {
                        binding.root.context.getString(R.string.comment_like)
                    }
            } else {
                binding.commentActions.visibility = View.GONE
            }
        }

        private fun bindAvatar(url: String) {
            val display = CoverUrls.normalize(url).ifBlank { null }
            if (display == null) {
                binding.commentAvatar.setImageResource(R.drawable.ic_brand_mark)
                return
            }
            binding.commentAvatar.load(display) {
                size(AVATAR_PX, AVATAR_PX)
                crossfade(false)
                placeholder(R.drawable.ic_brand_mark)
                error(R.drawable.ic_brand_mark)
                transformations(CircleCropTransformation())
            }
        }

        private fun bindSticker(sticker: EpisodeCommentImage?) {
            val view = binding.commentSticker
            if (sticker == null) {
                view.visibility = View.GONE
                view.setOnClickListener(null)
                return
            }
            view.visibility = View.VISIBLE
            val display =
                CoverUrls.normalize(sticker.thumbUrl)
                    .ifBlank { CoverUrls.normalize(sticker.fullUrl) }
                    .ifBlank { null }
            if (display == null) {
                view.setImageResource(R.drawable.bg_cover_placeholder)
            } else {
                view.load(display) {
                    size(STICKER_W_PX, STICKER_H_PX)
                    crossfade(false)
                    placeholder(R.drawable.bg_cover_placeholder)
                    error(R.drawable.bg_cover_failed)
                }
            }
            view.setOnClickListener { onImageClick(sticker) }
        }

        private fun bindImages(images: List<EpisodeCommentImage>) {
            val row = binding.commentImages
            val scroll = binding.commentImagesScroll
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
                thumb.contentDescription = row.context.getString(R.string.cd_comment_image)
                val display =
                    CoverUrls.normalize(image.thumbUrl)
                        .ifBlank { CoverUrls.normalize(image.fullUrl) }
                        .ifBlank { null }
                if (display == null) {
                    thumb.setImageResource(R.drawable.bg_cover_placeholder)
                } else {
                    thumb.load(display) {
                        size(sizePx, sizePx)
                        crossfade(false)
                        placeholder(R.drawable.bg_cover_placeholder)
                        error(R.drawable.bg_cover_failed)
                    }
                }
                thumb.setOnClickListener { onImageClick(image) }
                row.addView(thumb)
            }
        }
    }

    companion object {
        private const val COLLAPSED_LINES = 5
        private const val EMOJI_MIN_PX = 14
        private const val EMOJI_MAX_PX = 28
        private const val THUMB_DP = 56f
        private const val AVATAR_PX = 84
        private const val STICKER_W_PX = 288
        private const val STICKER_H_PX = 216
    }
}
