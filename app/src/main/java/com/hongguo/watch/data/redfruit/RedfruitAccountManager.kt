package com.hongguo.watch.data.redfruit

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.os.SystemClock
import com.hongguo.watch.player.PlayerDiagLog
import com.hongguo.watch.data.db.AppDatabase
import com.hongguo.watch.data.LocalLibrary
import com.hongguo.watch.data.SharedHttpClients
import com.hongguo.watch.data.ViewingInterests
import com.hongguo.watch.data.ViewingInterestPage
import com.hongguo.watch.data.CoverUrls
import com.hongguo.watch.data.reader.Novel
import com.hongguo.watch.data.reader.NovelCatalog
import com.hongguo.watch.data.reader.OfficialNovelReader
import com.hongguo.watch.data.reader.OfficialNovelTransport
import com.hongguo.watch.data.reader.ReadingCursor
import com.hongguo.watch.data.db.FavoriteEntity
import com.hongguo.watch.data.db.WatchHistoryEntity
import com.hongguo.watch.data.sync.EncryptedSessionFile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.OkHttpClient
import org.json.JSONObject
import java.io.IOException
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

internal enum class RedfruitLoginMode { CHOICE, QR, PHONE }
internal enum class RedfruitAccountError { NETWORK, SERVICE, QR_EXPIRED, PHONE_NUMBER, PHONE_CODE, PHONE_EXPIRED, PHONE_WAIT, VERIFY_REQUIRED, CLOUD_SESSION, STORAGE }
internal enum class RedfruitWriteSyncStatus { DISABLED, IDLE, RUNNING, SUCCESS, FAILED }
internal enum class RedfruitInitialMergeChoice { MERGE, CLOUD_ONLY }

internal data class RedfruitAccountState(
    val restoring: Boolean = true,
    val mode: RedfruitLoginMode = RedfruitLoginMode.CHOICE,
    val busy: Boolean = false,
    val qrImage: ByteArray? = null,
    val qrScanned: Boolean = false,
    val smsRequested: Boolean = false,
    val smsRetryAt: Long = 0,
    val mfa: RedfruitPhoneResult.Mfa? = null,
    val accountName: String? = null,
    /** 登录账号头像 URL；未登录或未下发时为空。 */
    val accountAvatarUrl: String? = null,
    val error: RedfruitAccountError? = null,
    val historyRead: HistoryRead? = null,
    val favorites: List<FavoriteEntity>? = null,
    val historyLoading: Boolean = false,
    val favoritesLoading: Boolean = false,
    val historyFailed: Boolean = false,
    val favoritesFailed: Boolean = false,
    val needsInitialMergeChoice: Boolean = false,
    val localHistoryCount: Int = 0,
    val localFavoriteCount: Int = 0,
    val autoSyncEnabled: Boolean = false,
    val writeSyncStatus: RedfruitWriteSyncStatus = RedfruitWriteSyncStatus.DISABLED,
    val writeIssue: SyncIssue? = null,
    val conflicts: List<SyncConflict> = emptyList(),
    val reviewChanged: Boolean = false,
    val reviewBehind: Int = 0,
    val readIssue: SyncIssue? = null,
    val uploadedHistoryCount: Int = 0,
    val uploadedFavoriteCount: Int = 0,
    /** 云端历史/收藏真正落盘到本机数据库后递增，确保 UI 刷新在删除/合并提交之后。 */
    val librarySyncedRevision: Long = 0L,
) {
    val history = historyRead?.rows
    val outstandingCount get() = conflicts.size
}

internal class RedfruitAccountManager(
    context: Context,
    private val guestLibrary: suspend () -> LocalLibrary,
) {
    private val appContext = context.applicationContext
    private val transport = SharedHttpClients.newBuilder()
        .followRedirects(false)
        .followSslRedirects(false)
        .retryOnConnectionFailure(false)
        .callTimeout(15, TimeUnit.SECONDS)
        .build()
    private val device = RedfruitDevice(context, transport)
    private val cloud = RedfruitCloudLibrary(transport, device::identity)
    private val qr = RedfruitQrLogin(transport)
    private val phone = RedfruitPhoneLogin(transport, device::identity)
    private val sessionFile = EncryptedSessionFile(context, "redfruit-session", "hongguo_watch_redfruit_session")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val mutableStatus = MutableStateFlow(RedfruitAccountState())
    val status = mutableStatus.asStateFlow()
    private val sessionWriteMutex = Mutex()
    private var session: RedfruitCredentials? = null
    private var profile: RedfruitCloudProfile? = null
    private var passportUserId: String = ""
    private var passportUserIdAttemptedOwner: String? = null
    private var request: Job? = null
    private var writeSyncJob: Job? = null
    private var deferredWrite: Job? = null
    private var autoRetryJob: Job? = null
    private var networkRecoveryJob: Job? = null
    private var networkRecoveryCallback: ConnectivityManager.NetworkCallback? = null
    private var autoRetryAttempt = 0
    private var writePhase = "begin"
    private var autoSyncEnabled = false
    private var lastCloudRefreshAt = 0L
    private var initialMergeCounts: Pair<Int, Int>? = null
    private var accountLibrary: LocalLibrary? = null
    private val accountLibraries = linkedMapOf<String, LocalLibrary>()
    private val pendingProgress = linkedMapOf<String, PendingProgress>()
    private var onlineCatalog: Pair<String, NovelCatalog>? = null
    private var onlineReader: Pair<String, OfficialNovelReader>? = null
    private var novelUpload: Job? = null
    private var lastUploadedPage: ReadingCursor? = null
    private val novelWrites = Mutex()
    private val pendingFavorites = linkedMapOf<String, Boolean>()
    private val pendingHistoryDeletes = linkedMapOf<String, Long>()
    private val dismissedHistory = linkedMapOf<String, DismissedHistoryMark>()
    private var historyClearedAtMs = 0L
    private var generation = 0

    private data class PendingProgress(val record: WatchHistoryEntity, val episodeCount: Int)

    fun isLoggedIn(): Boolean = session != null && accountLibrary != null

    /** Scope reading history and bookmarks to the active account, independent of the video merge prompt. */
    fun readerOwner(): String = if (isLoggedIn()) profile?.id?.takeIf { it.isNotBlank() } ?: "guest" else "guest"

    suspend fun assistantRequest(
        owner: String,
        route: com.hongguo.watch.upstream.XiaoguoRoute,
        params: Map<String, String>,
        body: ByteArray?,
    ): okhttp3.Request {
        val active = withContext(Dispatchers.Main.immediate) {
            session?.takeIf { owner != "guest" && readerOwner() == owner }
                ?: throw CancellationException("账号已切换")
        }
        val signed = withContext(Dispatchers.IO) { cloud.assistantRequest(active, route, params, body) }
        return withContext(Dispatchers.Main.immediate) {
            if (session !== active || readerOwner() != owner) throw CancellationException("账号已切换")
            signed
        }
    }

    /** User-initiated read only. Do not run a sync or discard pending local deletes. */
    suspend fun assistantRecent(owner: String): List<WatchHistoryEntity> {
        awaitRestored()
        val credentials = session?.takeIf { owner != "guest" && readerOwner() == owner }
            ?: throw CancellationException("账号已切换")
        val rows = withContext(Dispatchers.IO) {
            val fromProgress = try {
                cloud.recentProgress(credentials)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                emptyList()
            }
            fromProgress.ifEmpty { cloud.recentHistoryPage(credentials) }
        }
        if (session !== credentials || readerOwner() != owner) throw CancellationException("账号已切换")
        return RedfruitSyncPolicy.filterDismissedHistory(
            remote = rows.filterNot { it.seriesId in pendingHistoryDeletes },
            dismissed = dismissedHistory,
            clearedAtMs = historyClearedAtMs,
            restoredIds = pendingProgress.keys,
        ).sortedByDescending { it.updatedAt }.distinctBy { it.seriesId }
    }

    suspend fun readViewingInterests(owner: String): ViewingInterestPage {
        awaitRestored()
        val credentials = session?.takeIf { owner != "guest" && readerOwner() == owner }
            ?: throw CancellationException("账号已切换")
        val result = withContext(Dispatchers.IO) { cloud.viewingInterestPage(credentials, owner) }
        if (session !== credentials || readerOwner() != owner) throw CancellationException("账号已切换")
        return result
    }

    suspend fun saveViewingInterests(
        owner: String,
        original: ViewingInterests,
        target: ViewingInterests,
    ): ViewingInterests {
        val credentials = session?.takeIf { owner != "guest" && readerOwner() == owner }
            ?: throw CancellationException("账号已切换")
        val saved = withContext(Dispatchers.IO) {
            cloud.saveViewingInterests(credentials, owner, original, target) {
                withContext(Dispatchers.Main.immediate) { credentials === session && readerOwner() == owner }
            }
        }
        if (credentials !== session || readerOwner() != owner) throw CancellationException("账号已切换")
        return saved
    }

    suspend fun novelCatalog(): NovelCatalog? {
        awaitRestored()
        val owner = readerOwner()
        if (owner == "guest") return null
        onlineCatalog?.takeIf { it.first == owner }?.let { return it.second }
        val catalog = NovelCatalog({ path, args ->
            val credentials = withContext(Dispatchers.Main.immediate) {
                session?.takeIf { readerOwner() == owner } ?: throw CancellationException("账号已切换")
            }
            val root = cloud.novelCatalog(credentials, path, args)
            withContext(Dispatchers.Main.immediate) {
                if (session !== credentials || readerOwner() != owner) throw CancellationException("账号已切换")
            }
            root
        }, { CoverUrls.normalize(it) })
        onlineCatalog = owner to catalog
        return catalog
    }

    suspend fun novelReader(): OfficialNovelReader? {
        awaitRestored()
        val owner = readerOwner()
        if (owner == "guest") return null
        onlineReader?.takeIf { it.first == owner }?.let { return it.second }
        val reader = OfficialNovelReader(object : OfficialNovelTransport {
            private suspend fun requireSession(): Pair<RedfruitCredentials, RedfruitCloudProfile> =
                withContext(Dispatchers.Main.immediate) {
                    val credentials = session
                    val currentProfile = profile
                    if (credentials == null || currentProfile == null || readerOwner() != owner) {
                        throw CancellationException("账号已切换")
                    }
                    credentials to currentProfile
                }

            override suspend fun deviceId(): String = cloud.deviceId()

            override suspend fun userId(): String {
                val (credentials, currentProfile, cachedUid, alreadyAttempted) =
                    withContext(Dispatchers.Main.immediate) {
                        val currentSession = session
                        val activeProfile = profile
                        if (currentSession == null || activeProfile == null || readerOwner() != owner) {
                            throw CancellationException("账号已切换")
                        }
                        Quad(
                            currentSession,
                            activeProfile,
                            passportUserId.ifBlank { currentSession.passportUserId },
                            passportUserIdAttemptedOwner == owner,
                        )
                    }
                if (cachedUid.isNumericId()) return cachedUid
                if (!alreadyAttempted) {
                    var receivedReply = false
                    val fetched = try {
                        val uid = cloud.passportUserId(credentials)?.takeIf { it.isNumericId() }
                        receivedReply = true
                        uid
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        null
                    }
                    if (receivedReply) {
                        withContext(Dispatchers.Main.immediate) {
                            if (session === credentials && readerOwner() == owner) {
                                passportUserIdAttemptedOwner = owner
                                if (fetched != null) {
                                    passportUserId = fetched
                                    persistCurrentSessionSafely()
                                }
                            }
                        }
                    }
                    if (fetched != null) return fetched
                }
                // /reading/user/info/v1/ 返回的 user_id 是编码字符串 encode_user_id，
                // 非纯数字时退回 "0"（对齐官方 sv7/i.java NumberUtils.parse(userId, 0L)）。
                return currentProfile.shelfUserId?.takeIf { it.isNumericId() }
                    ?: currentProfile.id.takeIf { it.isNumericId() }
                    ?: "0"
            }

            override suspend fun registerKey(body: JSONObject): JSONObject {
                val (credentials, _) = requireSession()
                val root = cloud.registerReaderKey(credentials, body)
                withContext(Dispatchers.Main.immediate) {
                    if (session !== credentials || readerOwner() != owner) {
                        throw CancellationException("账号已切换")
                    }
                }
                return root
            }

            override suspend fun fetchFullChapter(params: Map<String, String>): JSONObject {
                val (credentials, _) = requireSession()
                val root = cloud.novelChapterFull(credentials, params)
                withContext(Dispatchers.Main.immediate) {
                    if (session !== credentials || readerOwner() != owner) {
                        throw CancellationException("账号已切换")
                    }
                }
                return root
            }
        })
        onlineReader = owner to reader
        return reader
    }

    suspend fun readingProgress(): List<ReadingCursor> {
        val credentials = session ?: return emptyList()
        val rows = withContext(Dispatchers.IO) { cloud.readingProgress(credentials) }
        return rows.takeIf { session === credentials }.orEmpty()
    }

    suspend fun readingShelf(): List<Novel> {
        val credentials = session ?: return emptyList()
        val rows = withContext(Dispatchers.IO) { cloud.readingShelf(credentials) }
        return rows.takeIf { session === credentials }.orEmpty()
    }

    suspend fun novelHistory(owner: String): List<NovelHistory> {
        val credentials = session ?: throw IOException("请先登录红果账号")
        if (readerOwner() != owner || owner == "guest") throw IOException("请重新加载书架")
        val rows = withContext(Dispatchers.IO) {
            val records = cloud.novelRecords(credentials).history()
            val missing = records.filter { it.book.title == "在线小说" }.map { it.book.id }
            val titles = cloud.novelDetails(credentials, missing)
            records.map { record ->
                val book = record.book
                if (book.title != "在线小说") record else
                    record.copy(book = titles[book.id] ?: book.copy(title = "最近阅读 · " + book.id.takeLast(6)))
            }
        }
        if (session !== credentials) throw CancellationException("账号已切换")
        return rows
    }

    suspend fun removeNovelRecords(
        owner: String, kind: NovelRecordKind, ids: Set<String>, expected: Map<String, NovelHistory>,
        onIssue: (RemovalIssue) -> Unit,
    ): Set<String> {
        val credentials = session ?: throw IOException("请先登录红果账号")
        require(owner != "guest" && owner == readerOwner())
        return novelWrites.withLock {
            if (session !== credentials || owner != readerOwner()) throw IOException("账号已切换")
            val issues = mutableSetOf<RemovalIssue>()
            val confirmed = withContext(Dispatchers.IO) {
                cloud.novelRecords(credentials).remove(kind, ids, expected,
                    report = { PlayerDiagLog.i("NovelShelf kind=$kind $it") },
                    onIssue = { issues.add(it) },
                )
            }
            if (session !== credentials || owner != readerOwner()) throw IOException("账号已切换")
            issues.forEach(onIssue)
            confirmed
        }
    }

    suspend fun addReadingBook(book: Novel) {
        val credentials = session ?: throw IOException("请先登录红果账号")
        withContext(Dispatchers.IO) { cloud.addReadingBook(credentials, book) }
        if (session !== credentials) throw CancellationException("账号已切换")
    }

    /** Explicit user action for one book, without enabling automatic video or favorite sync. */
    suspend fun syncReadingNow(owner: String, cursor: ReadingCursor): Boolean {
        val credentials = session ?: throw IOException("请先登录红果账号")
        require(owner != "guest" && owner == readerOwner())
        novelUpload?.cancel()
        novelUpload = null
        return novelWrites.withLock {
            if (session !== credentials || readerOwner() != owner) throw CancellationException("账号已切换")
            withContext(Dispatchers.IO) { cloud.uploadReadingProgress(credentials, cursor) }
            if (session === credentials) lastUploadedPage = cursor
            // A successful POST alone is not evidence that the account cursor actually changed.
            repeat(2) { attempt ->
                delay(if (attempt == 0) 650L else 1300L)
                if (session !== credentials || readerOwner() != owner) throw CancellationException("账号已切换")
                val actual = readingProgress().firstOrNull { it.book.id == cursor.book.id }
                if (actual?.itemId == cursor.itemId && kotlin.math.abs(actual.itemRate - cursor.itemRate) <= 0.0002 &&
                    actual.timestamp >= cursor.timestamp - 2000L
                ) return@withLock true
            }
            false
        }
    }

    /** Coalesce page turns. Leaving the reader flushes the last cursor. */
    fun saveReadingCursor(owner: String, cursor: ReadingCursor, immediately: Boolean) {
        val credentials = session ?: return
        if (!autoSyncEnabled || owner == "guest" || owner != readerOwner()) return
        novelUpload?.cancel()
        novelUpload = scope.launch {
            if (!immediately) delay(15_000)
            novelUpload = null
            novelWrites.withLock {
                if (session !== credentials || !autoSyncEnabled || readerOwner() != owner) return@withLock
                if (lastUploadedPage?.let { it.book.id == cursor.book.id && it.itemId == cursor.itemId &&
                        it.itemRate == cursor.itemRate && it.timestamp >= cursor.timestamp } == true) return@withLock
                try {
                    withContext(Dispatchers.IO) { cloud.uploadReadingProgress(credentials, cursor) }
                    if (session === credentials) lastUploadedPage = cursor
                    if (com.hongguo.watch.BuildConfig.DEBUG) android.util.Log.d("ReadingSync", "progress accepted")
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    if (com.hongguo.watch.BuildConfig.DEBUG) android.util.Log.d("ReadingSync", "progress deferred")
                }
            }
        }
    }

    /** 当前账号稳定键（用于预约通知基线隔离）；游客态返回 `"guest"`。 */
    fun currentAccountKey(): String =
        if (hasCloudSession()) profile?.id?.takeIf { it.isNotBlank() } ?: "account" else "guest"

    /** 等待冷启动会话恢复结束（供后台 JobService / 前台预约检测使用）。 */
    suspend fun awaitRestored() {
        status.first { !it.restoring }
    }

    suspend fun library(): LocalLibrary = accountLibrary ?: guestLibrary()

    private suspend fun activeLibrary(): LocalLibrary = accountLibrary ?: guestLibrary()

    suspend fun libraryFavorites(): List<FavoriteEntity> {
        val local = activeLibrary().favorites.list()
        val state = mutableStatus.value
        // Keep the pre-existing local snapshot visible until the first-login
        // merge choice has been confirmed.
        if (state.needsInitialMergeChoice) return local
        return RedfruitSyncPolicy.favoritesForLibrary(
            local = local,
            remote = state.favorites.takeUnless { state.favoritesFailed },
            pending = pendingFavorites,
        )
    }

    /**
     * 官方追更列表。未登录或请求失败返回 null，由 UI 降级到本地 `last_serial_count` 游标。
     */
    suspend fun libraryChaseBooks(): List<RedfruitChaseBook>? {
        val credentials = session ?: return null
        if (mutableStatus.value.needsInitialMergeChoice) return null
        return runCatching {
            withContext(Dispatchers.IO) { cloud.chaseBooks(credentials) }
        }.getOrNull()
    }

    /**
     * 官方点赞列表。未登录返回 null；已登录失败抛错由 UI 展示。
     * 空列表表示账号下暂无点赞。
     */
    suspend fun libraryLikedSeries(): List<RedfruitLikedSeries>? {
        val credentials = session ?: return null
        if (mutableStatus.value.needsInitialMergeChoice) return null
        return withContext(Dispatchers.IO) { cloud.likedSeries(credentials) }
    }

    /**
     * 官方预约列表。未登录返回 null；已登录失败抛错由 UI 展示。
     */
    suspend fun libraryReservations(): List<RedfruitReservation>? {
        val credentials = session ?: return null
        if (mutableStatus.value.needsInitialMergeChoice) return null
        return withContext(Dispatchers.IO) { cloud.reservations(credentials) }
    }

    /** 官方「我的预约 / 新剧广场」分页读取。未登录返回 null。 */
    suspend fun libraryReservationPage(
        tab: RedfruitReservationTab,
        offset: Int = 0,
        limit: Int = RedfruitCloudLibrary.RESERVATIONS_DISCOVER_PAGE_SIZE,
        sessionId: String = "",
    ): RedfruitReservationPage? {
        val credentials = session ?: return null
        if (mutableStatus.value.needsInitialMergeChoice) return null
        return withContext(Dispatchers.IO) {
            cloud.reservationsPage(credentials, tab = tab, offset = offset, limit = limit, sessionId = sessionId)
        }
    }

    /** 官方「新剧可预约广场」读取（`NewSubscribable(2)`，首屏空降级 `EditorCanSubscribe(8)`）。未登录返回 null。 */
    suspend fun discoverReservations(
        offset: Int = 0,
        limit: Int = RedfruitCloudLibrary.RESERVATIONS_DISCOVER_PAGE_SIZE,
        sessionId: String = "",
        useEditorFallback: Boolean = false,
    ): Pair<RedfruitReservationTab, RedfruitReservationPage>? {
        val credentials = session ?: return null
        if (mutableStatus.value.needsInitialMergeChoice) return null
        return withContext(Dispatchers.IO) {
            cloud.discoverReservations(
                credentials,
                offset = offset,
                limit = limit,
                sessionId = sessionId,
                useEditorFallback = useEditorFallback,
            )
        }
    }

    /** 官方「我的」页预约红点未读摘要文案（如「2部已上线」）；未登录或失败返回 null。 */
    suspend fun reservationUnreadSummary(): String? {
        val credentials = session ?: return null
        if (mutableStatus.value.needsInitialMergeChoice) return null
        return runCatching {
            withContext(Dispatchers.IO) { cloud.reservationUnreadSummary(credentials) }
        }.getOrNull()
    }

    /** Only after a visible online page has loaded. A local dismissal is not a remote receipt. */
    fun verifyReservationRead() {
        val credentials = session ?: return
        scope.launch {
            delay(1_200)
            if (session !== credentials || !hasCloudSession()) return@launch
            val summary = reservationUnreadSummary()
            if (session !== credentials) return@launch
            val outcome = when {
                summary == null -> "unavailable"
                summary.isBlank() -> "empty"
                com.hongguo.watch.data.ReservationBadgePolicy.visible(summary).isBlank() -> "zero"
                else -> "still_unread"
            }
            PlayerDiagLog.i("ReservationSync op=readback result=$outcome")
        }
    }

    /** 官方预约 / 取消预约写接口；未登录抛错。 */
    suspend fun setReservation(
        seriesId: String,
        subscribe: Boolean,
        itemType: Int = RedfruitCloudLibrary.DEFAULT_SUBSCRIBE_ITEM_TYPE,
    ) {
        val credentials = session ?: throw RedfruitCloudException("请先登录红果账号", authenticationRejected = true)
        if (mutableStatus.value.needsInitialMergeChoice) {
            throw RedfruitCloudException("请先完成登录合并选择")
        }
        withContext(Dispatchers.IO) {
            cloud.setReservation(credentials, seriesId = seriesId, subscribe = subscribe, itemType = itemType)
        }
    }

    /** 官方删除预约记录写接口；未登录抛错。 */
    suspend fun deleteReservations(
        itemIds: List<String>,
        isOnline: Boolean,
    ) {
        val credentials = session ?: throw RedfruitCloudException("请先登录红果账号", authenticationRejected = true)
        if (mutableStatus.value.needsInitialMergeChoice) {
            throw RedfruitCloudException("请先完成登录合并选择")
        }
        withContext(Dispatchers.IO) {
            cloud.deleteReservations(credentials, itemIds = itemIds, isOnline = isOnline)
        }
    }

    /** 是否已有红果账号会话（点赞/预约云端分段需要）。 */
    fun hasCloudSession(): Boolean = session != null && !mutableStatus.value.needsInitialMergeChoice

    /**
     * 官方云端收藏夹列表。
     * 未登录或仍在首登合并确认前返回 null（UI 应引导登录，勿假装已同步）。
     */
    suspend fun libraryBookshelfFolders(): List<RedfruitBookshelfFolder>? {
        val credentials = session ?: return null
        if (mutableStatus.value.needsInitialMergeChoice) return null
        return withContext(Dispatchers.IO) { cloud.bookshelfFolders(credentials) }
    }

    suspend fun libraryBookshelfFolderItems(
        folderId: Long,
    ): Pair<RedfruitBookshelfFolder?, List<RedfruitBookshelfFolderItem>>? {
        val credentials = session ?: return null
        if (mutableStatus.value.needsInitialMergeChoice) return null
        return withContext(Dispatchers.IO) { cloud.bookshelfFolderItems(credentials, folderId) }
    }

    /**
     * 分集评论点赞或取消（account digg API）。需已登录红果账号。
     * @param digg true=点赞，false=取消点赞（踩掉已赞时也走取消）。
     */
    suspend fun diggNovelComment(
        commentId: String,
        bookId: String,
        digg: Boolean,
    ) {
        val credentials = session ?: throw RedfruitCloudException("请先登录红果账号", authenticationRejected = true)
        if (mutableStatus.value.needsInitialMergeChoice) {
            throw RedfruitCloudException("请先完成登录合并选择")
        }
        withContext(Dispatchers.IO) {
            cloud.diggNovelComment(credentials, commentId, bookId, digg = digg)
        }
    }

    /**
     * 剧评点赞或取消（commentapi `do_action` Agree）。需已登录红果账号。
     * @param agree true=点赞，false=取消点赞。
     */
    suspend fun agreePlayletComment(
        commentId: String,
        agree: Boolean,
    ) {
        val credentials = session ?: throw RedfruitCloudException("请先登录红果账号", authenticationRejected = true)
        if (mutableStatus.value.needsInitialMergeChoice) {
            throw RedfruitCloudException("请先完成登录合并选择")
        }
        withContext(Dispatchers.IO) {
            cloud.agreePlayletComment(credentials, commentId, agree = agree)
        }
    }

    /**
     * 分集评论点赞或取消（commentapi `do_action` Agree / NewItem）。
     */
    suspend fun agreeVideoComment(
        commentId: String,
        agree: Boolean,
    ) {
        val credentials = session ?: throw RedfruitCloudException("请先登录红果账号", authenticationRejected = true)
        if (mutableStatus.value.needsInitialMergeChoice) {
            throw RedfruitCloudException("请先完成登录合并选择")
        }
        withContext(Dispatchers.IO) {
            cloud.agreeVideoComment(credentials, commentId, agree = agree)
        }
    }

    /** 评论列表用：账号 Cookie + token（游客态返回 null）。 */
    fun commentListAuthOrNull(): RedfruitCommentListAuth? {
        val credentials = session ?: return null
        if (mutableStatus.value.needsInitialMergeChoice) return null
        val cookie = credentials.cookie.trim()
        if (cookie.isEmpty()) return null
        return RedfruitCommentListAuth(cookieHeader = cookie, token = credentials.token.trim())
    }

    suspend fun createBookshelfFolder(name: String, publish: Boolean) {
        val credentials = session ?: throw RedfruitCloudException("请先登录红果账号", authenticationRejected = true)
        if (mutableStatus.value.needsInitialMergeChoice) {
            throw RedfruitCloudException("请先完成登录合并选择")
        }
        withContext(Dispatchers.IO) { cloud.createBookshelfFolder(credentials, name, publish) }
    }

    suspend fun updateBookshelfFolder(folderId: Long, name: String, publish: Boolean) {
        val credentials = session ?: throw RedfruitCloudException("请先登录红果账号", authenticationRejected = true)
        if (mutableStatus.value.needsInitialMergeChoice) {
            throw RedfruitCloudException("请先完成登录合并选择")
        }
        withContext(Dispatchers.IO) {
            cloud.updateBookshelfFolder(credentials, folderId, name, publish)
        }
    }

    suspend fun deleteBookshelfFolder(folderId: Long) {
        val credentials = session ?: throw RedfruitCloudException("请先登录红果账号", authenticationRejected = true)
        if (mutableStatus.value.needsInitialMergeChoice) {
            throw RedfruitCloudException("请先完成登录合并选择")
        }
        withContext(Dispatchers.IO) { cloud.deleteBookshelfFolder(credentials, folderId) }
    }

    suspend fun addBookshelfFolderItems(folderId: Long, seriesIds: List<String>) {
        val credentials = session ?: throw RedfruitCloudException("请先登录红果账号", authenticationRejected = true)
        if (mutableStatus.value.needsInitialMergeChoice) {
            throw RedfruitCloudException("请先完成登录合并选择")
        }
        withContext(Dispatchers.IO) {
            cloud.addBookshelfFolderItems(credentials, folderId, seriesIds)
        }
    }

    /** 从收藏夹移出条目；未登录抛错。 */
    suspend fun removeBookshelfFolderItems(folderId: Long, items: List<RedfruitBookshelfFolderItem>) {
        val credentials = session ?: throw RedfruitCloudException("请先登录红果账号", authenticationRejected = true)
        if (mutableStatus.value.needsInitialMergeChoice) {
            throw RedfruitCloudException("请先完成登录合并选择")
        }
        withContext(Dispatchers.IO) {
            cloud.removeBookshelfFolderItems(credentials, folderId, items)
        }
    }

    /** 夹间移动条目；未登录抛错。 */
    suspend fun moveBookshelfFolderItems(
        originFolderId: Long,
        targetFolderId: Long,
        items: List<RedfruitBookshelfFolderItem>,
    ) {
        val credentials = session ?: throw RedfruitCloudException("请先登录红果账号", authenticationRejected = true)
        if (mutableStatus.value.needsInitialMergeChoice) {
            throw RedfruitCloudException("请先完成登录合并选择")
        }
        withContext(Dispatchers.IO) {
            cloud.moveBookshelfFolderItems(credentials, originFolderId, targetFolderId, items)
        }
    }

    private fun libraryForAccount(accountId: String): LocalLibrary {
        val key = MessageDigest.getInstance("SHA-256")
            .digest(accountId.encodeToByteArray())
            .joinToString("") { "%02x".format(it) }
        return accountLibraries.getOrPut(key) {
            LocalLibrary(
                AppDatabase.create(
                    appContext,
                    File(appContext.noBackupFilesDir, "redfruit-library-$key.db").absolutePath,
                ),
                redfruitAccount = true,
            )
        }
    }

    init {
        scope.launch {
            val restored = try {
                withContext(Dispatchers.IO) { sessionFile.read()?.let { StoredRedfruitSession.read(it) } }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                showError(RedfruitAccountError.STORAGE)
                null
            }
            session = restored?.credentials
            profile = restored?.profile
            passportUserId = restored?.credentials?.passportUserId.orEmpty().takeIf { it.isNumericId() }.orEmpty()
            passportUserIdAttemptedOwner = null
            initialMergeCounts = restored?.initialMergeCounts
            val legacyGuest = if (restored != null) guestLibrary().snapshot() else null
            if (restored != null) {
                accountLibrary = libraryForAccount(restored.profile.id)
            }
            if (restored != null && !restored.accountLibraryConfigured && initialMergeCounts == null) {
                initialMergeCounts = legacyGuest?.officialRedfruitCounts()
                    ?.takeIf { it.first > 0 || it.second > 0 }
            }
            if (restored != null && legacyGuest != null &&
                legacyGuest.officialRedfruitCounts().let { it.first > 0 || it.second > 0 }
            ) {
                accountLibrary?.mergeOfficialCloud(
                    remoteHistory = legacyGuest.history,
                    remoteFavorites = legacyGuest.favorites,
                )
                guestLibrary().removeOfficialRedfruitRows()
            }
            autoSyncEnabled = restored?.let {
                // Sessions written before the preference existed should behave
                // as logged-in accounts and start syncing after migration.
                if (!it.autoSyncConfigured) true else it.autoSyncEnabled
            } == true
            pendingFavorites.putAll(restored?.pendingFavoriteChanges.orEmpty())
            pendingHistoryDeletes.putAll(restored?.pendingHistoryDeletes.orEmpty())
            // Restore the account's durable outbox before the first cloud refresh
            // can replace this watch's history. The database keeps the latest cursor.
            accountLibrary?.pendingWatchProgress()?.forEach { row ->
                pendingHistoryDeletes.remove(row.seriesId)
                pendingProgress[row.seriesId] = PendingProgress(row, row.episodeCount)
            }
            dismissedHistory.putAll(restored?.dismissedHistory.orEmpty())
            historyClearedAtMs = restored?.historyClearedAtMs ?: 0L
            mutableStatus.update {
                it.copy(
                    restoring = false,
                    accountName = restored?.profile?.name,
                    accountAvatarUrl = restored?.profile?.avatarUrl?.takeIf { url -> url.isNotBlank() },
                    autoSyncEnabled = autoSyncEnabled,
                    writeSyncStatus = if (autoSyncEnabled) RedfruitWriteSyncStatus.IDLE
                    else RedfruitWriteSyncStatus.DISABLED,
                )
            }
            if (restored != null && !restored.autoSyncConfigured) {
                try {
                    persistCurrentSession()
                } catch (_: Exception) {
                    // Keep the restored session usable if this migration write fails.
                }
            }
            val credentials = session
            val owner = profile
            val savedMergeCounts = initialMergeCounts
            if (credentials != null && owner != null && savedMergeCounts != null) {
                val local = accountLibrary?.snapshot() ?: guestLibrary().snapshot()
                perform {
                    readLibrary(
                        credentials,
                        owner,
                        localBeforeLogin = local,
                        savedMergeCounts = savedMergeCounts,
                    )
                }
            } else {
                refresh()
            }
        }
    }

    fun startQr() {
        if (status.value.restoring || session != null || status.value.busy) return
        mutableStatus.update { it.copy(mode = RedfruitLoginMode.QR, qrImage = null, qrScanned = false) }
        perform {
            phone.reset()
            try {
                val ticket = qr.begin()
                mutableStatus.update { it.copy(qrImage = ticket.image) }
                val deadline = SystemClock.elapsedRealtime() + ticket.expiresIn * 1000L
                while (SystemClock.elapsedRealtime() < deadline) {
                    delay(2500L)
                    if (SystemClock.elapsedRealtime() >= deadline) break
                    when (val result = qr.poll()) {
                        is RedfruitQrResult.Pending -> mutableStatus.update { it.copy(qrScanned = result.scanned) }
                        RedfruitQrResult.Expired -> break
                        is RedfruitQrResult.Approved -> {
                            mutableStatus.update { it.copy(qrImage = null) }
                            finishLogin(result.credentials)
                            return@perform
                        }
                    }
                }
                showError(RedfruitAccountError.QR_EXPIRED)
            } finally {
                qr.clear()
                if (status.value.mode == RedfruitLoginMode.QR) {
                    mutableStatus.update { it.copy(qrImage = null, qrScanned = false) }
                }
            }
        }
    }

    fun startPhone() {
        if (status.value.restoring || session != null || status.value.busy) return
        mutableStatus.update { it.copy(mode = RedfruitLoginMode.PHONE, error = null) }
    }

    fun sendSms(number: String) {
        val state = status.value
        if (state.mode != RedfruitLoginMode.PHONE || state.busy || state.smsRetryAt > SystemClock.elapsedRealtime()) return
        perform {
            val sent = phone.send(number)
            mutableStatus.update {
                it.copy(smsRequested = true, smsRetryAt = SystemClock.elapsedRealtime() + sent.retrySeconds * 1000L)
            }
        }
    }

    fun verifySms(code: String) {
        if (!status.value.smsRequested || status.value.busy) return
        perform { handlePhoneResult(phone.verify(code)) }
    }

    fun checkMfa() {
        if (status.value.mfa == null || status.value.busy) return
        perform {
            // The user has sent the message on their phone. This checks the provider's status only.
            var result: RedfruitPhoneResult = RedfruitPhoneResult.Pending
            repeat(12) {
                result = phone.checkMfa()
                if (result != RedfruitPhoneResult.Pending) {
                    handlePhoneResult(result)
                    return@perform
                }
                delay(3000L)
            }
            handlePhoneResult(result)
        }
    }

    private suspend fun handlePhoneResult(result: RedfruitPhoneResult) {
        when (result) {
            is RedfruitPhoneResult.Approved -> finishLogin(result.credentials)
            is RedfruitPhoneResult.Mfa -> mutableStatus.update { it.copy(mfa = result) }
            RedfruitPhoneResult.Pending -> showError(RedfruitAccountError.PHONE_WAIT)
            RedfruitPhoneResult.Expired -> {
                mutableStatus.update { it.copy(smsRequested = false, mfa = null) }
                showError(RedfruitAccountError.PHONE_EXPIRED)
            }
        }
    }

    fun cancelLogin() {
        if (session != null || status.value.mode == RedfruitLoginMode.CHOICE) return
        generation++
        val previous = request
        previous?.cancel()
        mutableStatus.update {
            it.copy(
                mode = RedfruitLoginMode.CHOICE, busy = true, qrImage = null, qrScanned = false,
                smsRequested = false, mfa = null, error = null,
            )
        }
        perform {
            previous?.join()
            phone.reset()
            qr.clear()
        }
    }

    private fun failWrite(operation: String, error: Exception) {
        val issue = if (error is LocalStorageError) SyncIssue.STORAGE else SyncIssue.classify(error)
        val http = (error as? RedfruitCloudException)?.httpStatus ?: 0
        PlayerDiagLog.w("AccountSync op=$operation stage=$writePhase result=$issue http=$http pending=${status.value.outstandingCount}")
        mutableStatus.update { it.copy(writeSyncStatus = RedfruitWriteSyncStatus.FAILED, writeIssue = issue) }
    }

    private fun mayRecoverWrite(state: RedfruitAccountState, networkChanged: Boolean) =
        RedfruitSyncRetryPolicy.recoverWrite(
            autoSyncEnabled && state.conflicts.isEmpty(), state.writeSyncStatus == RedfruitWriteSyncStatus.FAILED,
            state.writeIssue, networkChanged,
        )

    fun refresh(userInitiated: Boolean = true) {
        val credentials = session ?: return
        val owner = profile ?: return
        if (status.value.busy || status.value.writeSyncStatus == RedfruitWriteSyncStatus.RUNNING) return
        if (userInitiated) cancelAutoRetry(resetAttempts = true)
        perform { readLibrary(credentials, owner) }
    }

    /** Refresh or recover the official account when any foreground screen becomes visible. */
    fun onForeground() {
        val state = status.value
        if (autoRetryJob?.isActive == true) return
        val allowWrite = mayRecoverWrite(state, networkChanged = false)
        val action = RedfruitSyncRetryPolicy.foregroundAction(
            loggedIn = session != null && profile != null && !state.restoring,
            busy = state.busy,
            writeRunning = state.writeSyncStatus == RedfruitWriteSyncStatus.RUNNING,
            needsInitialMergeChoice = state.needsInitialMergeChoice,
            authRejected = state.error == RedfruitAccountError.CLOUD_SESSION,
            autoSyncEnabled = autoSyncEnabled,
            avatarMissing = state.accountName != null && state.accountAvatarUrl.isNullOrBlank(),
            historyFailed = state.historyFailed,
            favoritesFailed = state.favoritesFailed,
            writeFailed = false,
            hasPendingWrites = allowWrite && hasPendingWrites(),
            nowMs = System.currentTimeMillis(),
            lastRefreshAtMs = lastCloudRefreshAt,
            refreshIntervalMs = CLOUD_REFRESH_INTERVAL,
        )
        when (action) {
            RedfruitSyncRetryPolicy.ForegroundAction.REFRESH -> {
                cancelAutoRetry(resetAttempts = true)
                refresh(userInitiated = false)
            }
            RedfruitSyncRetryPolicy.ForegroundAction.SYNC_LOCAL -> {
                cancelAutoRetry(resetAttempts = true)
                syncLocalNow(userInitiated = false)
            }
            RedfruitSyncRetryPolicy.ForegroundAction.NONE -> Unit
        }
    }

    private suspend fun fetchHistory(credentials: RedfruitCredentials): HistoryRead {
        val result = cloud.historyRead(credentials)
        PlayerDiagLog.i("AccountSync op=history_counts pages=${result.pages} total=${result.reported} " +
            "received=${result.received} unique=${result.rows.size} partial=${result.partial}")
        return result
    }

    /**
     * Resolves the one-time choice shown after a login finds pre-existing
     * unauthenticated watch records.
     */
    fun resolveInitialMerge(choice: RedfruitInitialMergeChoice) {
        val credentials = session ?: return
        val owner = profile ?: return
        if (!status.value.needsInitialMergeChoice || status.value.busy || writeSyncJob?.isActive == true) return
        mutableStatus.update { it.copy(error = null) }
        if (choice == RedfruitInitialMergeChoice.MERGE) {
            autoSyncEnabled = true
            mutableStatus.update {
                it.copy(
                    autoSyncEnabled = true,
                    writeSyncStatus = RedfruitWriteSyncStatus.IDLE,
                )
            }
            syncLocalNow(userInitiated = true, isInitialMerge = true)
            return
        }
        writeSyncJob = scope.launch {
            mutableStatus.update {
                it.copy(
                    writeSyncStatus = RedfruitWriteSyncStatus.RUNNING, reviewChanged = false, reviewBehind = 0,
                    writeIssue = null,
                    uploadedHistoryCount = 0,
                    uploadedFavoriteCount = 0,
                )
            }
            try {
                withTimeout(WRITE_SYNC_TIMEOUT_MS) {
                    writePhase = "initial_cloud"
                    val read = status.value.historyRead ?: fetchHistory(credentials)
                    val remoteHistory = read.rows
                    val remoteFavorites = status.value.favorites
                        ?: cloud.favorites(credentials, resolveShelfOwner(credentials, owner))
                    pendingHistoryDeletes.clear()
                    pendingProgress.clear()
                    dismissedHistory.clear()
                    historyClearedAtMs = 0L
                    activeLibrary().mergeOfficialCloud(
                        remoteHistory = remoteHistory,
                        remoteFavorites = remoteFavorites,
                        replaceLocal = true,
                        keepMissingHistory = read.partial,
                    )
                    autoSyncEnabled = true
                    persistCurrentSession()
                    completeInitialMergeChoice()
                    mutableStatus.update {
                        it.copy(
                            autoSyncEnabled = true, conflicts = emptyList(),
                            writeSyncStatus = RedfruitWriteSyncStatus.SUCCESS,
                            historyRead = read,
                            favorites = remoteFavorites,
                            librarySyncedRevision = it.librarySyncedRevision + 1,
                        )
                    }
                }
            } catch (error: TimeoutCancellationException) {
                failWrite("initial_cloud", error)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (error is RedfruitCloudException && error.authenticationRejected) showError(RedfruitAccountError.CLOUD_SESSION)
                failWrite("initial_cloud", error)
            } finally {
                writeSyncJob = null
                ensureNotStuckRunning()
            }
        }
    }

    fun setAutoSyncEnabled(enabled: Boolean) {
        if (session == null || autoSyncEnabled == enabled || status.value.writeSyncStatus == RedfruitWriteSyncStatus.RUNNING) return
        autoSyncEnabled = enabled
        if (!enabled) {
            deferredWrite?.cancel()
            deferredWrite = null
        }
        mutableStatus.update {
            it.copy(
                autoSyncEnabled = enabled,
                writeSyncStatus = if (enabled) RedfruitWriteSyncStatus.IDLE else RedfruitWriteSyncStatus.DISABLED,
            )
        }
        scope.launch {
            try {
                persistCurrentSession()
                if (enabled) syncLocalNow()
            } catch (_: IOException) {
                autoSyncEnabled = !enabled
                mutableStatus.update {
                    it.copy(
                        autoSyncEnabled = autoSyncEnabled,
                        writeSyncStatus = if (autoSyncEnabled) RedfruitWriteSyncStatus.FAILED
                        else RedfruitWriteSyncStatus.DISABLED,
                    )
                }
            }
        }
    }

    fun syncLocalNow(
        prefetchedHistory: HistoryRead? = null,
        prefetchedFavorites: List<FavoriteEntity>? = null,
        userInitiated: Boolean = true,
        isInitialMerge: Boolean = false,
    ) {
        val credentials = session ?: return
        val owner = profile ?: return
        if (writeSyncJob?.isActive == true || (userInitiated && status.value.busy)) return
        deferredWrite?.cancel()
        deferredWrite = null
        if (userInitiated) cancelAutoRetry(resetAttempts = true)
        mutableStatus.update {
            it.copy(
                writeSyncStatus = RedfruitWriteSyncStatus.RUNNING, reviewChanged = false, reviewBehind = 0,
                writeIssue = null,
                uploadedHistoryCount = 0,
                uploadedFavoriteCount = 0,
            )
        }
        writeSyncJob = scope.launch {
            writePhase = "snapshot"
            PlayerDiagLog.i("AccountSync op=merge result=start")
            try {
                withTimeout(WRITE_SYNC_TIMEOUT_MS) {
                    if (isInitialMerge) persistCurrentSession()
                    val result = mergeLocalLibrary(
                        credentials = credentials,
                        owner = owner,
                        prefetchedHistory = prefetchedHistory,
                        prefetchedFavorites = prefetchedFavorites,
                        includeWatchOnly = userInitiated,
                        isInitialMerge = isInitialMerge,
                    )
                    if (autoSyncEnabled) processPendingChanges(
                        credentials, owner, includeConflicts = userInitiated || isInitialMerge,
                    )
                    if (isInitialMerge) completeInitialMergeChoice()
                    cancelAutoRetry(resetAttempts = true)
                    mutableStatus.update {
                        it.copy(
                            writeSyncStatus = RedfruitWriteSyncStatus.SUCCESS,
                            uploadedHistoryCount = result.first,
                            uploadedFavoriteCount = result.second,
                        )
                    }
                }
                PlayerDiagLog.i("AccountSync op=merge result=confirmed")
            } catch (error: TimeoutCancellationException) {
                failWrite("merge", error)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (error is RedfruitCloudException && error.authenticationRejected) {
                    cancelAutoRetry(resetAttempts = true)
                    showError(RedfruitAccountError.CLOUD_SESSION)
                }
                failWrite("merge", error)
            } finally {
                writeSyncJob = null
                ensureNotStuckRunning()
                if (autoSyncEnabled && hasPendingWrites() &&
                    status.value.writeSyncStatus == RedfruitWriteSyncStatus.SUCCESS
                ) {
                    schedulePendingChanges(nextPendingDeferDelayMs())
                }
                syncNetworkRecoveryRegistration()
            }
        }
    }

    // The history API can acknowledge only part of a batch. Read it back to
    // identify the missing rows instead of dropping the whole batch from review.
    private suspend fun verifyPartialHistory(write: suspend () -> Unit) {
        try {
            write()
        } catch (e: RedfruitCloudException) {
            if (e.issue != SyncIssue.HISTORY || e.authenticationRejected || e.httpStatus != null) throw e
            PlayerDiagLog.w("AccountSync op=history_write result=partial_rejection")
        }
    }

    /** Resolve a snapshot of selected rows, without invoking a whole-library sync. */
    fun resolveConflicts(selected: List<SyncConflict>, choice: ProgressChoice) {
        val credentials = session ?: return
        val library = accountLibrary ?: return
        val owner = profile ?: return
        val before = status.value
        val keys = selected.map { it.key }.toSet()
        val available = before.conflicts.associateBy { it.key }
        if (selected.isEmpty() || selected.size != keys.size || before.busy || before.needsInitialMergeChoice ||
            writeSyncJob?.isActive == true || selected.any { available[it.key] !== it }
        ) return
        deferredWrite?.cancel()
        deferredWrite = null
        cancelAutoRetry(resetAttempts = true)
        writeSyncJob = scope.launch {
            mutableStatus.update { it.copy(writeSyncStatus = RedfruitWriteSyncStatus.RUNNING, reviewChanged = false, reviewBehind = 0,
                writeIssue = null, uploadedHistoryCount = 0, uploadedFavoriteCount = 0) }
            try {
                withTimeout(WRITE_SYNC_TIMEOUT_MS) {
                    ensureActiveSession(credentials, library)
                    writePhase = "review"
                    val hasHistory = selected.any { !it.favorite }
                    val hasStars = selected.any { it.favorite }
                    val shelfOwner = if (hasStars) resolveShelfOwner(credentials, owner) else owner
                    var historyRead = if (hasHistory) readWithTransientRetry { fetchHistory(credentials) } else null
                    var history = historyRead?.rows.orEmpty()
                    var stars = if (hasStars) readWithTransientRetry { cloud.favorites(credentials, shelfOwner) } else emptyList()
                    val oldRows = history.associateBy { it.seriesId }
                    val oldStars = stars.associateBy { it.seriesId }
                    val snapshot = library.snapshot()
                    val local = snapshot.history.associateBy { it.seriesId }
                    val favorites = snapshot.favorites.associateBy { it.seriesId }
                    val valid = selected.filter { item ->
                        !(historyRead?.partial == true && !item.favorite && item.remote == null &&
                            choice == ProgressChoice.CLOUD) &&
                            item.currentLocal(local[item.id], favorites[item.id]) &&
                            item.currentCloud(oldRows[item.id], oldStars[item.id]) &&
                            (item.favorite || pendingHistoryDeletes[item.id] == item.deletedAt)
                    }
                    val sending = valid.filter { it.preferLocal(choice) }
                    val uploads = manualProgressWrites(sending, System.currentTimeMillis())
                    PlayerDiagLog.i("AccountSync op=review choice=$choice selected=${selected.size} " +
                        "upload=${uploads.size} older=${sending.count { it.local != null && it.remote != null && it.local.updatedAt <= it.remote.updatedAt }}")
                    val deletes = sending.filter { it.deletedAt != null }.associate { it.id to it.deletedAt!! }
                    val starChanges = sending.filter { it.favorite }
                    ensureActiveSession(credentials, library)
                    writePhase = "resolve"
                    if (uploads.isNotEmpty()) verifyPartialHistory { cloud.uploadWatchRecords(credentials, uploads, oldRows) }
                    if (deletes.isNotEmpty()) verifyPartialHistory { cloud.deleteHistory(credentials, deletes) }
                    for (item in starChanges) {
                        ensureActiveSession(credentials, library)
                        cloud.setFavorite(credentials, item.id, item.localStar != null)
                    }
                    writePhase = "verify_resolution"
                    var rows = oldRows
                    var savedStars = oldStars
                    var pending = sending
                    for (wait in listOf(0L) + RedfruitSyncRetryPolicy.CONFIRM_READBACK_DELAYS_MS) {
                        if (pending.isEmpty()) break
                        delay(wait)
                        if (pending.any { !it.favorite }) {
                            historyRead = readWithTransientRetry { fetchHistory(credentials) }
                            history = historyRead.rows
                            rows = history.associateBy { it.seriesId }
                        }
                        if (pending.any { it.favorite }) {
                            stars = mergeFavoriteMetadata(readWithTransientRetry {
                                cloud.favorites(credentials, shelfOwner, fetchMissingDetails = false)
                            }, stars, snapshot.favorites)
                            savedStars = stars.associateBy { it.seriesId }
                        }
                        pending = sending.filterNot {
                            if (it.favorite) (it.id in savedStars) == (it.localStar != null)
                            else if (it.deletedAt != null) rows[it.id] == null && historyRead?.partial == false
                            else it.matchesProgress(rows[it.id]) ||
                                (choice == ProgressChoice.SMART && it.smartCloudWins(rows[it.id]))
                        }
                    }
                    val advanced = if (choice == ProgressChoice.SMART) {
                        sending.filter { it.smartCloudWins(rows[it.id]) }.mapTo(hashSetOf()) { it.key }
                    } else emptySet()
                    val keepLocal = sending.mapTo(hashSetOf()) { it.key } - advanced
                    val unresolved = pending.mapTo(hashSetOf()) { it.key }
                    val confirmed = valid.filter { item ->
                        if (item.key in keepLocal || item.key in advanced) item.key !in unresolved
                        else item.currentCloud(rows[item.id], savedStars[item.id])
                    }
                    ensureActiveSession(credentials, library)
                    writePhase = "settle"
                    val settled = library.settleConflicts(confirmed, rows, savedStars, keepLocal)
                    ensureActiveSession(credentials, library)
                    for (item in settled) {
                        val id = item.id
                        if (item.favorite) {
                            if (pendingFavorites[id] == (item.localStar != null)) pendingFavorites.remove(id)
                        } else {
                            if (pendingProgress[id]?.let { item.currentLocal(it.record, null) } == true) pendingProgress.remove(id)
                            if (pendingHistoryDeletes[id] == item.deletedAt) {
                                pendingHistoryDeletes.remove(id)
                                dismissedHistory.remove(id)
                            }
                        }
                    }
                    if (settled.any { it.favorite || it.deletedAt != null }) persistCurrentSession()
                    val done = settled.mapTo(hashSetOf()) { it.key }
                    val missed = pending.filter { it.local != null }
                    val behind = missed.count { item ->
                        val row = rows[item.id] ?: return@count false
                        val localRow = requireNotNull(item.local)
                        row.episodeNumber < localRow.episodeNumber ||
                            (row.episodeNumber == localRow.episodeNumber && row.positionMs < localRow.positionMs)
                    }
                    if (missed.isNotEmpty()) {
                        PlayerDiagLog.w("AccountSync op=readback missing=${missed.count { it.id !in rows }} " +
                            "episodeBehind=${missed.count { (rows[it.id]?.episodeNumber ?: Int.MAX_VALUE) < it.local!!.episodeNumber }} " +
                            "positionBehind=${missed.count { rows[it.id]?.episodeNumber == it.local!!.episodeNumber && rows.getValue(it.id).positionMs < it.local.positionMs }} " +
                            "unchanged=${missed.count { it.currentCloud(rows[it.id], null) }}")
                    }
                    val changed = confirmed.size != settled.size || valid.size != selected.size
                    val latest = if (changed) library.snapshot() else snapshot
                    val latestHistory = latest.history.associateBy { it.seriesId }
                    val latestFavorites = latest.favorites.associateBy { it.seriesId }
                    val remaining = before.conflicts.filterNot { it.key in done }.mapNotNull { item ->
                        val id = item.id
                        when {
                            item.key !in keys -> item
                            item.favorite -> {
                                val star = latestFavorites[id]
                                if (star == null && id !in pendingFavorites && item.localStar != null) null
                                else item.copy(localStar = star, remoteStar = savedStars[id])
                            }
                            latestHistory[id] == null && id !in pendingHistoryDeletes -> null
                            else -> item.copy(local = latestHistory[id], remote = rows[id], deletedAt = pendingHistoryDeletes[id])
                        }
                    }
                    ensureActiveSession(credentials, library)
                    mutableStatus.update { state ->
                        state.copy(
                            conflicts = remaining, reviewChanged = changed, reviewBehind = behind,
                            historyRead = historyRead ?: state.historyRead,
                            favorites = if (hasStars) stars else state.favorites,
                            historyFailed = state.historyFailed && !hasHistory,
                            favoritesFailed = state.favoritesFailed && !hasStars,
                            writeSyncStatus = if (remaining.isEmpty()) RedfruitWriteSyncStatus.SUCCESS else RedfruitWriteSyncStatus.FAILED,
                            writeIssue = if (remaining.isEmpty()) null else SyncIssue.unconfirmed(
                                remaining.any { !it.favorite }, remaining.any { it.favorite }),
                            librarySyncedRevision = state.librarySyncedRevision + 1,
                        )
                    }
                    PlayerDiagLog.i("AccountSync op=resolve done=${done.size} changed=${selected.size - valid.size} pending=${remaining.size}")
                }
            } catch (e: TimeoutCancellationException) {
                failWrite("resolve", e)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failWrite("resolve", e)
            } finally {
                writeSyncJob = null
                ensureNotStuckRunning()
                syncNetworkRecoveryRegistration()
            }
        }
    }

    private fun ensureActiveSession(credentials: RedfruitCredentials, library: LocalLibrary) {
        if (credentials !== session || library !== accountLibrary) throw CancellationException("账号已切换")
    }

    private suspend fun completeInitialMergeChoice() {
        val previous = initialMergeCounts
        initialMergeCounts = null
        try {
            persistCurrentSession()
        } catch (error: Exception) {
            initialMergeCounts = previous
            throw error
        }
        mutableStatus.update {
            it.copy(
                needsInitialMergeChoice = false,
                localHistoryCount = 0,
                localFavoriteCount = 0,
            )
        }
    }

    fun recordProgress(record: WatchHistoryEntity, episodeCount: Int, force: Boolean) {
        val credentials = session ?: return
        if (record.source != "APP" || !record.seriesId.isNumericId()) return
        scope.launch {
            if (session !== credentials) return@launch
            val clearedDismiss = dismissedHistory.remove(record.seriesId) != null
            val clearedDelete = pendingHistoryDeletes.remove(record.seriesId) != null
            if (clearedDismiss || clearedDelete) persistCurrentSessionSafely()
            if (session !== credentials || !RedfruitSyncPolicy.isUploadableWatchRecord(record)) return@launch
            val pending = PendingProgress(record, episodeCount.coerceAtLeast(0))
            val previous = pendingProgress[record.seriesId]
            if (previous == null || RedfruitSyncPolicy.compareProgress(previous.record, record) <= 0) {
                pendingProgress[record.seriesId] = pending
            }
            if (autoSyncEnabled) schedulePendingChanges(if (force) 0 else PROGRESS_UPLOAD_DELAY)
        }
    }

    /**
     * 本机删除单条/多选历史：
     * - 始终取消待上传进度并记录隐藏水位，避免删除后立刻被刷新拉回；
     * - 开启自动同步时，加入云端删除队列并通过官方 `read_history/update` 同步删除红果云端记录。
     */
    fun recordHistoryDeleted(seriesId: String, deleted: WatchHistoryEntity?) {
        val id = seriesId.trim()
        if (!id.isNumericId()) return
        scope.launch {
            if (session == null) return@launch
            pendingProgress.remove(id)
            val now = System.currentTimeMillis()
            val remote = status.value.history.orEmpty().firstOrNull { it.seriesId == id }
            val mark = DismissedHistoryMark(
                episodeNumber = maxOf(deleted?.episodeNumber ?: 0, remote?.episodeNumber ?: 0),
                updatedAt = maxOf(deleted?.updatedAt ?: 0L, remote?.updatedAt ?: 0L, now),
            )
            dismissedHistory[id] = mark
            trimDismissedHistory()
            if (autoSyncEnabled) {
                pendingHistoryDeletes[id] = now
                trimPendingHistoryDeletes()
            }
            persistCurrentSessionSafely()
            if (autoSyncEnabled) {
                schedulePendingChanges(FAVORITE_UPLOAD_DELAY)
            }
        }
    }

    /**
     * 本机清空观看历史：取消全部待上传进度并记录清空时间点，防止刷新云端时把旧记录全部拉回。
     * 不删除手机红果云端记录；之后在任意端新看剧都会正常显示。
     */
    fun recordHistoryCleared(clearedRows: List<WatchHistoryEntity>) {
        scope.launch {
            if (session == null) return@launch
            pendingProgress.clear()
            val now = System.currentTimeMillis()
            historyClearedAtMs = maxOf(historyClearedAtMs, now)
            for (row in clearedRows + status.value.history.orEmpty()) {
                if (!row.seriesId.isNumericId()) continue
                if (row.updatedAt > historyClearedAtMs) {
                    val prev = dismissedHistory[row.seriesId]
                    dismissedHistory[row.seriesId] = DismissedHistoryMark(
                        episodeNumber = maxOf(row.episodeNumber, prev?.episodeNumber ?: 0),
                        updatedAt = maxOf(row.updatedAt, prev?.updatedAt ?: 0L),
                    )
                }
            }
            trimDismissedHistory()
            persistCurrentSessionSafely()
        }
    }

    fun recordFavoriteChange(record: FavoriteEntity, added: Boolean) {
        if (!autoSyncEnabled || session == null || record.source != "APP" || !record.seriesId.isNumericId()) return
        pendingFavorites[record.seriesId] = added
        scope.launch {
            try {
                persistCurrentSession()
                schedulePendingChanges(FAVORITE_UPLOAD_DELAY)
            } catch (error: IOException) {
                failWrite("save_favorite", error)
            }
        }
    }

    fun signOut() {
        if (session == null || status.value.busy || status.value.writeSyncStatus == RedfruitWriteSyncStatus.RUNNING) return
        perform {
            clearSession()
            phone.reset()
            qr.clear()
        }
    }

    suspend fun exportLogin(password: String): String {
        val owner = checkNotNull(profile)
        val active = checkNotNull(session)
        val credentials = active.withPassportUserId(passportUserId)
        val result = withContext(Dispatchers.Default) {
            RedfruitCredentialTransfer.export(credentials, owner.id, password)
        }
        check(session === active && profile?.id == owner.id)
        return result
    }

    private fun canImportLogin() = status.value.run {
        !restoring && !busy && mode == RedfruitLoginMode.CHOICE && session == null
    }

    class VerifiedLogin(val name: String, val confirm: () -> Boolean)

    suspend fun verifyLogin(json: String, password: String): VerifiedLogin {
        check(canImportLogin())
        val version = generation
        val transfer = withContext(Dispatchers.Default) { RedfruitCredentialTransfer.decode(json, password) }
        val account = cloud.profile(transfer.credentials)
        require(account.id == transfer.owner)
        return VerifiedLogin(account.name) {
            if (generation != version || !canImportLogin()) false
            else {
                perform { finishLogin(transfer.credentials, account) }
                true
            }
        }
    }

    private suspend fun finishLogin(credentials: RedfruitCredentials, verified: RedfruitCloudProfile? = null) {
        val guest = guestLibrary()
        val localBeforeLogin = guest.snapshot()
        val mergeCounts = localBeforeLogin.officialRedfruitCounts()
            .takeIf { it.first > 0 || it.second > 0 }
        val account = try {
            verified ?: cloud.profile(credentials)
        } catch (error: IOException) {
            showError(RedfruitAccountError.CLOUD_SESSION)
            return
        }
        val targetLibrary = libraryForAccount(account.id)
        targetLibrary.mergeOfficialCloud(
            remoteHistory = localBeforeLogin.history,
            remoteFavorites = localBeforeLogin.favorites,
        )
        try {
            persistSession(credentials, account, mergeCounts)
        } catch (cancelled: CancellationException) {
            // The file may have been committed before cancellation reached the main thread.
            try {
                withContext(NonCancellable + Dispatchers.IO) { sessionFile.clear() }
            } catch (_: IOException) {
                throw LocalStorageError()
            }
            throw cancelled
        }
        profile = account
        session = credentials
        passportUserId = credentials.passportUserId.takeIf { it.isNumericId() }.orEmpty()
        passportUserIdAttemptedOwner = null
        accountLibrary = targetLibrary
        onlineCatalog = null
        onlineReader = null
        guest.removeOfficialRedfruitRows()
        initialMergeCounts = mergeCounts
        mutableStatus.update {
            it.copy(
                accountName = account.name,
                accountAvatarUrl = account.avatarUrl.takeIf { url -> url.isNotBlank() },
                mode = RedfruitLoginMode.CHOICE,
                qrImage = null, qrScanned = false, smsRequested = false, mfa = null,
            )
        }
        phone.reset()
        readLibrary(
            credentials,
            account,
            localBeforeLogin = localBeforeLogin,
            savedMergeCounts = mergeCounts,
        )
    }

    private suspend fun readLibrary(
        credentials: RedfruitCredentials,
        owner: RedfruitCloudProfile,
        localBeforeLogin: LocalLibrary.Snapshot? = null,
        savedMergeCounts: Pair<Int, Int>? = null,
    ) {
        mutableStatus.update { it.copy(historyLoading = true, favoritesLoading = true, readIssue = null) }
        var readFailureHttpStatus: Int? = null
        var retryableRead = false
        fun recordFailure(error: Throwable?) {
            if (error == null) return
            if (RedfruitSyncRetryPolicy.isRetryableError(error)) retryableRead = true
            val http = (error as? RedfruitCloudException)?.httpStatus
            if (readFailureHttpStatus == null || http == 429) readFailureHttpStatus = http
            mutableStatus.update { it.copy(readIssue = SyncIssue.classify(error)) }
        }
        try {
            // 头像资料刷新不是拉库的先决条件，旧会话缺少书架身份时仍需重新确认。
            val activeOwner = try {
                withTimeoutOrNull(7_000L) { refreshLoggedInProfile(credentials, owner) } ?: owner
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (e is RedfruitCloudException && e.authenticationRejected) throw e
                owner
            }
            coroutineScope {
                launch {
                    val result = readResult("history") { readWithTransientRetry { fetchHistory(credentials) } }
                    recordFailure(result.exceptionOrNull())
                    mutableStatus.update {
                        it.copy(
                            historyRead = result.getOrNull() ?: it.historyRead,
                            historyLoading = false,
                            historyFailed = result.isFailure,
                        )
                    }
                }
                launch {
                    val result = readResult("favorites") {
                        val shelfOwner = resolveShelfOwner(credentials, activeOwner)
                        readWithTransientRetry { cloud.favorites(credentials, shelfOwner) }
                    }
                    recordFailure(result.exceptionOrNull())
                    mutableStatus.update {
                        it.copy(
                            favorites = result.getOrNull() ?: it.favorites,
                            favoritesLoading = false,
                            favoritesFailed = result.isFailure,
                        )
                    }
                }
            }
            val current = status.value
            val firstLoginRows = savedMergeCounts
                ?: initialMergeCounts
                ?: localBeforeLogin?.officialRedfruitCounts()
            val needsInitialChoice = firstLoginRows != null &&
                (firstLoginRows.first > 0 || firstLoginRows.second > 0)
            if (!current.historyFailed && !current.favoritesFailed) {
                lastCloudRefreshAt = System.currentTimeMillis()
                cancelAutoRetry(resetAttempts = true)
                val visibleHistory = filterVisibleCloudHistory(current.history.orEmpty())
                activeLibrary().mergeOfficialCloud(
                    remoteHistory = visibleHistory,
                    remoteFavorites = current.favorites.orEmpty().filter { pendingFavorites[it.seriesId] != false },
                    replaceLocalHistory = !needsInitialChoice,
                    keepMissingHistory = current.historyRead?.partial == true,
                    preserveHistoryIds = pendingProgress.keys + status.value.conflicts.filterNot { it.favorite }.map { it.id },
                    replaceLocalFavorites = !needsInitialChoice,
                    preserveFavoriteIds = pendingFavorites.filterValues { it }.keys + status.value.conflicts.filter { it.favorite }.map { it.id },
                )
                if (session === credentials && !needsInitialChoice && writeSyncJob?.isActive != true) {
                    settleLateChanges(current.historyRead, current.favorites)
                }
                mutableStatus.update {
                    it.copy(librarySyncedRevision = it.librarySyncedRevision + 1)
                }
                syncNetworkRecoveryRegistration()
            } else {
                if (retryableRead) scheduleReadRetry(readFailureHttpStatus)
                syncNetworkRecoveryRegistration()
            }
            if (!status.value.historyFailed &&
                !status.value.favoritesFailed &&
                firstLoginRows != null &&
                (firstLoginRows.first > 0 || firstLoginRows.second > 0)
            ) {
                mutableStatus.update {
                    it.copy(
                        needsInitialMergeChoice = true,
                        localHistoryCount = firstLoginRows.first,
                        localFavoriteCount = firstLoginRows.second,
                    )
                }
            } else if (autoSyncEnabled && !status.value.historyFailed && !status.value.favoritesFailed) {
                val needsUpload = mayRecoverWrite(status.value, networkChanged = false) &&
                    (hasPendingWrites() || hasLocalAheadOfRemote(current.history.orEmpty()))
                if (needsUpload) {
                    syncLocalNow(
                        prefetchedHistory = current.historyRead,
                        prefetchedFavorites = current.favorites,
                        userInitiated = false,
                    )
                } else if (status.value.writeSyncStatus == RedfruitWriteSyncStatus.IDLE) {
                    mutableStatus.update { it.copy(writeSyncStatus = RedfruitWriteSyncStatus.SUCCESS) }
                }
            } else if (localBeforeLogin != null &&
                !status.value.historyFailed &&
                !status.value.favoritesFailed
            ) {
                autoSyncEnabled = true
                mutableStatus.update {
                    it.copy(
                        autoSyncEnabled = true,
                        writeSyncStatus = RedfruitWriteSyncStatus.IDLE,
                    )
                }
                persistCurrentSession()
                syncLocalNow(
                    prefetchedHistory = current.historyRead,
                    prefetchedFavorites = current.favorites,
                    userInitiated = false,
                )
            }
        } catch (error: RedfruitCloudException) {
            if (!error.authenticationRejected) throw error
            clearSession()
            showError(RedfruitAccountError.CLOUD_SESSION)
        } finally {
            mutableStatus.update { it.copy(historyLoading = false, favoritesLoading = false) }
        }
    }

    private suspend fun mergeLocalLibrary(
        credentials: RedfruitCredentials,
        owner: RedfruitCloudProfile,
        prefetchedHistory: HistoryRead? = null,
        prefetchedFavorites: List<FavoriteEntity>? = null,
        includeWatchOnly: Boolean = false,
        isInitialMerge: Boolean = false,
    ): Pair<Int, Int> {
        val local = activeLibrary().snapshot()
        val localHistory = local.history.filter(RedfruitSyncPolicy::isUploadableWatchRecord)
        val localFavorites = local.favorites
            .filter { it.source == "APP" && it.seriesId.isNumericId() }
        writePhase = "fetch_library"
        val shelfOwner = resolveShelfOwner(credentials, owner)
        val (read, remoteFavorites) = coroutineScope {
            val history = async { prefetchedHistory ?: readWithTransientRetry { fetchHistory(credentials) } }
            val favorites = async {
                prefetchedFavorites ?: readWithTransientRetry { cloud.favorites(credentials, shelfOwner) }
            }
            history.await() to favorites.await()
        }
        val remoteHistory = read.rows
        val progressToUpload = RedfruitSyncPolicy.progressToUpload(
            local = localHistory,
            remote = remoteHistory,
            includeLocalOnly = isInitialMerge || (includeWatchOnly && !read.partial),
            pendingIds = pendingProgress.keys + status.value.conflicts.filter { it.local != null }.map { it.id },
        )
        val favoritesToAdd = RedfruitSyncPolicy.favoritesToAdd(
            local = localFavorites,
            remote = remoteFavorites,
            includeLocalOnly = isInitialMerge,
            pendingAddIds = pendingFavorites.filterValues { it }.keys + status.value.conflicts.filter { it.localStar != null }.map { it.id },
        )

        val totals = localFavorites.associate { it.seriesId to it.episodeCount }
        val watchRows = progressToUpload
            .filterNot { it.seriesId in pendingHistoryDeletes }
            .map { row ->
                row.copy(episodeCount = maxOf(row.episodeCount, totals[row.seriesId] ?: 0, row.episodeNumber))
            }
        writePhase = "upload_history"
        if (watchRows.isNotEmpty()) withContext(Dispatchers.IO) {
            verifyPartialHistory { cloud.uploadWatchRecords(credentials, watchRows, remoteHistory.associateBy { it.seriesId }) }
        }
        writePhase = "upload_favorites"
        if (favoritesToAdd.isNotEmpty()) withContext(Dispatchers.IO) {
            for (window in favoritesToAdd.chunked(FAVORITE_UPLOAD_CONCURRENCY)) {
                coroutineScope {
                    window.map { favorite ->
                        async { cloud.setFavorite(credentials, favorite.seriesId, add = true) }
                    }.awaitAll()
                }
            }
        }

        // 字节上游读副本存在短暂最终一致性延迟：写后回读未追平时，仅做有界只读补查，不重复写。
        var confirmedRead = read
        var confirmedHistory = remoteHistory
        var confirmedFavorites = remoteFavorites
        var unconfirmedHistory = watchRows
        var unconfirmedFavorites = favoritesToAdd
        if (watchRows.isNotEmpty() || favoritesToAdd.isNotEmpty()) {
            val maxChecks = RedfruitSyncRetryPolicy.CONFIRM_READBACK_DELAYS_MS.size + 1
            for (attempt in 0 until maxChecks) {
                if (attempt > 0) {
                    delay(RedfruitSyncRetryPolicy.CONFIRM_READBACK_DELAYS_MS[attempt - 1])
                }
                if (unconfirmedHistory.isNotEmpty()) {
                    writePhase = "confirm_history"
                    confirmedRead = readWithTransientRetry { fetchHistory(credentials) }
                    confirmedHistory = confirmedRead.rows
                    val confirmedHistoryBySeries = RedfruitSyncPolicy.latestBySeries(confirmedHistory)
                        .associateBy { it.seriesId }
                    unconfirmedHistory = watchRows.filterNot { row ->
                        RedfruitSyncPolicy.confirmsAtLeastAsNew(row, confirmedHistoryBySeries[row.seriesId])
                    }
                }
                if (unconfirmedFavorites.isNotEmpty()) {
                    writePhase = "confirm_favorites"
                    val latestFavorites = readWithTransientRetry {
                        cloud.favorites(credentials, shelfOwner, fetchMissingDetails = false)
                    }
                    val confirmedFavoriteIds = latestFavorites.mapTo(mutableSetOf()) { it.seriesId }
                    unconfirmedFavorites = favoritesToAdd.filter { it.seriesId !in confirmedFavoriteIds }
                    confirmedFavorites = mergeFavoriteMetadata(latestFavorites, remoteFavorites, localFavorites)
                }
                if (unconfirmedHistory.isEmpty() && unconfirmedFavorites.isEmpty()) break
            }
        }
        mutableStatus.update {
            it.copy(
                historyRead = confirmedRead,
                favorites = confirmedFavorites,
                historyFailed = false,
                favoritesFailed = false,
                historyLoading = false,
                favoritesLoading = false,
            )
        }
        val confirmedById = confirmedHistory.associateBy { it.seriesId }
        pendingProgress.entries.removeAll { (id, pending) ->
            !RedfruitSyncPolicy.isUploadableWatchRecord(pending.record) ||
                RedfruitSyncPolicy.confirmsAtLeastAsNew(pending.record, confirmedById[id])
        }
        val unconfirmedCount = unconfirmedHistory.size + unconfirmedFavorites.size
        val confirmedHistoryCount = (watchRows.size - unconfirmedHistory.size).coerceAtLeast(0)
        val confirmedFavoritesCount = (favoritesToAdd.size - unconfirmedFavorites.size).coerceAtLeast(0)
        val shouldPersistMerge = watchRows.isNotEmpty() || favoritesToAdd.isNotEmpty() ||
            prefetchedHistory == null || prefetchedFavorites == null || isInitialMerge
        writePhase = "save_merge"
        if (shouldPersistMerge) {
            val visibleHistory = filterVisibleCloudHistory(confirmedHistory)
            activeLibrary().mergeOfficialCloud(
                remoteHistory = visibleHistory,
                remoteFavorites = confirmedFavorites.filter { pendingFavorites[it.seriesId] != false },
                replaceLocalHistory = true,
                keepMissingHistory = confirmedRead.partial,
                preserveHistoryIds = pendingProgress.keys + unconfirmedHistory.map { it.seriesId },
                replaceLocalFavorites = true,
                preserveFavoriteIds = pendingFavorites.filterValues { it }.keys + unconfirmedFavorites.map { it.seriesId },
            )
            mutableStatus.update {
                it.copy(librarySyncedRevision = it.librarySyncedRevision + 1)
            }
        }
        lastCloudRefreshAt = System.currentTimeMillis()
        val cloudStars = confirmedFavorites.associateBy { it.seriesId }
        val missed = unconfirmedHistory.map { SyncConflict(it.seriesId, it, confirmedById[it.seriesId]) } +
            unconfirmedFavorites.map { SyncConflict(it.seriesId, favorite = true, localStar = it, remoteStar = cloudStars[it.seriesId]) }
        mutableStatus.update { state ->
            state.copy(conflicts = missed + state.conflicts.filter { item ->
                if (item.favorite) item.id in pendingFavorites else item.id in pendingHistoryDeletes
            }.filterNot { old -> missed.any { it.key == old.key } })
        }
        if (unconfirmedCount > 0) {
            writePhase = "confirm_merge"
            if (isInitialMerge) completeInitialMergeChoice()
            throw RedfruitCloudException(
                "红果云端尚未确认全部本机记录，请稍后重试",
                issue = SyncIssue.unconfirmed(unconfirmedHistory.isNotEmpty(), unconfirmedFavorites.isNotEmpty()),
            )
        }
        return confirmedHistoryCount to confirmedFavoritesCount
    }

    /** A later read can settle a lagging replica without repeating the write. */
    private suspend fun settleLateChanges(read: HistoryRead?, favorites: List<FavoriteEntity>?) {
        val state = status.value
        if (state.conflicts.isEmpty()) return
        // Test deletion against the raw response, never the list filtered for the local screen.
        val byId = read?.rows?.associateBy { it.seriesId }.orEmpty()
        val starIds = favorites?.mapTo(hashSetOf()) { it.seriesId }
        var persist = false
        val remaining = state.conflicts.filterNot { item ->
            val id = item.id
            when {
                item.favorite -> {
                    val add = pendingFavorites[id] ?: return@filterNot false
                    if (starIds == null || (id in starIds) != add || (item.localStar != null) != add) return@filterNot false
                    pendingFavorites.remove(id)
                    persist = true
                }
                read == null -> return@filterNot false
                item.deletedAt != null -> {
                    if (pendingHistoryDeletes[id] != item.deletedAt ||
                        !PendingSyncPolicy.deletionConfirmed(byId[id], item.deletedAt, read.partial)
                    ) return@filterNot false
                    pendingHistoryDeletes.remove(id)
                    dismissedHistory.remove(id)
                    persist = true
                }
                id !in pendingHistoryDeletes && PendingSyncPolicy.lateProgressConfirmed(
                    item, pendingProgress[id]?.record, byId[id],
                ) -> pendingProgress.remove(id)
                else -> return@filterNot false
            }
            true
        }
        if (remaining.size == state.conflicts.size) return
        mutableStatus.update {
            val wasUnconfirmed = it.writeSyncStatus == RedfruitWriteSyncStatus.FAILED &&
                it.writeIssue in setOf(SyncIssue.HISTORY, SyncIssue.FAVORITES, SyncIssue.BOTH)
            it.copy(
                conflicts = remaining,
                writeIssue = when {
                    !wasUnconfirmed -> it.writeIssue
                    remaining.isEmpty() -> null
                    else -> SyncIssue.unconfirmed(remaining.any { !it.favorite }, remaining.any { it.favorite })
                },
                writeSyncStatus = if (wasUnconfirmed && remaining.isEmpty()) RedfruitWriteSyncStatus.SUCCESS
                    else it.writeSyncStatus,
            )
        }
        PlayerDiagLog.i("AccountSync op=late_readback confirmed=${state.conflicts.size - remaining.size} pending=${remaining.size}")
        if (persist) persistCurrentSessionSafely()
    }

    private suspend fun processPendingChanges(
        credentials: RedfruitCredentials,
        owner: RedfruitCloudProfile,
        includeConflicts: Boolean = false,
    ) {
        var pass = 0
        while (pass < MAX_PENDING_PASSES &&
            (pendingProgress.isNotEmpty() || pendingFavorites.isNotEmpty() || pendingHistoryDeletes.isNotEmpty())
        ) {
            pass += 1
            pendingProgress.entries.removeAll { (seriesId, pending) ->
                seriesId in pendingHistoryDeletes || !RedfruitSyncPolicy.isUploadableWatchRecord(pending.record)
            }
            val policy = PendingSyncPolicy(if (includeConflicts) emptyList() else status.value.conflicts)
            val progressBatch = pendingProgress.values.filter { policy.progress(it.record) }
            val favoriteBatch = pendingFavorites.filter { (id, add) -> policy.favorite(id, add) }
            val deleteBatch = pendingHistoryDeletes.filter { (id, time) -> policy.deletion(id, time) }
            if (progressBatch.isEmpty() && favoriteBatch.isEmpty() && deleteBatch.isEmpty()) break
            writePhase = "fetch_pending"
            val beforeRead = if (progressBatch.isEmpty()) null else readWithTransientRetry { cloud.historyRead(credentials) }
            val remoteProgress = beforeRead?.rows.orEmpty()
            val remoteProgressBySeries = RedfruitSyncPolicy.latestBySeries(remoteProgress)
                .associateBy { it.seriesId }
            val shelfOwner = if (favoriteBatch.isEmpty()) owner else resolveShelfOwner(credentials, owner)
            val remoteFavoriteRows = if (favoriteBatch.isEmpty()) {
                emptyList()
            } else {
                readWithTransientRetry { cloud.favorites(credentials, shelfOwner, fetchMissingDetails = false) }
            }
            val remoteFavoriteIds = remoteFavoriteRows.mapTo(mutableSetOf()) { it.seriesId }

            val changed = progressBatch.mapNotNull { pending ->
                val row = pending.record
                val remote = remoteProgressBySeries[row.seriesId]
                if (pendingProgress[row.seriesId] != pending ||
                    RedfruitSyncPolicy.confirmsAtLeastAsNew(row, remote)
                ) null else row.copy(episodeCount = maxOf(pending.episodeCount, row.episodeCount))
            }
            writePhase = "upload_history"
            if (changed.isNotEmpty()) withContext(Dispatchers.IO) {
                verifyPartialHistory { cloud.uploadWatchRecords(credentials, changed, remoteProgressBySeries) }
            }
            if (deleteBatch.isNotEmpty()) {
                writePhase = "delete_history"
                verifyPartialHistory { cloud.deleteHistory(credentials, deleteBatch) }
            }
            val favoritesToChange = favoriteBatch.entries.filter { (seriesId, add) ->
                (seriesId in remoteFavoriteIds) != add
            }
            writePhase = "upload_favorites"
            if (favoritesToChange.isNotEmpty()) withContext(Dispatchers.IO) {
                for (window in favoritesToChange.chunked(FAVORITE_UPLOAD_CONCURRENCY)) {
                    coroutineScope {
                        window.map { (seriesId, add) ->
                            async { cloud.setFavorite(credentials, seriesId, add) }
                        }.awaitAll()
                    }
                }
            }

            val historyChanged = progressBatch.isNotEmpty() || deleteBatch.isNotEmpty()
            // If the fresh preflight read already covers the pending progress, reuse it.
            var progressRead = beforeRead?.takeIf { changed.isEmpty() && deleteBatch.isEmpty() }
            var confirmedProgress = progressRead?.rows.orEmpty()
            var confirmedProgressBySeries = if (progressRead != null) remoteProgressBySeries else emptyMap()
            var confirmedFavoriteRows = emptyList<FavoriteEntity>()
            var confirmedFavoriteIds = emptySet<String>()
            var progressConfirmed = progressBatch.isEmpty() || progressRead != null
            var deletesConfirmed = deleteBatch.isEmpty()
            var favoritesConfirmed = favoriteBatch.isEmpty()

            val maxChecks = RedfruitSyncRetryPolicy.CONFIRM_READBACK_DELAYS_MS.size + 1
            for (attempt in 0 until maxChecks) {
                if (attempt > 0) {
                    delay(RedfruitSyncRetryPolicy.CONFIRM_READBACK_DELAYS_MS[attempt - 1])
                }
                if (historyChanged && (!progressConfirmed || !deletesConfirmed)) {
                    writePhase = "confirm_history"
                    val readback = readWithTransientRetry { fetchHistory(credentials) }
                    progressRead = readback
                    confirmedProgress = readback.rows
                    confirmedProgressBySeries = RedfruitSyncPolicy.latestBySeries(confirmedProgress)
                        .associateBy { it.seriesId }
                    progressConfirmed = progressBatch.all { pending ->
                        pendingProgress[pending.record.seriesId] != pending || RedfruitSyncPolicy.confirmsAtLeastAsNew(
                            pending.record,
                            confirmedProgressBySeries[pending.record.seriesId],
                        )
                    }
                    deletesConfirmed = deleteBatch.all { (seriesId, deletedAtMs) ->
                        pendingHistoryDeletes[seriesId] != deletedAtMs || PendingSyncPolicy.deletionConfirmed(
                            confirmedProgressBySeries[seriesId], deletedAtMs, readback.partial,
                        )
                    }
                }
                if (favoriteBatch.isNotEmpty() && !favoritesConfirmed) {
                    writePhase = "confirm_favorites"
                    val latestFavorites = readWithTransientRetry {
                        cloud.favorites(credentials, shelfOwner, fetchMissingDetails = false)
                    }
                    confirmedFavoriteRows = mergeFavoriteMetadata(
                        latestFavorites,
                        status.value.favorites.orEmpty(),
                        activeLibrary().favorites.list(),
                    )
                    confirmedFavoriteIds = confirmedFavoriteRows.mapTo(mutableSetOf()) { it.seriesId }
                    favoritesConfirmed = favoriteBatch.all { (seriesId, add) ->
                        pendingFavorites[seriesId] != add || (seriesId in confirmedFavoriteIds) == add
                    }
                }
                if (progressConfirmed && deletesConfirmed && favoritesConfirmed) break
            }

            for (pending in progressBatch) {
                val row = pending.record
                if (pendingProgress[row.seriesId] == pending &&
                    RedfruitSyncPolicy.confirmsAtLeastAsNew(row, confirmedProgressBySeries[row.seriesId])
                ) {
                    pendingProgress.remove(row.seriesId)
                }
            }
            for ((seriesId, deletedAtMs) in deleteBatch) {
                val remoteRow = confirmedProgressBySeries[seriesId]
                val confirmedGone = PendingSyncPolicy.deletionConfirmed(remoteRow, deletedAtMs, progressRead?.partial != false)
                if (pendingHistoryDeletes[seriesId] == deletedAtMs && confirmedGone) {
                    pendingHistoryDeletes.remove(seriesId)
                    dismissedHistory.remove(seriesId)
                }
            }
            for ((seriesId, add) in favoriteBatch) {
                if (pendingFavorites[seriesId] == add && ((seriesId in confirmedFavoriteIds) == add)) {
                    pendingFavorites.remove(seriesId)
                }
            }
            if (favoriteBatch.isNotEmpty() || deleteBatch.isNotEmpty()) persistCurrentSession()

            val batchKeys = progressBatch.map { false to it.record.seriesId }.toSet() +
                deleteBatch.keys.map { false to it } + favoriteBatch.keys.map { true to it }
            val pendingRows = buildList {
                for (p in progressBatch) {
                    val id = p.record.seriesId
                    if (pendingProgress[id] == p) add(SyncConflict(id, p.record, confirmedProgressBySeries[id]))
                }
                for ((id, time) in deleteBatch) if (pendingHistoryDeletes[id] == time) {
                    add(SyncConflict(id, remote = confirmedProgressBySeries[id], deletedAt = time))
                }
                for ((id, addStar) in favoriteBatch) if (pendingFavorites[id] == addStar) {
                    val star = activeLibrary().favorites.find(id)
                    if ((star != null) == addStar) add(SyncConflict(id, favorite = true, localStar = star,
                        remoteStar = confirmedFavoriteRows.firstOrNull { it.seriesId == id }))
                }
            }
            mutableStatus.update { state ->
                state.copy(conflicts = state.conflicts.filterNot { it.key in batchKeys } + pendingRows)
            }
            // A lagging row must not roll back or delay acknowledgement of other titles.
            writePhase = "save_pending"
            val visibleProgress = if (!historyChanged) {
                emptyList()
            } else {
                filterVisibleCloudHistory(confirmedProgress)
            }
            activeLibrary().mergeOfficialCloud(
                remoteHistory = visibleProgress,
                remoteFavorites = confirmedFavoriteRows.filter { pendingFavorites[it.seriesId] != false },
                replaceLocalHistory = historyChanged,
                keepMissingHistory = progressRead?.partial == true || pendingRows.any { !it.favorite },
                preserveHistoryIds = pendingProgress.keys + status.value.conflicts.filterNot { it.favorite }.map { it.id },
                replaceLocalFavorites = favoriteBatch.isNotEmpty() && pendingRows.none { it.favorite },
                preserveFavoriteIds = pendingFavorites.filterValues { it }.keys + status.value.conflicts.filter { it.favorite }.map { it.id },
            )
            if (session !== credentials) throw CancellationException("账号已切换")
            settleLateChanges(progressRead, confirmedFavoriteRows.takeIf { favoriteBatch.isNotEmpty() })
            val confirmedWrites = changed.count { row ->
                RedfruitSyncPolicy.confirmsAtLeastAsNew(row, confirmedProgressBySeries[row.seriesId])
            }
            val confirmedStars = favoritesToChange.count { (id, add) -> (id in confirmedFavoriteIds) == add }
            mutableStatus.update {
                it.copy(
                    uploadedHistoryCount = it.uploadedHistoryCount + confirmedWrites,
                    uploadedFavoriteCount = it.uploadedFavoriteCount + confirmedStars,
                )
            }
            if (confirmedProgress.isNotEmpty() || historyChanged) {
                mutableStatus.update {
                    it.copy(
                        historyRead = progressRead ?: it.historyRead,
                        historyFailed = false,
                        librarySyncedRevision = it.librarySyncedRevision + 1,
                    )
                }
            }
            if (confirmedFavoriteRows.isNotEmpty() || favoriteBatch.isNotEmpty()) {
                mutableStatus.update {
                    it.copy(
                        favorites = confirmedFavoriteRows,
                        favoritesFailed = false,
                        librarySyncedRevision = it.librarySyncedRevision + 1,
                    )
                }
            }
            if (pendingRows.isNotEmpty()) {
                writePhase = "confirm_pending"
                val watch = pendingRows.filter { it.local != null }
                PlayerDiagLog.w("AccountSync op=pending_readback missing=${watch.count { it.remote == null }} " +
                    "behind=${watch.count { it.remote != null }} deletes=${pendingRows.count { it.deletedAt != null }} " +
                    "stars=${pendingRows.count { it.favorite }} partial=${progressRead?.partial == true}")
                throw RedfruitCloudException(
                    "红果云端尚未确认本次进度、历史或收藏变更",
                    issue = SyncIssue.unconfirmed(pendingRows.any { !it.favorite }, pendingRows.any { it.favorite }),
                )
            }
        }
    }

    private fun schedulePendingChanges(waitMs: Long) {
        if (!autoSyncEnabled || session == null || writeSyncJob?.isActive == true) return
        if (!hasPendingWrites()) return
        val credentials = session ?: return
        val owner = profile ?: return
        // A forced save on pause/exit or "sync now" must not wait behind the
        // normal coalescing delay, or cancel an HTTP write already in flight.
        if (waitMs > 0) {
            if (deferredWrite?.isActive == true && waitMs >= PROGRESS_UPLOAD_DELAY) return
            deferredWrite?.cancel()
            deferredWrite = scope.launch {
                delay(waitMs)
                deferredWrite = null
                if (session === credentials && hasPendingWrites()) schedulePendingChanges(0)
            }
            return
        }
        deferredWrite?.cancel()
        deferredWrite = null
        cancelAutoRetry(resetAttempts = false)
        writeSyncJob = scope.launch {
            PlayerDiagLog.i("AccountSync op=pending result=start")
            try {
                mutableStatus.update {
                    it.copy(
                        writeSyncStatus = RedfruitWriteSyncStatus.RUNNING, reviewChanged = false, reviewBehind = 0,
                        writeIssue = null,
                        uploadedHistoryCount = 0,
                        uploadedFavoriteCount = 0,
                    )
                }
                withTimeout(WRITE_SYNC_TIMEOUT_MS) {
                    processPendingChanges(credentials, owner)
                }
                cancelAutoRetry(resetAttempts = true)
                mutableStatus.update { state ->
                    if (state.conflicts.isEmpty()) state.copy(writeSyncStatus = RedfruitWriteSyncStatus.SUCCESS)
                    else state.copy(
                        writeSyncStatus = RedfruitWriteSyncStatus.FAILED,
                        writeIssue = SyncIssue.unconfirmed(state.conflicts.any { !it.favorite }, state.conflicts.any { it.favorite }),
                    )
                }
                val held = status.value.outstandingCount
                if (held == 0) PlayerDiagLog.i("AccountSync op=pending result=confirmed")
                else PlayerDiagLog.i("AccountSync op=pending result=deferred pending=$held")
            } catch (error: TimeoutCancellationException) {
                failWrite("pending", error)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (error is RedfruitCloudException && error.authenticationRejected) {
                    cancelAutoRetry(resetAttempts = true)
                    showError(RedfruitAccountError.CLOUD_SESSION)
                }
                failWrite("pending", error)
            } finally {
                writeSyncJob = null
                ensureNotStuckRunning()
                if (hasPendingWrites() && (status.value.writeSyncStatus == RedfruitWriteSyncStatus.SUCCESS ||
                    status.value.conflicts.isNotEmpty() && status.value.writeIssue in
                        setOf(SyncIssue.HISTORY, SyncIssue.FAVORITES, SyncIssue.BOTH))
                ) {
                    schedulePendingChanges(nextPendingDeferDelayMs())
                }
                syncNetworkRecoveryRegistration()
            }
        }
    }

    private suspend fun hasLocalAheadOfRemote(remoteHistory: List<WatchHistoryEntity>): Boolean {
        val localHistory = activeLibrary().snapshot().history.filter(RedfruitSyncPolicy::isUploadableWatchRecord)
        return RedfruitSyncPolicy.progressToUpload(
            local = localHistory,
            remote = remoteHistory,
            includeLocalOnly = false,
            pendingIds = pendingProgress.keys,
        ).any { it.seriesId !in pendingHistoryDeletes }
    }

    private fun mergeFavoriteMetadata(
        latest: List<FavoriteEntity>,
        previousCloud: List<FavoriteEntity>,
        local: List<FavoriteEntity>,
    ): List<FavoriteEntity> {
        val fallbackById = (local + previousCloud).associateBy { it.seriesId }
        return latest.map { row ->
            val fallback = fallbackById[row.seriesId]
            row.copy(
                seriesTitle = row.seriesTitle.ifBlank { fallback?.seriesTitle.orEmpty().ifBlank { "剧集 ${row.seriesId}" } },
                cover = row.cover.ifBlank { fallback?.cover.orEmpty() },
                episodeCount = row.episodeCount.takeIf { it > 0 } ?: fallback?.episodeCount ?: 0,
            )
        }
    }

    private fun ensureNotStuckRunning() {
        if (status.value.writeSyncStatus != RedfruitWriteSyncStatus.RUNNING) return
        val fallback = when {
            session == null -> RedfruitWriteSyncStatus.DISABLED
            autoSyncEnabled -> RedfruitWriteSyncStatus.IDLE
            else -> RedfruitWriteSyncStatus.DISABLED
        }
        mutableStatus.update { it.copy(writeSyncStatus = fallback) }
    }

    private fun nextPendingDeferDelayMs(): Long =
        if (pendingFavorites.isNotEmpty() || pendingHistoryDeletes.isNotEmpty()) FAVORITE_UPLOAD_DELAY
        else PROGRESS_UPLOAD_DELAY

    private fun hasPendingWrites(): Boolean {
        val policy = PendingSyncPolicy(status.value.conflicts)
        return pendingProgress.values.any { policy.progress(it.record) } ||
            pendingFavorites.any { (id, add) -> policy.favorite(id, add) } ||
            pendingHistoryDeletes.any { (id, time) -> policy.deletion(id, time) }
    }

    private fun cancelAutoRetry(resetAttempts: Boolean) {
        autoRetryJob?.cancel()
        autoRetryJob = null
        if (resetAttempts) autoRetryAttempt = 0
    }

    private fun scheduleReadRetry(httpStatus: Int?) {
        if (session == null || profile == null) return
        val state = status.value
        if (state.restoring || state.error == RedfruitAccountError.CLOUD_SESSION) return
        val delayMs = RedfruitSyncRetryPolicy.nextBackoffDelayMs(autoRetryAttempt, httpStatus) ?: return
        autoRetryAttempt += 1
        autoRetryJob?.cancel()
        autoRetryJob = scope.launch {
            delay(delayMs)
            autoRetryJob = null
            val current = status.value
            if (session == null || profile == null || current.restoring ||
                current.busy || current.writeSyncStatus == RedfruitWriteSyncStatus.RUNNING ||
                current.error == RedfruitAccountError.CLOUD_SESSION
            ) return@launch
            if (current.historyFailed || current.favoritesFailed) {
                refresh(userInitiated = false)
            }
        }
    }

    /** 幂等读（history / favorites）：对休眠断链等瞬时错误快速补读 1 次；绝不重试 401/429。 */
    private suspend fun <T> readWithTransientRetry(block: suspend () -> T): T = withContext(Dispatchers.IO) {
        try {
            block()
        } catch (error: Throwable) {
            if (!RedfruitSyncRetryPolicy.isFastReadRetryable(error)) throw error
            delay(RedfruitSyncRetryPolicy.READ_TRANSIENT_RETRY_DELAY_MS)
            block()
        }
    }

    /**
     * 按需管理网络恢复监听：仅在「已登录且存在同步失败或待上传队列」时注册，
     * 恢复正常或登出后立即注销，避免健康/游客态常驻系统网络回调消耗手表电量。
     */
    private fun syncNetworkRecoveryRegistration() {
        val state = status.value
        val recoverWrites = mayRecoverWrite(state, networkChanged = true)
        val needed = RedfruitSyncRetryPolicy.networkRecoveryAction(
            loggedIn = session != null && profile != null && !state.restoring,
            busy = false,
            writeRunning = false,
            needsInitialMergeChoice = state.needsInitialMergeChoice,
            authRejected = state.error == RedfruitAccountError.CLOUD_SESSION,
            autoSyncEnabled = autoSyncEnabled,
            historyFailed = state.historyFailed,
            favoritesFailed = state.favoritesFailed,
            writeFailed = recoverWrites && state.writeSyncStatus == RedfruitWriteSyncStatus.FAILED,
            hasPendingWrites = recoverWrites && hasPendingWrites(),
        ) != RedfruitSyncRetryPolicy.ForegroundAction.NONE
        if (needed) {
            registerNetworkRecoveryCallback()
        } else {
            unregisterNetworkRecoveryCallback()
        }
    }

    /** 监听系统默认网络恢复：手表息屏重连 Wi-Fi/蜂窝后自动补齐失败或待上传同步。 */
    private fun registerNetworkRecoveryCallback() {
        if (networkRecoveryCallback != null) return
        runCatching {
            val cm = appContext.getSystemService(ConnectivityManager::class.java) ?: return
            val transitions = SyncNetworkTransitions(cm.activeNetwork)
            val callback = object : ConnectivityManager.NetworkCallback() {
                override fun onLost(network: Network) {
                    transitions.lost(network)
                }

                override fun onAvailable(network: Network) {
                    if (!transitions.available(network)) return
                    val source = this
                    scope.launch {
                        if (networkRecoveryCallback !== source) return@launch
                        networkRecoveryJob?.cancel()
                        networkRecoveryJob = launch recovery@ {
                            delay(RedfruitSyncRetryPolicy.NETWORK_RECOVERY_SETTLE_DELAY_MS)
                            if (networkRecoveryCallback !== source || cm.activeNetwork != network) return@recovery
                            val state = status.value
                            val recoverWrites = mayRecoverWrite(state, networkChanged = true)
                            val action = RedfruitSyncRetryPolicy.networkRecoveryAction(
                                loggedIn = session != null && profile != null && !state.restoring,
                                busy = state.busy,
                                writeRunning = state.writeSyncStatus == RedfruitWriteSyncStatus.RUNNING,
                                needsInitialMergeChoice = state.needsInitialMergeChoice,
                                authRejected = state.error == RedfruitAccountError.CLOUD_SESSION,
                                autoSyncEnabled = autoSyncEnabled,
                                historyFailed = state.historyFailed,
                                favoritesFailed = state.favoritesFailed,
                                writeFailed = recoverWrites && state.writeSyncStatus == RedfruitWriteSyncStatus.FAILED,
                                hasPendingWrites = recoverWrites && hasPendingWrites(),
                            )
                            when (action) {
                                RedfruitSyncRetryPolicy.ForegroundAction.REFRESH -> {
                                    cancelAutoRetry(resetAttempts = true)
                                    refresh(userInitiated = false)
                                }
                                RedfruitSyncRetryPolicy.ForegroundAction.SYNC_LOCAL -> {
                                    cancelAutoRetry(resetAttempts = true)
                                    syncLocalNow(userInitiated = false)
                                }
                                RedfruitSyncRetryPolicy.ForegroundAction.NONE -> {
                                    syncNetworkRecoveryRegistration()
                                }
                            }
                        }
                    }
                }
            }
            cm.registerDefaultNetworkCallback(callback)
            networkRecoveryCallback = callback
        }
    }

    private fun unregisterNetworkRecoveryCallback() {
        val callback = networkRecoveryCallback ?: return
        networkRecoveryCallback = null
        runCatching {
            appContext.getSystemService(ConnectivityManager::class.java)
                ?.unregisterNetworkCallback(callback)
        }
    }

    /**
     * 用 `/reading/user/info`（必要时补 basic_info）刷新昵称与头像，写回会话。
     * 旧会话无 avatarUrl 时靠此路径补齐。
     */
    private suspend fun refreshLoggedInProfile(
        credentials: RedfruitCredentials,
        owner: RedfruitCloudProfile,
    ): RedfruitCloudProfile {
        val verified = cloud.profile(credentials)
        if (verified.id != owner.id) {
            throw RedfruitCloudException("红果账号身份已变更，请重新登录", authenticationRejected = true)
        }
        val merged = verified.copy(
            shelfUserId = verified.shelfUserId ?: owner.shelfUserId,
            avatarUrl = verified.avatarUrl.ifBlank { owner.avatarUrl },
        )
        profile = merged
        mutableStatus.update {
            it.copy(
                accountName = merged.name,
                accountAvatarUrl = merged.avatarUrl.takeIf { url -> url.isNotBlank() },
            )
        }
        try {
            persistCurrentSession()
        } catch (_: LocalStorageError) {
            // 刷新展示优先；落盘失败不阻断本次 UI。
        }
        return merged
    }

    private suspend fun resolveShelfOwner(
        credentials: RedfruitCredentials,
        owner: RedfruitCloudProfile,
    ): RedfruitCloudProfile {
        if (owner.shelfUserId != null) return owner
        // Older session files had only the business ID, which need not be the shelf's user ID.
        return refreshLoggedInProfile(credentials, owner)
    }

    private suspend fun filterVisibleCloudHistory(
        remoteHistory: List<WatchHistoryEntity>,
    ): List<WatchHistoryEntity> {
        val pruned = RedfruitSyncPolicy.pruneDismissedHistory(remoteHistory, dismissedHistory)
        if (pruned != dismissedHistory) {
            dismissedHistory.clear()
            dismissedHistory.putAll(pruned)
            persistCurrentSessionSafely()
        }
        return RedfruitSyncPolicy.filterDismissedHistory(
            remote = remoteHistory,
            dismissed = dismissedHistory,
            clearedAtMs = historyClearedAtMs,
            restoredIds = pendingProgress.keys,
        )
    }

    private fun trimDismissedHistory() {
        while (dismissedHistory.size > MAX_DISMISSED_HISTORY) {
            val oldestKey = dismissedHistory.keys.firstOrNull() ?: break
            dismissedHistory.remove(oldestKey)
        }
    }

    private fun trimPendingHistoryDeletes() {
        while (pendingHistoryDeletes.size > MAX_DISMISSED_HISTORY) {
            val oldestKey = pendingHistoryDeletes.keys.firstOrNull() ?: break
            pendingHistoryDeletes.remove(oldestKey)
        }
    }

    private suspend fun persistCurrentSessionSafely() {
        try {
            persistCurrentSession()
        } catch (_: Exception) {
            // Keep UI and in-memory state consistent even if disk write fails transiently.
        }
    }

    private suspend fun persistSession(
        credentials: RedfruitCredentials,
        owner: RedfruitCloudProfile,
        mergeCounts: Pair<Int, Int>?,
    ) {
        val credentialsToStore = credentials.withPassportUserId(passportUserId)
        withContext(Dispatchers.IO) {
            try {
                sessionFile.write(
                    StoredRedfruitSession(
                        credentialsToStore,
                        owner,
                        autoSyncEnabled,
                        pendingFavorites.toMap(),
                        autoSyncConfigured = true,
                        accountLibraryConfigured = true,
                        initialMergeHistoryCount = mergeCounts?.first ?: 0,
                        initialMergeFavoriteCount = mergeCounts?.second ?: 0,
                        dismissedHistory = dismissedHistory.toMap(),
                        historyClearedAtMs = historyClearedAtMs,
                        pendingHistoryDeletes = pendingHistoryDeletes.toMap(),
                    ).toJson(),
                )
            } catch (_: IOException) {
                throw LocalStorageError()
            }
        }
    }

    private suspend fun persistCurrentSession() = sessionWriteMutex.withLock {
        val credentials = session ?: return@withLock
        val owner = profile ?: return@withLock
        val credentialsToStore = credentials.withPassportUserId(passportUserId)
        withContext(Dispatchers.IO) {
            try {
                sessionFile.write(
                    StoredRedfruitSession(
                        credentialsToStore,
                        owner,
                        autoSyncEnabled,
                        pendingFavorites.toMap(),
                        autoSyncConfigured = true,
                        accountLibraryConfigured = true,
                        initialMergeHistoryCount = initialMergeCounts?.first ?: 0,
                        initialMergeFavoriteCount = initialMergeCounts?.second ?: 0,
                        dismissedHistory = dismissedHistory.toMap(),
                        historyClearedAtMs = historyClearedAtMs,
                        pendingHistoryDeletes = pendingHistoryDeletes.toMap(),
                    ).toJson(),
                )
            } catch (_: IOException) {
                throw LocalStorageError()
            }
        }
    }

    private suspend fun <T : Any> readResult(stage: String, block: suspend () -> T): Result<T> {
        val started = SystemClock.elapsedRealtime()
        return try {
            val data = boundedLibraryRead(block = block)
            PlayerDiagLog.i("AccountSync op=$stage result=ok ms=${SystemClock.elapsedRealtime() - started}")
            Result.success(data)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val http = (e as? RedfruitCloudException)?.httpStatus ?: 0
            PlayerDiagLog.w("AccountSync op=$stage result=${SyncIssue.classify(e)} http=$http ms=${SystemClock.elapsedRealtime() - started}")
            if (e is RedfruitCloudException && e.authenticationRejected) throw e
            Result.failure(e)
        }
    }

    private suspend fun clearSession() {
        onlineCatalog = null
        onlineReader = null
        lastUploadedPage = null
        novelUpload?.cancel()
        novelUpload = null
        cancelAutoRetry(resetAttempts = true)
        unregisterNetworkRecoveryCallback()
        networkRecoveryJob?.cancel()
        networkRecoveryJob = null
        deferredWrite?.cancel()
        deferredWrite = null
        writeSyncJob?.cancel()
        writeSyncJob = null
        accountLibrary?.forgetPendingWatchProgress()
        withContext(Dispatchers.IO) {
            try {
                sessionFile.clear()
            } catch (_: IOException) {
                throw LocalStorageError()
            }
        }
        session = null
        profile = null
        passportUserId = ""
        passportUserIdAttemptedOwner = null
        accountLibrary = null
        autoSyncEnabled = false
        lastCloudRefreshAt = 0L
        initialMergeCounts = null
        pendingProgress.clear()
        pendingFavorites.clear()
        pendingHistoryDeletes.clear()
        dismissedHistory.clear()
        historyClearedAtMs = 0L
        mutableStatus.update {
            it.copy(
                accountName = null,
                accountAvatarUrl = null,
                writeIssue = null,
                conflicts = emptyList(), reviewChanged = false, reviewBehind = 0,
                readIssue = null,
                historyRead = null,
                favorites = null,
                historyFailed = false,
                favoritesFailed = false,
                needsInitialMergeChoice = false,
                localHistoryCount = 0,
                localFavoriteCount = 0,
                autoSyncEnabled = false,
                writeSyncStatus = RedfruitWriteSyncStatus.DISABLED,
                uploadedHistoryCount = 0,
                uploadedFavoriteCount = 0,
            )
        }
    }

    private fun perform(block: suspend () -> Unit) {
        val version = ++generation
        mutableStatus.update { it.copy(busy = true, error = null) }
        request = scope.launch {
            try {
                block()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: RedfruitPhoneException) {
                val kind = when (error.kind) {
                    RedfruitPhoneFailure.INVALID_NUMBER -> RedfruitAccountError.PHONE_NUMBER
                    RedfruitPhoneFailure.INVALID_CODE -> RedfruitAccountError.PHONE_CODE
                    RedfruitPhoneFailure.EXPIRED -> RedfruitAccountError.PHONE_EXPIRED
                    RedfruitPhoneFailure.WAIT -> RedfruitAccountError.PHONE_WAIT
                    RedfruitPhoneFailure.ADDITIONAL_VERIFICATION -> RedfruitAccountError.VERIFY_REQUIRED
                    RedfruitPhoneFailure.REJECTED -> RedfruitAccountError.SERVICE
                }
                error.retrySeconds?.let { seconds ->
                    mutableStatus.update { it.copy(smsRetryAt = SystemClock.elapsedRealtime() + seconds * 1000L) }
                }
                if (kind == RedfruitAccountError.PHONE_EXPIRED) {
                    mutableStatus.update { it.copy(smsRequested = false, mfa = null) }
                }
                showError(kind)
            } catch (_: LocalStorageError) {
                showError(RedfruitAccountError.STORAGE)
            } catch (_: IOException) {
                showError(RedfruitAccountError.NETWORK)
            } catch (_: Exception) {
                showError(RedfruitAccountError.SERVICE)
            } finally {
                if (version == generation) mutableStatus.update { it.copy(busy = false) }
            }
        }
    }

    private fun showError(error: RedfruitAccountError) {
        mutableStatus.update { it.copy(error = error) }
    }

    private companion object {
        const val PROGRESS_UPLOAD_DELAY = 15_000L
        const val FAVORITE_UPLOAD_DELAY = 800L
        const val CLOUD_REFRESH_INTERVAL = 180_000L
        const val WRITE_SYNC_TIMEOUT_MS = 45_000L
        const val MAX_PENDING_PASSES = 2
        const val FAVORITE_UPLOAD_CONCURRENCY = 4
        const val MAX_DISMISSED_HISTORY = 500
    }

    private data class Quad<A, B, C, D>(val first: A, val second: B, val third: C, val fourth: D)

    private class LocalStorageError : IOException()
}

internal data class StoredRedfruitSession(
    val credentials: RedfruitCredentials,
    val profile: RedfruitCloudProfile,
    val autoSyncEnabled: Boolean = false,
    val pendingFavoriteChanges: Map<String, Boolean> = emptyMap(),
    val autoSyncConfigured: Boolean = false,
    val accountLibraryConfigured: Boolean = false,
    val initialMergeHistoryCount: Int = 0,
    val initialMergeFavoriteCount: Int = 0,
    val dismissedHistory: Map<String, DismissedHistoryMark> = emptyMap(),
    val historyClearedAtMs: Long = 0L,
    val pendingHistoryDeletes: Map<String, Long> = emptyMap(),
) {
    val initialMergeCounts: Pair<Int, Int>?
        get() = (initialMergeHistoryCount to initialMergeFavoriteCount)
            .takeIf { it.first > 0 || it.second > 0 }

    fun toJson(): JSONObject = JSONObject()
        .put("cookie", credentials.cookie)
        .put("token", credentials.token)
        .apply {
            if (credentials.passportUserId.isNumericId()) {
                put("passportUserId", credentials.passportUserId)
            }
        }
        .put("accountId", profile.id)
        .put("accountName", profile.name)
        .put("shelfUserId", profile.shelfUserId)
        .put("avatarUrl", profile.avatarUrl)
        .put("autoSyncEnabled", autoSyncEnabled)
        .put("autoSyncConfigured", autoSyncConfigured)
        .put("accountLibraryConfigured", accountLibraryConfigured)
        .put("initialMergeHistoryCount", initialMergeHistoryCount.coerceAtLeast(0))
        .put("initialMergeFavoriteCount", initialMergeFavoriteCount.coerceAtLeast(0))
        .put("historyClearedAtMs", historyClearedAtMs.coerceAtLeast(0L))
        .put(
            "pendingFavoriteChanges",
            JSONObject().apply {
                pendingFavoriteChanges.forEach { (seriesId, add) -> put(seriesId, add) }
            },
        )
        .put(
            "dismissedHistory",
            JSONObject().apply {
                dismissedHistory.forEach { (seriesId, mark) ->
                    put(
                        seriesId,
                        JSONObject()
                            .put("ep", mark.episodeNumber.coerceAtLeast(0))
                            .put("at", mark.updatedAt.coerceAtLeast(0L)),
                    )
                }
            },
        )
        .put(
            "pendingHistoryDeletes",
            JSONObject().apply {
                pendingHistoryDeletes.forEach { (seriesId, deletedAtMs) ->
                    put(seriesId, deletedAtMs.coerceAtLeast(1L))
                }
            },
        )

    companion object {
        fun read(json: JSONObject): StoredRedfruitSession {
            val pendingFavorites = linkedMapOf<String, Boolean>()
            json.optJSONObject("pendingFavoriteChanges")?.let { values ->
                val keys = values.keys()
                while (keys.hasNext()) {
                    val seriesId = keys.next()
                    val desired = values.opt(seriesId)
                    if (seriesId.matches(Regex("[0-9]{1,30}")) && desired is Boolean) {
                        pendingFavorites[seriesId] = desired
                    }
                }
            }
            val dismissedHistory = linkedMapOf<String, DismissedHistoryMark>()
            json.optJSONObject("dismissedHistory")?.let { values ->
                val keys = values.keys()
                while (keys.hasNext() && dismissedHistory.size < 500) {
                    val seriesId = keys.next()
                    val obj = values.optJSONObject(seriesId) ?: continue
                    if (seriesId.matches(Regex("[0-9]{1,30}"))) {
                        dismissedHistory[seriesId] = DismissedHistoryMark(
                            episodeNumber = obj.optInt("ep", 0).coerceIn(0, 100_000),
                            updatedAt = obj.optLong("at", 0L).coerceAtLeast(0L),
                        )
                    }
                }
            }
            val pendingHistoryDeletes = linkedMapOf<String, Long>()
            json.optJSONObject("pendingHistoryDeletes")?.let { values ->
                val keys = values.keys()
                while (keys.hasNext() && pendingHistoryDeletes.size < 500) {
                    val seriesId = keys.next()
                    val deletedAtMs = values.optLong(seriesId, 0L)
                    if (seriesId.matches(Regex("[0-9]{1,30}")) && deletedAtMs > 0L) {
                        pendingHistoryDeletes[seriesId] = deletedAtMs
                    }
                }
            }
            return StoredRedfruitSession(
                credentials = RedfruitCredentials(
                    cookie = json.getString("cookie"),
                    token = json.optString("token"),
                    passportUserId = json.optString("passportUserId").trim().takeIf { it.isNumericId() }.orEmpty(),
                ),
                profile = RedfruitCloudProfile(
                    id = json.getString("accountId"),
                    name = json.getString("accountName"),
                    shelfUserId = (json.opt("shelfUserId") as? String)?.takeIf(String::isNotBlank),
                    avatarUrl = json.optString("avatarUrl").orEmpty(),
                ),
                autoSyncEnabled = json.optBoolean("autoSyncEnabled", false),
                pendingFavoriteChanges = pendingFavorites,
                autoSyncConfigured = json.has("autoSyncConfigured") &&
                    json.optBoolean("autoSyncConfigured", false),
                accountLibraryConfigured = json.has("accountLibraryConfigured") &&
                    json.optBoolean("accountLibraryConfigured", false),
                initialMergeHistoryCount = json.optInt("initialMergeHistoryCount", 0).coerceIn(0, 100_000),
                initialMergeFavoriteCount = json.optInt("initialMergeFavoriteCount", 0).coerceIn(0, 100_000),
                dismissedHistory = dismissedHistory,
                historyClearedAtMs = json.optLong("historyClearedAtMs", 0L).coerceAtLeast(0L),
                pendingHistoryDeletes = pendingHistoryDeletes,
            )
        }
    }
}

private fun LocalLibrary.Snapshot.officialRedfruitCounts(): Pair<Int, Int> =
    history.count { it.source == "APP" && it.seriesId.isNumericId() } to
        favorites.count { it.source == "APP" && it.seriesId.isNumericId() }

private fun RedfruitCredentials.withPassportUserId(resolved: String): RedfruitCredentials {
    val uid = resolved.takeIf { it.isNumericId() } ?: passportUserId.takeIf { it.isNumericId() }.orEmpty()
    return if (uid == passportUserId) this else copy(passportUserId = uid)
}

private fun String.isNumericId(): Boolean =
    length in 1..30 && all { it in '0'..'9' } && any { it != '0' }
