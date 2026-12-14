package com.hongguo.watch.ui

import android.content.Context
import androidx.appcompat.app.AppCompatActivity

abstract class WatchDisplayActivity : AppCompatActivity() {
    private lateinit var appliedDisplay: WatchDisplaySettings
    protected open val useCustomDisplaySize: Boolean = true
    protected open val useSafeControls: Boolean = false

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
