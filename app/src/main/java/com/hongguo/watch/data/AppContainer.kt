package com.hongguo.watch.data

import android.content.Context
import com.hongguo.watch.data.cache.BookDownloadQueue
import com.hongguo.watch.data.cache.BookTaskStore
import com.hongguo.watch.data.cache.BookTask
import com.hongguo.watch.data.cache.BookProgress
import com.hongguo.watch.data.cache.DownloadStatus
import com.hongguo.watch.data.model.Audiobook
import com.hongguo.watch.data.reader.Novel
import kotlinx.coroutines.coroutineScope
import android.media.MediaMetadataRetriever
import com.hongguo.watch.BuildConfig
import com.hongguo.watch.audio.AudiobookPlaybackController
import com.hongguo.watch.data.audio.AudiobookCacheManager
import com.hongguo.watch.data.audio.AudiobookHistoryStore
import com.hongguo.watch.data.cache.CacheStorageManager
import com.hongguo.watch.data.cache.DanmakuCacheStore
import com.hongguo.watch.data.cache.OfflineDanmakuManager
import com.hongguo.watch.data.cache.VideoCacheManager
import com.hongguo.watch.data.cache.offlineQueue
import com.hongguo.watch.data.db.AppDatabase
import com.hongguo.watch.data.redfruit.RedfruitAccountManager
import com.hongguo.watch.data.sync.AccountSyncManager
import com.hongguo.watch.data.sync.SyncTransport
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import java.io.File

class AppContainer(context: Context) {
    private val appContext = context.applicationContext
    private val guestLibrary = LocalLibrary(AppDatabase.create(appContext))
    internal val accountSync = AccountSyncManager(appContext, guestLibrary, SyncTransport(BuildConfig.SYNC_URL))
    internal val redfruitAccount = RedfruitAccountManager(appContext, accountSync::library)
    internal val viewingInterests = ViewingInterestStore(appContext, redfruitAccount)
    internal val xiaoguoHistory by lazy { XiaoguoHistory(appContext) }
    internal val xiaoguo by lazy { repository.assistant(redfruitAccount) }
    val settings = SettingsStore(appContext)
    /** 远程接口清单；构造时先应用磁盘缓存，App 启动后再异步拉一次。 */
    internal val upstreamConfig = UpstreamConfigStore(appContext)
    internal val books by lazy {
        com.hongguo.watch.data.reader.BookShelf(File(appContext.noBackupFilesDir, "books"))
    }
    /** 在线小说私有加密离线缓存（不可导出，仅本程序断网可读）。 */
    internal val novelCache by lazy {
        com.hongguo.watch.data.reader.NovelOfflineCache.create(
            context = appContext,
            fetchDirectory = { book -> repository.novelDirectory(book) },
            fetchChapter = { bookId, itemId -> repository.novelChapter(bookId, itemId) },
        )
    }
    val timeLock = TimeLockStore(appContext)
    val chaseUpdates = ChaseUpdateStore(appContext)
    /** 首页分类最近一次成功结果；冷启动先画再刷。 */
    val homeFeedCache = HomeFeedCache(appContext)
    /** 离线缓存存储位置管理器（同步读取 SharedPreferences，确保冷启动即命中外置 SD 卡目录）。 */
    val cacheStorage = CacheStorageManager(appContext)
    private val initialCacheLocation = cacheStorage.resolveActiveLocation()
    /** 离线弹幕磁盘存储；与视频缓存共用根目录并联动清理。 */
    val danmakuCache = DanmakuCacheStore(
        File(initialCacheLocation.activeBaseDir, DanmakuCacheStore.DIR_NAME),
    )
    /** 预算按当前缓存所在存储动态计算，见 [com.hongguo.watch.data.cache.VideoCacheBudget]。 */
    val videoCache = VideoCacheManager(
        rootDir = File(initialCacheLocation.activeBaseDir, VideoCacheManager.DIR_NAME),
        storeMore = { cacheStorage.storeMore },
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
        accountCatalog = redfruitAccount::novelCatalog,
        accountReader = redfruitAccount::novelReader,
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
    /** 听书收听历史与断点续听存储。 */
    val audiobookHistory = AudiobookHistoryStore(appContext)
    /** 听书离线缓存（与视频/弹幕共用缓存根目录，自动支持外置 SD/TF 卡）。 */
    val audiobookCache = AudiobookCacheManager(
        initialRootDir = File(initialCacheLocation.activeBaseDir, AudiobookCacheManager.DIR_NAME),
        fetchStream = { bookId, chapterId, toneId ->
            repository.audiobookStream(bookId, chapterId, toneId)
        },
    )
    internal val bookDownloads = BookDownloadQueue(
        BookTaskStore(File(appContext.noBackupFilesDir, "book-downloads.json")),
        discard = { if (it.audio) audiobookCache.discardPartial(it.id) },
        recover = { task ->
            val saved = cachedIds(task)
            val done = task.chapters.count { it.id in saved }
            val partial = task.tone?.let { tone ->
                audiobookCache.partialProgress(task.id, task.bookId, tone,
                    task.chapters.mapTo(hashSetOf()) { it.id } - saved)
            }
            if (partial == null) BookProgress(done, 0)
            else BookProgress(done, task.chapters.first { it.id == partial.first }.index, partial.second, partial.third)
        },
        execute = ::downloadBook,
    )
    internal val downloadDemand = combine(
        downloads.hasWork, downloads.network, bookDownloads.tasks, bookDownloads.network,
    ) { video, videoNet, books, bookNet ->
        val pending = books.filter { it.status == DownloadStatus.QUEUED }
        (video || pending.isNotEmpty()) to
            ((video && videoNet.available) || pending.any { it.permits(bookNet) })
    }.distinctUntilChanged()

    private fun cachedIds(task: BookTask): Set<String> =
        if (task.tone != null) audiobookCache.cachedChapterIds(task.bookId, task.tone)
        else novelCache.cachedChapterIds(task.bookId)

    private suspend fun downloadBook(task: BookTask, report: (BookProgress) -> Unit): String? {
        val ids = task.chapters.mapTo(linkedSetOf()) { it.id }
        fun ownerCheck(): String? = if (task.owner != redfruitAccount.readerOwner()) "账号已切换" else null
        val existing = cachedIds(task)
        val base = ids.count { it in existing }
        if (base == ids.size) return null
        report(BookProgress(base, task.chapters.first { it.id !in existing }.index))
        var reason: String? = null
        var novelResult: com.hongguo.watch.data.reader.NovelDownloadProgress? = null
        var nextChapterId: String? = null
        coroutineScope {
            if (task.tone != null) {
                audiobookCache.enqueueDownload(
                    Audiobook(task.bookId, task.title, task.cover, task.author), task.chapters, task.tone,
                    networkStop = { ownerCheck() }, onStopped = { reason = it }, workerScope = this, batch = task.id,
                    onBytes = { n, chapter, bytes, total -> report(BookProgress(base + n, chapter, bytes, total)) },
                )
            } else {
                val selected = if (task.nextChapterId == null && task.selectedIds == null) ids else task.remainingSelection()
                novelCache.enqueueDownload(
                    Novel(task.bookId, task.title, task.author, task.cover), null, selected.size, selected,
                    networkStop = { ownerCheck() }, workerScope = this,
                    onChapter = { n, chapter -> report(BookProgress(base + n, chapter)) },
                ) { result ->
                    novelResult = result
                    nextChapterId = result.nextChapterId
                    if (result.skippedPreviewCount > 0 || result.failedCount > 0) {
                        com.hongguo.watch.player.PlayerDiagLog.w(result.diagnostic())
                    }
                }
            }
        }
        val saved = cachedIds(task)
        val missing = task.chapters.firstOrNull { it.id !in saved } ?: return null
        val count = ids.count { it in saved }
        report(BookProgress(count, missing.index, nextChapterId = nextChapterId))
        if (!task.audio) return com.hongguo.watch.data.reader.NovelGaps.reason(ids.size - count, novelResult)
        return reason?.takeIf { it.isNotBlank() } ?: "部分章节未能缓存，请重试"
    }

    /** 全局听书后台播放控制器（ExoPlayer + RemoteVideo 解密 + 息屏续听）。 */
    val audiobookPlayer = AudiobookPlaybackController(
        context = appContext,
        repository = repository,
        historyStore = audiobookHistory,
        cacheManager = audiobookCache,
    )
    // 只存播放会话标记，不持有 Activity。旧页面销毁不能解除新页面的播放优先。
    private val videoOwner = MutableStateFlow<Any?>(null)
    internal fun prioritizeVideo(token: Any, busy: Boolean) {
        if (busy) videoOwner.value = token else videoOwner.compareAndSet(token, null)
    }

    internal val parallelDownloadsAllowed = combine(
        cacheStorage.smartDownloads, videoOwner, audiobookPlayer.state.map { it.playbackRequested }.distinctUntilChanged(),
        bookDownloads.running,
    ) { smart, video, listening, book -> smart && video == null && !listening && book == null }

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
