package com.hongguo.watch.diag

import android.app.Application

class DiagToolApp : Application() {
    override fun onCreate() {
        super.onCreate()
        CrashCapture.install(this)
    }
}
