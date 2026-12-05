package com.hongguo.watch.ui

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.hongguo.watch.databinding.ItemEpisodeCommentBinding
import com.hongguo.watch.upstream.EpisodeComment
import com.hongguo.watch.upstream.RelativeCommentTime

/**
 * 分集评论只读列表：昵称 + 正文 + 相对时间；点正文本地展开/收起，无回复链。
 */
class EpisodeCommentAdapter : RecyclerView.Adapter<EpisodeCommentAdapter.Holder>() {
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
            binding.commentBody.maxLines = if (open) Int.MAX_VALUE else COLLAPSED_LINES
            binding.commentBody.text = item.content
            binding.commentBody.setOnClickListener {
                if (item.id in expanded) expanded.remove(item.id) else expanded.add(item.id)
                notifyItemChanged(bindingAdapterPosition)
            }
        }
    }

    companion object {
        private const val COLLAPSED_LINES = 5
    }
}
