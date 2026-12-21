package com.hongguo.watch

import android.app.ActivityManager
import android.app.Application
import android.os.Build
import android.util.Log
import coil.ImageLoader
import coil.ImageLoaderFactory
import coil.disk.DiskCache
import coil.memory.MemoryCache
import coil.request.CachePolicy
import com.hongguo.watch.data.ActiveHeartbeatTracker
import com.hongguo.watch.data.AppContainer
import com.hongguo.watch.data.AppNoticeSession
import com.hongguo.watch.data.AppUpdateSession
import com.hongguo.watch.data.SharedHttpClients
import com.hongguo.watch.data.UpdateApkInstaller
import com.hongguo.watch.data.UpdateChecker
import com.hongguo.watch.data.UpdateMirrorPolicy
import com.hongguo.watch.data.cache.downloadConnectivity
import com.hongguo.watch.player.PlayerDiagLog
import com.hongguo.watch.ui.SplashGate
import com.hongguo.watch.ui.WatchDisplaySettings
import com.hongguo.watch.upstream.MetaSecPlayback
import com.hongguo.watch.upstream.VendorConstants
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit

class HongguoWatchApp : Application(), ImageLoaderFactory {
    lateinit var container: AppContainer
        private set
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    internal val notices by lazy { AppNoticeSession(appScope) }
    internal val appUpdates = AppUpdateSession(appScope) {
        withContext(Dispatchers.IO) {
            val preference = container.settings.updateMirrorPreferenceNow()
            val apiUrls = UpdateMirrorPolicy.apiCandidateUrls(
                preference = preference,
                officialApi = UpdateChecker.latestApiUrl(),
            )
            UpdateChecker.check(apiUrls = apiUrls)
        }
    }

    override fun onCreate() {
        super.onCreate()
        // 冷启动门闩：仅本进程首次 Splash 展示开屏；热启动不闪。
        SplashGate.onApplicationCreated()
        logAbiPackaging()
        // 诊断本机落盘：杀进程后仍可上传近期播放日志
        PlayerDiagLog.initialize(this)
        container = AppContainer(this)
        ActiveHeartbeatTracker(this, appScope, container.settings.analyticsEnabled).start()
        MetaSecPlayback.bindApp(this)
        container.downloads.start(
            appScope, downloadConnectivity(this, container.settings.wifiOnly), container.parallelDownloadsAllowed,
        )
        // 覆盖安装后冷启动：扫 files/external/cache 下残留更新包（含 .part）
        appScope.launch(Dispatchers.IO) {
            runCatching { UpdateApkInstaller.cleanupOnAppStart(this@HongguoWatchApp) }
                .onFailure { Log.w("UpdateApk", "cold-start cleanup: ${it.message}") }
        }
        appScope.launch {
            WatchDisplaySettings.migrateShape(this@HongguoWatchApp, container.settings.roundAdaptOverrideNow())
        }
        // Reflect experimental MetaSec preference without loading the .so until first use.
        appScope.launch(Dispatchers.IO) {
            runCatching {
                MetaSecPlayback.setExperimentalEnabled(container.settings.metasecExperimental.first())
            }
        }
        // 新剧预约上线提醒：仅按本地追踪状态对齐 JobScheduler（0 预约不挂后台 Job），
        // 首次网络检查交由 MainActivity.onResume 在冷却期内按需触发，避免冷启动重复并发拉取。
        appScope.launch(Dispatchers.IO) {
            runCatching {
                container.reservationMonitor.syncSchedule()
            }.onFailure { Log.w("ReservationCheck", "startup sync: ${it.message}") }
        }
    }

    override fun newImageLoader(): ImageLoader {
        val budgets = imageCacheBudgets()
        // 封面 CDN 常校验 Referer；手表 ROM 对无头请求更苛刻。
        // 不主动要 AVIF：部分 MTK 7.x ROM 解码器会原生崩溃。
        val imageHttp = SharedHttpClients.newBuilder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(12, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .addInterceptor { chain ->
                val host = chain.request().url.host
                // 剧封 CDN 常校验 Referer；账号头像多在 passport/byteacctimg 等域，带 Referer 易 403。
                val builder = chain.request().newBuilder()
                    .header("User-Agent", VendorConstants.VIDEO_UA)
                    .header("Accept", "image/webp,image/*,*/*;q=0.8")
                if (COVER_REFERER_HOST.containsMatchIn(host)) {
                    builder.header("Referer", "https://novel.snssdk.com/")
                }
                chain.proceed(builder.build())
            }
            .build()
        return ImageLoader.Builder(this)
            .okHttpClient(imageHttp)
            .memoryCache {
                MemoryCache.Builder(this)
                    .maxSizeBytes(budgets.memoryBytes)
                    .build()
            }
            .diskCache {
                DiskCache.Builder()
                    .directory(cacheDir.resolve("coil_disk"))
                    .maxSizeBytes(budgets.diskBytes)
                    .build()
            }
            .respectCacheHeaders(false)
            .diskCachePolicy(CachePolicy.ENABLED)
            .crossfade(false)
            .build()
    }

    private data class ImageCacheBudgets(val memoryBytes: Int, val diskBytes: Long)

    private fun imageCacheBudgets(): ImageCacheBudgets {
        val am = getSystemService(ActivityManager::class.java)
        val memoryClassMb = am?.memoryClass ?: 64
        val lowRam = am?.isLowRamDevice == true || memoryClassMb <= 64
        val memoryBytes = when {
            lowRam -> 4 * 1024 * 1024
            memoryClassMb <= 96 -> 8 * 1024 * 1024
            else -> 12 * 1024 * 1024
        }
        val diskBytes = if (lowRam) 20L * 1024 * 1024 else 40L * 1024 * 1024
        return ImageCacheBudgets(memoryBytes, diskBytes)
    }

    /** 诊断：确认进程 ABI 与 nativeLibraryDir，便于查合包在低端 ROM 上的解包问题。 */
    private fun logAbiPackaging() {
        runCatching {
            val dir = applicationInfo.nativeLibraryDir.orEmpty()
            val so = java.io.File(dir).list()?.sorted().orEmpty()
            Log.i(
                "NativeAbi",
                "sdk=${Build.VERSION.SDK_INT} abis=${Build.SUPPORTED_ABIS.joinToString()} " +
                    "nativeDir=$dir so=${so.joinToString()}",
            )
        }
    }

    companion object {
        /** 仅这些封面域需要 Referer；头像等其它 HTTPS 图不加。 */
        private val COVER_REFERER_HOST = Regex(
            """(^|\.)(fqnovelpic\.com|byteimg\.com|pstatp\.com)$""",
            RegexOption.IGNORE_CASE,
        )
    }
}
