package com.hongguo.watch.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.hongguo.watch.databinding.ItemSeriesReviewBinding
import com.hongguo.watch.upstream.RelativeCommentTime
import com.hongguo.watch.upstream.SeriesReview

/** 详情剧评只读列表；点按正文展开/收起。 */
class SeriesReviewAdapter : RecyclerView.Adapter<SeriesReviewAdapter.Holder>() {
    private val items = mutableListOf<SeriesReview>()
    private val expanded = mutableSetOf<String>()
    private var nowMs: Long = System.currentTimeMillis()

    fun clear() {
        items.clear()
        expanded.clear()
        notifyDataSetChanged()
    }

    fun submit(reviews: List<SeriesReview>, append: Boolean = false) {
        if (!append) {
            items.clear()
            expanded.clear()
            nowMs = System.currentTimeMillis()
            items += reviews
            notifyDataSetChanged()
            return
        }
        val seen = items.map { it.id }.toMutableSet()
        val fresh = reviews.filter { seen.add(it.id) }
        if (fresh.isEmpty()) return
        val start = items.size
        items += fresh
        notifyItemRangeInserted(start, fresh.size)
    }

    override fun getItemCount(): Int = items.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val binding = ItemSeriesReviewBinding.inflate(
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
        private val binding: ItemSeriesReviewBinding,
    ) : RecyclerView.ViewHolder(binding.root) {
        fun bind(item: SeriesReview) {
            binding.reviewAuthor.text = item.author
            binding.reviewTime.text = RelativeCommentTime.format(item.createdEpochSec, nowMs)
            if (item.rating > 0.0) {
                binding.reviewRating.visibility = View.VISIBLE
                val label = if (item.rating == kotlin.math.floor(item.rating)) {
                    item.rating.toInt().toString()
                } else {
                    String.format("%.1f", item.rating)
                }
                binding.reviewRating.text = binding.root.context.getString(
                    com.hongguo.watch.R.string.detail_rating,
                    label,
                )
            } else {
                binding.reviewRating.visibility = View.GONE
            }
            val open = expanded.contains(item.id)
            binding.reviewBody.maxLines = if (open) Int.MAX_VALUE else COLLAPSED_LINES
            binding.reviewBody.text = item.content
            binding.reviewBody.setOnClickListener {
                if (expanded.contains(item.id)) expanded.remove(item.id) else expanded.add(item.id)
                notifyItemChanged(bindingAdapterPosition)
            }
        }
    }

    companion object {
        private const val COLLAPSED_LINES = 5
    }
}
