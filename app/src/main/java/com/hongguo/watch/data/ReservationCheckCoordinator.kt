package com.hongguo.watch.data

import android.content.Context
import android.util.Log
import com.hongguo.watch.data.redfruit.RedfruitAccountManager
import com.hongguo.watch.data.redfruit.RedfruitCloudLibrary
import com.hongguo.watch.data.redfruit.RedfruitReservation
import com.hongguo.watch.data.redfruit.RedfruitReservationTab
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * 预约新剧上线监测协调器（AppContainer 单例）。
 *
 * 同时支撑：
 * 1. 前台回显（「我的」页未读上线红点摘要 `onlineUnreadText` + 本机待上线数）。
 * 2. 后台周期 JobService 与前台自动检查（冷却期内去重）。
 * 3. 登录态走官方云端 `MySubscribedClient(13)`；游客态或详情页手动预约项走 `detail()` 轻量探测。
 */
internal class ReservationCheckCoordinator(
    context: Context,
    private val redfruitAccount: RedfruitAccountManager,
    private val repository: ContentRepository,
    private val settings: SettingsStore,
) {
    private val appContext = context.applicationContext
    private val store = ReservationMonitorStore(appContext)
    private val mutex = Mutex()

    data class BadgeState(
        val onlineUnreadText: String = "",
        val pendingCount: Int = 0,
    )

    data class CheckOutcome(
        val alerts: List<ReleasedReservation> = emptyList(),
        val postedCount: Int = 0,
        val onlineUnreadText: String = "",
        val skippedCooldown: Boolean = false,
        val errorMessage: String? = null,
    )

    private val mutableBadge = MutableStateFlow(BadgeState())
    val badgeState = mutableBadge.asStateFlow()

    fun refreshBadgeFromStore() {
        val snap = store.snapshot(redfruitAccount.currentAccountKey())
        mutableBadge.value = BadgeState(
            onlineUnreadText = snap.onlineUnreadText,
            pendingCount = snap.tracked.size,
        )
    }

    fun isTracked(seriesId: String): Boolean =
        store.isTracked(seriesId, redfruitAccount.currentAccountKey())

    fun trackedPending(): List<TrackedReservation> =
        store.snapshot(redfruitAccount.currentAccountKey()).tracked

    fun releasedHistory(): List<ReleasedReservation> =
        store.snapshot(redfruitAccount.currentAccountKey()).releasedHistory

    fun recordPending(
        seriesId: String,
        subscribeItemId: String = seriesId,
        title: String,
        cover: String = "",
        expectedText: String = "",
        expectedPublishTimeSec: Long = 0L,
        itemType: Int = RedfruitCloudLibrary.DEFAULT_SUBSCRIBE_ITEM_TYPE,
        cloudSynced: Boolean = false,
    ) {
        val id = seriesId.trim()
        if (id.isEmpty()) return
        store.trackPending(
            TrackedReservation(
                seriesId = id,
                subscribeItemId = subscribeItemId.trim().ifEmpty { id },
                title = title.trim().ifEmpty { "剧集 $id" },
                cover = cover.trim(),
                expectedText = expectedText.trim(),
                expectedPublishTimeSec = expectedPublishTimeSec,
                trackedAtMs = System.currentTimeMillis(),
                itemType = itemType,
                cloudSynced = cloudSynced,
            ),
            currentAccountKey = redfruitAccount.currentAccountKey(),
        )
        refreshBadgeFromStore()
    }

    fun recordUntracked(seriesId: String) {
        val accountKey = redfruitAccount.currentAccountKey()
        store.untrack(seriesId, accountKey)
        refreshBadgeFromStore()
        if (store.snapshot(accountKey).tracked.isEmpty()) {
            ReservationCheckJobService.cancel(appContext)
        }
    }

    fun removeLocalReleased(seriesId: String) {
        store.removeReleased(seriesId, redfruitAccount.currentAccountKey())
    }

    /** 同步云端「待上线」分页到本地监测表，确保后台能识别后续上线变迁。 */
    fun absorbCloudComing(items: List<RedfruitReservation>) {
        val key = redfruitAccount.currentAccountKey()
        val now = System.currentTimeMillis()
        for (item in items) {
            if (item.online == true || !item.hasSubscribed) continue
            store.trackPending(
                TrackedReservation(
                    seriesId = item.seriesId,
                    subscribeItemId = item.subscribeItemId,
                    title = item.seriesTitle.ifBlank { "剧集 ${item.seriesId}" },
                    cover = item.cover,
                    expectedText = item.expectedText,
                    expectedPublishTimeSec = item.expectedPublishTimeSec,
                    trackedAtMs = item.subscribedAt.takeIf { it > 0L } ?: now,
                    itemType = item.itemType,
                    cloudSynced = true,
                ),
                currentAccountKey = key,
            )
        }
        refreshBadgeFromStore()
    }

    fun markOnlineSeen(ids: List<String>) {
        if (!redfruitAccount.hasCloudSession()) return
        val hadBadge = mutableBadge.value.onlineUnreadText.isNotBlank()
        store.markOnlineSeen(ids, redfruitAccount.currentAccountKey())
        refreshBadgeFromStore()
        if (hadBadge) redfruitAccount.verifyReservationRead()
    }

    suspend fun syncSchedule() {
        val enabled = settings.reservationNotifyEnabledNow()
        val pendingCount = store.snapshot(redfruitAccount.currentAccountKey()).tracked.size
        if (ReservationNotificationPolicy.shouldSchedulePeriodicJob(enabled, pendingCount)) {
            ReservationNotificationCenter.ensureChannel(appContext)
            ReservationCheckJobService.schedule(appContext)
        } else {
            ReservationCheckJobService.cancel(appContext)
        }
    }

    suspend fun checkNow(force: Boolean = false): CheckOutcome = mutex.withLock {
        withTimeoutOrNull(5_000L) { redfruitAccount.awaitRestored() }
        val accountKey = redfruitAccount.currentAccountKey()
        val snap = store.snapshot(accountKey)
        val now = System.currentTimeMillis()
        if (!force && snap.lastCheckAtMs > 0L && now - snap.lastCheckAtMs < FOREGROUND_COOLDOWN_MS) {
            refreshBadgeFromStore()
            return CheckOutcome(
                onlineUnreadText = snap.onlineUnreadText,
                skippedCooldown = true,
            )
        }

        val hasCloud = redfruitAccount.hasCloudSession()
        if (!hasCloud && snap.tracked.isEmpty()) {
            refreshBadgeFromStore()
            return CheckOutcome()
        }

        var cloudComing: List<TrackedReservation>? = null
        var cloudOnline: List<OnlineReservationCandidate>? = null
        var unreadText: String? = null
        var firstError: String? = null

        if (hasCloud) {
            runCatching {
                redfruitAccount.libraryReservationPage(
                    tab = RedfruitReservationTab.COMING,
                    offset = 0,
                    limit = CLOUD_CHECK_LIMIT,
                )
            }.onSuccess { page ->
                if (page != null) {
                    cloudComing = page.items.map { item ->
                        TrackedReservation(
                            seriesId = item.seriesId,
                            subscribeItemId = item.subscribeItemId,
                            title = item.seriesTitle.ifBlank { "剧集 ${item.seriesId}" },
                            cover = item.cover,
                            expectedText = item.expectedText,
                            expectedPublishTimeSec = item.expectedPublishTimeSec,
                            trackedAtMs = item.subscribedAt.takeIf { it > 0L } ?: now,
                            itemType = item.itemType,
                            cloudSynced = true,
                        )
                    }
                    if (page.onlineUnreadCountText.isNotBlank()) {
                        unreadText = page.onlineUnreadCountText
                    }
                }
            }.onFailure { err ->
                firstError = err.message
                Log.w(TAG, "cloud coming check failed: ${err.message}")
            }

            runCatching {
                redfruitAccount.libraryReservationPage(
                    tab = RedfruitReservationTab.ONLINE,
                    offset = 0,
                    limit = CLOUD_CHECK_LIMIT,
                )
            }.onSuccess { page ->
                if (page != null) {
                    cloudOnline = page.items.map { item ->
                        OnlineReservationCandidate(
                            seriesId = item.seriesId,
                            subscribeItemId = item.subscribeItemId,
                            title = item.seriesTitle,
                            cover = item.cover,
                            episodeCount = item.episodeCount,
                        )
                    }
                    if (page.onlineUnreadCountText.isNotBlank()) {
                        unreadText = page.onlineUnreadCountText
                    }
                }
            }.onFailure { err ->
                if (firstError == null) firstError = err.message
                Log.w(TAG, "cloud online check failed: ${err.message}")
            }

            // Prefer the same dedicated unread summary as the official Mine page.
            // A failed request must not erase the last known badge.
            if (unreadText != null || snap.onlineUnreadText.isNotBlank() || !snap.baselineInitialized ||
                snap.tracked.isNotEmpty() || !cloudComing.isNullOrEmpty() || !cloudOnline.isNullOrEmpty()
            ) {
                redfruitAccount.reservationUnreadSummary()?.let { summary -> unreadText = summary }
            }
        }

        // 本机纯本地预约项（或云端尚未覆盖的待上线项）轻量探测详情集数
        val cloudKnownIds = buildSet {
            cloudComing?.forEach { add(it.seriesId); add(it.subscribeItemId) }
            cloudOnline?.forEach { add(it.seriesId); add(it.subscribeItemId) }
        }
        val localProbeTargets = snap.tracked
            .filter { !it.cloudSynced || (it.seriesId !in cloudKnownIds && it.subscribeItemId !in cloudKnownIds) }
            .take(MAX_LOCAL_PROBES_PER_RUN)

        val localProbes = mutableListOf<OnlineReservationCandidate>()
        if (localProbeTargets.isNotEmpty()) {
            withContext(Dispatchers.IO) {
                for (target in localProbeTargets) {
                    val detail = runCatching {
                        withTimeoutOrNull(8_000L) { repository.detail(target.seriesId) }
                    }.getOrNull() ?: continue
                    if (detail.episodes.isNotEmpty()) {
                        localProbes += OnlineReservationCandidate(
                            seriesId = target.seriesId,
                            subscribeItemId = target.subscribeItemId,
                            title = detail.series.title.ifBlank { target.title },
                            cover = detail.series.cover.ifBlank { target.cover },
                            episodeCount = detail.episodes.size,
                        )
                    }
                }
            }
        }

        val evaluated = ReservationNotificationPolicy.evaluate(
            previousTracked = snap.tracked,
            previousNotifiedIds = snap.notifiedIds,
            baselineInitialized = snap.baselineInitialized,
            cloudComing = cloudComing,
            cloudOnline = cloudOnline,
            localOnlineProbes = localProbes,
            nowMs = now,
        )

        if (redfruitAccount.currentAccountKey() != accountKey) return CheckOutcome()
        store.commitEvaluation(
            currentAccountKey = accountKey,
            result = evaluated,
            checkedAtMs = now,
            onlineUnreadText = unreadText,
            onlineIds = cloudOnline?.map { it.seriesId },
        )
        refreshBadgeFromStore()

        val notifyEnabled = settings.reservationNotifyEnabledNow()
        if (ReservationNotificationPolicy.shouldSchedulePeriodicJob(notifyEnabled, evaluated.nextTracked.size)) {
            ReservationNotificationCenter.ensureChannel(appContext)
            ReservationCheckJobService.schedule(appContext)
        } else {
            ReservationCheckJobService.cancel(appContext)
        }
        val posted = if (notifyEnabled && evaluated.alerts.isNotEmpty()) {
            ReservationNotificationCenter.postReleasedAlerts(appContext, evaluated.alerts)
        } else {
            0
        }
        return CheckOutcome(
            alerts = evaluated.alerts,
            postedCount = posted,
            onlineUnreadText = mutableBadge.value.onlineUnreadText,
            errorMessage = if (cloudOnline == null && cloudComing == null && localProbeTargets.isEmpty()) firstError else null,
        )
    }

    private companion object {
        const val TAG = "ReservationCheck"
        const val FOREGROUND_COOLDOWN_MS = 30 * 60 * 1000L
        const val CLOUD_CHECK_LIMIT = 40
        const val MAX_LOCAL_PROBES_PER_RUN = 5
    }
}
