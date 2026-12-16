// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.ui

import android.content.Intent
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.RecyclerView
import com.hongguo.watch.HongguoWatchApp
import com.hongguo.watch.R
import com.hongguo.watch.data.UpdateChecker
import com.hongguo.watch.data.UpdateMirrorPolicy
import com.hongguo.watch.databinding.ActivityReleaseHistoryBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** 应用内历史版本列表；点开后在 [ReleaseNotesActivity] 展示说明，不跳系统浏览器。 */
class ReleaseHistoryActivity : WatchDisplayActivity() {
    private lateinit var binding: ActivityReleaseHistoryBinding
    private val adapter = ReleaseHistoryAdapter { release ->
        startActivity(
            Intent(this, ReleaseNotesActivity::class.java).apply {
                putExtra(
                    ReleaseNotesActivity.EXTRA_TITLE,
                    ReleaseNotesFormatter.title(release.releaseName).ifBlank {
                        getString(R.string.about_release_notes_version, release.versionName)
                    },
                )
                putExtra(ReleaseNotesActivity.EXTRA_BODY, release.body)
            },
        )
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityReleaseHistoryBinding.inflate(layoutInflater)
        setContentView(binding.root)
        if (WatchUi.isCompactWatch(this)) WatchUi.applyImmersive(this)
        WatchUi.applySafePadding(
            binding.releaseHistoryRoot, topChrome = binding.releaseHistoryToolbar,
            scrollBodies = listOf(binding.releaseHistoryList),
        )
        WatchToolbarClock(this, binding.toolbarClock)

        binding.backButton.setOnClickListener { finish() }
        binding.releaseHistoryList.layoutManager = watchListLayout(binding.root)
        binding.releaseHistoryList.enableRectangularMotion()
        if (WatchUi.useRoundLayout(this)) binding.releaseHistoryList.itemAnimator = null
        binding.releaseHistoryList.adapter = adapter
        binding.releaseHistoryEmpty.setOnClickListener { loadReleases() }
        loadReleases()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && WatchUi.isCompactWatch(this)) WatchUi.applyImmersive(this)
    }

    override fun onResume() {
        super.onResume()
        if (recreateForDisplaySizeChange()) return
        if (WatchUi.isCompactWatch(this)) WatchUi.applyImmersive(this)
        WatchUi.applySafePadding(
            binding.releaseHistoryRoot, topChrome = binding.releaseHistoryToolbar,
            scrollBodies = listOf(binding.releaseHistoryList),
        )
    }

    private fun loadReleases() {
        binding.releaseHistoryProgress.visibility = View.VISIBLE
        binding.releaseHistoryEmpty.visibility = View.GONE
        lifecycleScope.launch {
            val result = runCatching {
                withContext(Dispatchers.IO) {
                    val preference =
                        (application as HongguoWatchApp).container.settings.updateMirrorPreferenceNow()
                    val apiUrls = UpdateMirrorPolicy.apiCandidateUrls(
                        preference = preference,
                        officialApi = UpdateChecker.releasesListApiUrl(),
                    )
                    UpdateChecker.listReleases(apiUrls = apiUrls)
                }
            }
            binding.releaseHistoryProgress.visibility = View.GONE
            result.onSuccess { releases ->
                adapter.submit(releases)
                if (releases.isEmpty()) {
                    binding.releaseHistoryEmpty.visibility = View.VISIBLE
                    binding.releaseHistoryEmpty.text = getString(R.string.about_notes_empty)
                } else {
                    binding.releaseHistoryEmpty.visibility = View.GONE
                }
            }.onFailure { failure ->
                if (failure is kotlinx.coroutines.CancellationException) throw failure
                adapter.submit(emptyList())
                binding.releaseHistoryEmpty.visibility = View.VISIBLE
                binding.releaseHistoryEmpty.text = getString(R.string.menu_release_retry)
            }
        }
    }

    private class ReleaseHistoryAdapter(
        private val onClick: (UpdateChecker.ReleaseSummary) -> Unit,
    ) : RecyclerView.Adapter<ReleaseHistoryAdapter.Holder>() {
        private var rows: List<UpdateChecker.ReleaseSummary> = emptyList()

        fun submit(items: List<UpdateChecker.ReleaseSummary>) {
            rows = items
            notifyDataSetChanged()
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val view = LayoutInflater.from(parent.context)
                .inflate(R.layout.item_release_history, parent, false)
            return Holder(view)
        }

        override fun onBindViewHolder(holder: Holder, position: Int) {
            holder.bind(rows[position], onClick)
        }

        override fun getItemCount(): Int = rows.size

        class Holder(itemView: View) : RecyclerView.ViewHolder(itemView) {
            private val title: TextView = itemView.findViewById(R.id.releaseTitle)
            private val meta: TextView = itemView.findViewById(R.id.releaseMeta)

            fun bind(
                release: UpdateChecker.ReleaseSummary,
                onClick: (UpdateChecker.ReleaseSummary) -> Unit,
            ) {
                title.text = ReleaseNotesFormatter.title(release.releaseName).ifBlank { release.tagName }
                meta.text = formatPublishedAt(release.publishedAt).ifBlank {
                    release.tagName
                }
                itemView.setOnClickListener { onClick(release) }
            }

            /** 取发布日 YYYY-MM-DD；解析失败则原样截短。 */
            private fun formatPublishedAt(raw: String): String {
                val trimmed = raw.trim()
                if (trimmed.length >= 10 && trimmed[4] == '-' && trimmed[7] == '-') {
                    return trimmed.substring(0, 10)
                }
                return trimmed.take(16)
            }
        }
    }
}
