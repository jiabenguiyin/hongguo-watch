// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.ui

import android.content.Intent
import android.os.Bundle
import com.hongguo.watch.BuildConfig
import com.hongguo.watch.R
import com.hongguo.watch.databinding.ActivityAboutBinding

/**
 * 微信式「功能介绍」：应用内滚动展示版本与功能要点；
 * 更新说明 / 历史版本均在应用内打开，不跳系统浏览器。
 */
class AboutActivity : WatchDisplayActivity() {
    private lateinit var binding: ActivityAboutBinding

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityAboutBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.aboutScroll.useRoundScroll(binding.root, cards = true)
        if (WatchUi.isCompactWatch(this)) WatchUi.applyImmersive(this)
        WatchUi.applySafePadding(
            binding.aboutRoot, topChrome = binding.aboutToolbar,
            roundScrollBodies = listOf(binding.aboutScroll),
        )
        WatchToolbarClock(this, binding.toolbarClock)
        if (WatchUi.useRoundLayout(this)) binding.toolbarClock.visibility = android.view.View.GONE

        binding.backButton.setOnClickListener { finish() }
        binding.aboutVersion.text = getString(
            R.string.about_version_line,
            BuildConfig.VERSION_NAME,
            BuildConfig.VERSION_CODE,
        )
        binding.releaseNotesButton.setOnClickListener {
            startActivity(Intent(this, ReleaseNotesActivity::class.java))
        }
        binding.releaseHistoryButton.setOnClickListener {
            startActivity(Intent(this, ReleaseHistoryActivity::class.java))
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
        WatchUi.applySafePadding(
            binding.aboutRoot, topChrome = binding.aboutToolbar,
            roundScrollBodies = listOf(binding.aboutScroll),
        )
    }
}
