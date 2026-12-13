// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.data

import android.app.Activity
import android.app.Application
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import com.hongguo.watch.BuildConfig
import com.hongguo.watch.player.PlayerDiagLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

/**
 * 0.7.1+ 极轻匿名活跃心跳（仅在线人数 / DAU / MAU 统计）：
 * - 仅在前台有可见页面时运行，退后台立刻停止，零后台唤醒与保活；
 * - 保留随机 install_id，0.7.3 起附带可选设备摘要、版本、机型、屏幕形态、SDK 与主 ABI；
 * - 不含红果账号、手机号、Cookie、剧名或观看历史；失败静默忽略。
 */
internal class ActiveHeartbeatTracker(
    private val app: Application,
    private val scope: CoroutineScope,
    private val enabled: Flow<Boolean>,
    private val endpointUrl: String? = ActiveHeartbeatEndpoint.resolve(BuildConfig.ANALYTICS_URL),
) : Application.ActivityLifecycleCallbacks {
    // Resolve on the first enabled foreground send, never persist the raw value or the digest.
    private val deviceId: String? by lazy {
        AnalyticsDeviceId.derive(app.packageName) {
            Settings.Secure.getString(app.contentResolver, Settings.Secure.ANDROID_ID)
        }
    }
    private val http: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(6, TimeUnit.SECONDS)
            .writeTimeout(6, TimeUnit.SECONDS)
            .callTimeout(8, TimeUnit.SECONDS)
            .retryOnConnectionFailure(false)
            .followRedirects(false)
            .build()
    }
    private var startedActivities = 0
    private var heartbeatJob: Job? = null
    @Volatile
    private var lastSuccessElapsedMs = -MIN_FOREGROUND_INTERVAL_MS

    fun start() {
        if (endpointUrl.isNullOrBlank()) return
        app.registerActivityLifecycleCallbacks(this)
    }

    override fun onActivityStarted(activity: Activity) {
        val wasBackground = startedActivities == 0
        startedActivities++
        if (wasBackground) {
            beginForegroundLoop()
        }
    }

    override fun onActivityStopped(activity: Activity) {
        startedActivities = (startedActivities - 1).coerceAtLeast(0)
        if (startedActivities == 0) {
            heartbeatJob?.cancel()
            heartbeatJob = null
        }
    }

    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
    override fun onActivityResumed(activity: Activity) = Unit
    override fun onActivityPaused(activity: Activity) = Unit
    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
    override fun onActivityDestroyed(activity: Activity) = Unit

    private fun beginForegroundLoop() {
        val url = endpointUrl ?: return
        if (heartbeatJob?.isActive == true) return
        heartbeatJob = scope.launch(Dispatchers.IO) {
            enabled.catch { emit(false) }.distinctUntilChanged().collectLatest { allowed ->
                if (allowed) heartbeatLoop(url)
            }
        }
    }

    private suspend fun heartbeatLoop(url: String) {
        while (currentCoroutineContext().isActive) {
            val sinceLast = SystemClock.elapsedRealtime() - lastSuccessElapsedMs
            if (sinceLast < MIN_FOREGROUND_INTERVAL_MS) {
                delay((MIN_FOREGROUND_INTERVAL_MS - sinceLast).coerceAtLeast(1_000L))
                continue
            }
            if (sendOnce(url)) lastSuccessElapsedMs = SystemClock.elapsedRealtime()
            delay(HEARTBEAT_INTERVAL_MS)
        }
    }

    private suspend fun sendOnce(url: String): Boolean {
        val installId = PlayerDiagLog.installId().trim()
        if (installId.isEmpty()) return false
        val shape = if (app.resources.configuration.isScreenRound) "round" else "rect"
        val abi = Build.SUPPORTED_ABIS.firstOrNull().orEmpty().take(24)
        val model = ActiveHeartbeatEndpoint.formatDeviceModel(
            brand = Build.BRAND.orEmpty(),
            model = Build.MODEL.orEmpty(),
        )
        val payload = JSONObject()
            .put("install_id", installId)
            .put("version", BuildConfig.VERSION_NAME)
            .put("version_code", BuildConfig.VERSION_CODE)
            .put("shape", shape)
            .put("sdk", Build.VERSION.SDK_INT)
            .put("abi", abi)
            .put("model", model)
            .apply { deviceId?.let { put("analytics_device_id", it) } }
            .toString()
        val request = Request.Builder()
            .url(url.toHttpUrlOrNull() ?: return false)
            .header("User-Agent", "HongguoWatch/${BuildConfig.VERSION_NAME}")
            .header("Accept", "application/json")
            .post(payload.toRequestBody(JSON_MEDIA))
            .build()
        return suspendCancellableCoroutine { continuation ->
            val call = http.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) = continuation.resume(false)
                override fun onResponse(call: Call, response: Response) {
                    continuation.resume(response.use { it.isSuccessful })
                }
            })
        }
    }

    private companion object {
        const val MIN_FOREGROUND_INTERVAL_MS = 60_000L
        const val HEARTBEAT_INTERVAL_MS = 180_000L
        val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
    }
}
