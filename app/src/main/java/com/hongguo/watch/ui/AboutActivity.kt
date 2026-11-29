// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.ui

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import com.hongguo.watch.BuildConfig
import com.hongguo.watch.R
import com.hongguo.watch.data.UpdateChecker
import com.hongguo.watch.databinding.ActivityAboutBinding

/** 简洁关于页：应用名、版本、GitHub 更新日志入口。 */
class AboutActivity : WatchDisplayActivity() {
    private lateinit var binding: ActivityAboutBinding

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityAboutBinding.inflate(layoutInflater)
        setContentView(binding.root)
        if (WatchUi.isCompactWatch(this)) WatchUi.applyImmersive(this)
        WatchUi.applySafePadding(binding.aboutRoot, topChrome = binding.aboutToolbar)
        WatchToolbarClock(this, binding.toolbarClock)

        binding.backButton.setOnClickListener { finish() }
        binding.aboutVersion.text = getString(
            R.string.about_version_line,
            BuildConfig.VERSION_NAME,
            BuildConfig.VERSION_CODE,
        )
        binding.releaseNotesButton.setOnClickListener {
            openUrl(UpdateChecker.releasesPageUrl())
        }
        binding.releaseHistoryButton.setOnClickListener {
            openUrl(RELEASES_LIST_URL)
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && WatchUi.isCompactWatch(this)) WatchUi.applyImmersive(this)
    }

    override fun onResume() {
        super.onResume()
        if (recreateForDisplaySizeChange()) return
        if (WatchUi.isCompactWatch(this)) WatchUi.applyImmersive(this)
        WatchUi.applySafePadding(binding.aboutRoot, topChrome = binding.aboutToolbar)
    }

    private fun openUrl(url: String) {
        runCatching {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        }.onFailure {
            Toast.makeText(this, R.string.error_generic, Toast.LENGTH_SHORT).show()
        }
    }

    companion object {
        private const val RELEASES_LIST_URL =
            "https://github.com/jiabenguiyin/hongguo-watch/releases"
    }
}
