package com.hongguo.watch.ui

import android.content.Context
import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.hongguo.watch.HongguoWatchApp
import com.hongguo.watch.data.cache.OfflineDownloadService
import kotlinx.coroutines.launch

abstract class WatchDisplayActivity : AppCompatActivity() {
    private lateinit var appliedDisplay: WatchDisplaySettings
    protected open val useCustomDisplaySize: Boolean = true
    protected open val useSafeControls: Boolean = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val container = (application as HongguoWatchApp).container
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.RESUMED) {
                container.downloadDemand.collect { (_, needed) ->
                    if (needed) OfflineDownloadService.startWhileVisible(this@WatchDisplayActivity)
                }
            }
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && !isFinishing && !isDestroyed && WatchUi.isCompactWatch(this)) {
            WatchUi.restoreImmersiveOnFocus(window)
        }
    }

    override fun attachBaseContext(newBase: Context) {
        appliedDisplay = WatchDisplaySettings.load(newBase)
        val context = when {
            !useCustomDisplaySize -> newBase
            // 显示设置本身始终可操作，避免用户把其他页面调得过大后无法调回。
            useSafeControls -> WatchDisplaySettings(shape = appliedDisplay.shape).withDisplayResources(newBase)
            else -> appliedDisplay.withDisplayResources(newBase)
        }
        super.attachBaseContext(context)
    }

    protected fun recreateForDisplaySizeChange(): Boolean {
        val current = WatchDisplaySettings.load(this)
        if (current.scaleMode == appliedDisplay.scaleMode &&
            current.scalePercent == appliedDisplay.scalePercent &&
            current.textPercent == appliedDisplay.textPercent &&
            current.shape == appliedDisplay.shape
        ) return false
        recreate()
        return true
    }
}
