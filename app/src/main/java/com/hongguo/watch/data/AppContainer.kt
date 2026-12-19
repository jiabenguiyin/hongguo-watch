package com.hongguo.watch.data

import android.content.Context
import android.media.MediaMetadataRetriever
import com.hongguo.watch.BuildConfig
import com.hongguo.watch.data.cache.DanmakuCacheStore
import com.hongguo.watch.data.cache.OfflineDanmakuManager
import com.hongguo.watch.data.cache.VideoCacheManager
import com.hongguo.watch.data.cache.offlineQueue
import com.hongguo.watch.data.db.AppDatabase
import com.hongguo.watch.data.redfruit.RedfruitAccountManager
import com.hongguo.watch.data.sync.AccountSyncManager
import com.hongguo.watch.data.sync.SyncTransport
import java.io.File

class AppContainer(context: Context) {
    private val appContext = context.applicationContext
    private val guestLibrary = LocalLibrary(AppDatabase.create(appContext))
    internal val accountSync = AccountSyncManager(appContext, guestLibrary, SyncTransport(BuildConfig.SYNC_URL))
    internal val redfruitAccount = RedfruitAccountManager(appContext, accountSync::library)
    val settings = SettingsStore(appContext)
    val timeLock = TimeLockStore(appContext)
    val chaseUpdates = ChaseUpdateStore(appContext)
    /** 首页分类最近一次成功结果；冷启动先画再刷。 */
    val homeFeedCache = HomeFeedCache(appContext)
    /** 离线弹幕磁盘存储；与视频缓存联动清理。 */
    val danmakuCache = DanmakuCacheStore(appContext)
    /** 预算按本机存储动态计算，见 [com.hongguo.watch.data.cache.VideoCacheBudget]。 */
    val videoCache = VideoCacheManager(
        context = appContext,
        onEpisodeRemoved = { seriesId, episodeId -> danmakuCache.remove(seriesId, episodeId) },
        onSeriesRemoved = { seriesId -> danmakuCache.removeSeries(seriesId) },
        onAllCleared = { danmakuCache.clearAll() },
    )
    val repository = ContentRepository(
        appSource = AppSourceClient(
            context = appContext,
            commentListAuthProvider = {
                redfruitAccount.commentListAuthOrNull()?.let { it.cookieHeader to it.token }
            },
        ),
        currentLibrary = {
            if (redfruitAccount.isLoggedIn()) redfruitAccount.library() else accountSync.library()
        },
        settings = settings,
        onProgressSaved = redfruitAccount::recordProgress,
        onFavoriteChanged = redfruitAccount::recordFavoriteChange,
        onHistoryDeleted = redfruitAccount::recordHistoryDeleted,
        onHistoryCleared = redfruitAccount::recordHistoryCleared,
    )
    val offlineDanmaku = OfflineDanmakuManager(
        store = danmakuCache,
        fetchWindow = { seriesId, episodeId, startMs, durationMs ->
            repository.danmakuWindow(
                seriesId = seriesId,
                episodeId = episodeId,
                startMs = startMs,
                durationMs = durationMs,
                cursor = "",
            )
        },
        clearUpstreamCache = { repository.clearDanmakuCache() },
        durationHintProvider = { seriesId, episodeId ->
            probeLocalVideoDurationMs(seriesId, episodeId)
        },
    )

    internal val downloads = offlineQueue(appContext)
    internal val reservationMonitor = ReservationCheckCoordinator(
        context = appContext,
        redfruitAccount = redfruitAccount,
        repository = repository,
        settings = settings,
    )

    private fun probeLocalVideoDurationMs(seriesId: String, episodeId: String): Long? {
        val entry = videoCache.findReady(seriesId, episodeId) ?: return null
        val file = File(videoCache.rootDirectory(), entry.fileName)
        if (!file.isFile || file.length() <= 0L) return null
        val retriever = MediaMetadataRetriever()
        return runCatching {
            retriever.setDataSource(file.absolutePath)
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()
        }.getOrNull().also {
            runCatching { retriever.release() }
        }
    }
}
