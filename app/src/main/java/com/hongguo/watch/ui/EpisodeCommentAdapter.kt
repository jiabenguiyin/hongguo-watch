package com.hongguo.watch.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import androidx.recyclerview.widget.RecyclerView
import coil.load
import com.hongguo.watch.R
import com.hongguo.watch.data.CoverUrls
import com.hongguo.watch.databinding.ItemEpisodeCommentBinding
import com.hongguo.watch.upstream.EpisodeComment
import com.hongguo.watch.upstream.EpisodeCommentImage
import com.hongguo.watch.upstream.RelativeCommentTime

/**
 * 分集评论只读列表：昵称 + 正文 + 相对时间 + 可选附图缩略图。
 * 点正文本地展开/收起；点附图回调看原图；无回复链。
 */
class EpisodeCommentAdapter(
    private val onImageClick: (EpisodeCommentImage) -> Unit = {},
) : RecyclerView.Adapter<EpisodeCommentAdapter.Holder>() {
    private val items = mutableListOf<EpisodeComment>()
    private val expanded = mutableSetOf<String>()
    private var nowMs: Long = System.currentTimeMillis()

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
            binding.commentAuthor.text = item.author
            binding.commentTime.text = RelativeCommentTime.format(item.createdEpochSec, nowMs)
            val open = item.id in expanded
            val hasText = item.content.isNotBlank()
            binding.commentBody.visibility = if (hasText) View.VISIBLE else View.GONE
            if (hasText) {
                binding.commentBody.maxLines = if (open) Int.MAX_VALUE else COLLAPSED_LINES
                binding.commentBody.text = item.content
                binding.commentBody.setOnClickListener {
                    if (item.id in expanded) expanded.remove(item.id) else expanded.add(item.id)
                    notifyItemChanged(bindingAdapterPosition)
                }
            } else {
                binding.commentBody.setOnClickListener(null)
            }
            bindImages(item.images)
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
                val thumb = inflater.inflate(R.layout.item_comment_image_thumb, row, false) as ImageView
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
        private const val THUMB_DP = 56f
    }
}
