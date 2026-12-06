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
import com.hongguo.watch.data.AppContainer
import com.hongguo.watch.data.AppUpdateSession
import com.hongguo.watch.data.UpdateApkInstaller
import com.hongguo.watch.data.UpdateChecker
import com.hongguo.watch.data.UpdateMirrorPolicy
import com.hongguo.watch.player.PlayerDiagLog
import com.hongguo.watch.ui.WatchDisplaySettings
import com.hongguo.watch.upstream.MetaSecPlayback
import com.hongguo.watch.upstream.VendorConstants
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

class HongguoWatchApp : Application(), ImageLoaderFactory {
    lateinit var container: AppContainer
        private set
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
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
        logAbiPackaging()
        // 诊断本机落盘：杀进程后仍可上传近期播放日志；未捕获异常同步写入 app_crash
        PlayerDiagLog.initialize(this)
        PlayerDiagLog.installCrashCapture(this)
        container = AppContainer(this)
        MetaSecPlayback.bindApp(this)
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
    }

    override fun newImageLoader(): ImageLoader {
        val budgets = imageCacheBudgets()
        // 封面 CDN 常校验 Referer；手表 ROM 对无头请求更苛刻。
        // 不主动要 AVIF：部分 MTK 7.x ROM 解码器会原生崩溃。
        val imageHttp = OkHttpClient.Builder()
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
        // OWW261 等 memClass≈128 原先落到 12MB，低堆封面缓存过大易顶爆
        val memoryBytes = when {
            lowRam -> 4 * 1024 * 1024
            memoryClassMb <= 96 -> 6 * 1024 * 1024
            memoryClassMb <= 128 -> 6 * 1024 * 1024
            memoryClassMb <= 192 -> 8 * 1024 * 1024
            else -> 12 * 1024 * 1024
        }
        val diskBytes = when {
            lowRam || memoryClassMb <= 128 -> 20L * 1024 * 1024
            else -> 40L * 1024 * 1024
        }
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
