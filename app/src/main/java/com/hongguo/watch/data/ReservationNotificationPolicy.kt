package com.hongguo.watch.data

import com.hongguo.watch.data.redfruit.RedfruitCloudLibrary
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** 本机追踪中的待上线预约条目（登录态与云端合并，游客态也可独立提醒）。 */
data class TrackedReservation(
    val seriesId: String,
    val subscribeItemId: String = seriesId,
    val title: String,
    val cover: String = "",
    val expectedText: String = "",
    val expectedPublishTimeSec: Long = 0L,
    val trackedAtMs: Long = 0L,
    val itemType: Int = RedfruitCloudLibrary.DEFAULT_SUBSCRIBE_ITEM_TYPE,
    val cloudSynced: Boolean = false,
)

/** 已判定上线的新剧记录（用于发手表通知 & 游客态「已上线」列表展示）。 */
data class ReleasedReservation(
    val seriesId: String,
    val title: String,
    val cover: String = "",
    val episodeCount: Int = 0,
    val detectedAtMs: Long = 0L,
)

/** 某次云端/本地轮询中看到的一条已上线候选。 */
data class OnlineReservationCandidate(
    val seriesId: String,
    val subscribeItemId: String = seriesId,
    val title: String,
    val cover: String = "",
    val episodeCount: Int = 0,
)

/**
 * 预约上线通知判定纯逻辑（不依赖 Android Context，方便单测）。
 *
 * 防轰炸规则：
 * 1. 首次建立某账号基线（[baselineInitialized] == false）时，把云端原本就「已上线」的旧预约全部
 *    静默记入 [nextNotifiedIds]，**不触发通知**，只把「待上线」合并进追踪表。
 * 2. 建立基线之后，云端「已上线」中出现任何未在 [notifiedIds] 里的剧（含 ID 或 subscribeItemId），
 *    或本机探测到待上线剧已有可播集数（> 0），都会生成 [alerts] 并标记已通知，绝不重复推送。
 * 3. 单次最多推送 [MAX_ALERTS_PER_CHECK] 条，防止同时上线多部剧时刷屏手腕。
 */
object ReservationNotificationPolicy {
    const val MAX_NOTIFIED_IDS = 300
    const val MAX_LOCAL_ONLINE_HISTORY = 50
    const val MAX_ALERTS_PER_CHECK = 3

    /**
     * 按需调度后台周期检测 Job：仅在「开启通知且确有待上线预约」时注册，
     * 0 预约用户彻底取消周期任务，避免待机反复唤醒手表。
     */
    fun shouldSchedulePeriodicJob(
        notifyEnabled: Boolean,
        trackedPendingCount: Int,
    ): Boolean = notifyEnabled && trackedPendingCount > 0

    data class EvaluationResult(
        val nextTracked: List<TrackedReservation>,
        val nextNotifiedIds: List<String>,
        val alerts: List<ReleasedReservation>,
        val baselineNowInitialized: Boolean,
    )

    fun evaluate(
        previousTracked: List<TrackedReservation>,
        previousNotifiedIds: List<String>,
        baselineInitialized: Boolean,
        cloudComing: List<TrackedReservation>?,
        cloudOnline: List<OnlineReservationCandidate>?,
        localOnlineProbes: List<OnlineReservationCandidate>,
        nowMs: Long,
    ): EvaluationResult {
        val notifiedSet = LinkedHashSet<String>(previousNotifiedIds)
        val trackedById = linkedMapOf<String, TrackedReservation>()
        // 先保留本机记录；若拉到了云端待上线列表，则以云端为准保留仍未云同步的纯本地项。
        for (item in previousTracked) {
            if (cloudComing != null && item.cloudSynced) continue
            trackedById[item.seriesId] = item
        }
        if (cloudComing != null) {
            for (item in cloudComing) {
                if (item.seriesId.isBlank()) continue
                trackedById[item.seriesId] = item.copy(cloudSynced = true)
            }
        }

        val alerts = mutableListOf<ReleasedReservation>()
        val isSeedingCloudBaseline = cloudOnline != null && !baselineInitialized

        if (cloudOnline != null) {
            for (candidate in cloudOnline) {
                val keys = candidateKeys(candidate.seriesId, candidate.subscribeItemId)
                val trackedMatch = findTrackedMatch(trackedById, keys)
                if (trackedMatch != null) {
                    trackedById.remove(trackedMatch.seriesId)
                }
                val alreadyNotified = keys.any { it in notifiedSet }
                if (!alreadyNotified) {
                    notifiedSet.addAll(keys)
                    // 首次建立云端基线时，旧已上线剧静默入库；但若本机早先明确追踪过该待上线剧，仍需通知。
                    val shouldAlert = !isSeedingCloudBaseline || trackedMatch != null
                    if (shouldAlert && alerts.size < MAX_ALERTS_PER_CHECK) {
                        val title = candidate.title.ifBlank { trackedMatch?.title.orEmpty() }
                        if (title.isNotBlank()) {
                            alerts += ReleasedReservation(
                                seriesId = candidate.seriesId,
                                title = title,
                                cover = candidate.cover.ifBlank { trackedMatch?.cover.orEmpty() },
                                episodeCount = candidate.episodeCount.coerceAtLeast(0),
                                detectedAtMs = nowMs,
                            )
                        }
                    }
                }
            }
        }

        // 本机详情探测确认上线的剧（游客态预约或详情页待上线剧）
        for (probe in localOnlineProbes) {
            if (probe.episodeCount <= 0) continue
            val keys = candidateKeys(probe.seriesId, probe.subscribeItemId)
            val trackedMatch = findTrackedMatch(trackedById, keys)
            if (trackedMatch != null) {
                trackedById.remove(trackedMatch.seriesId)
            }
            val alreadyNotified = keys.any { it in notifiedSet }
            if (!alreadyNotified) {
                notifiedSet.addAll(keys)
                if (alerts.size < MAX_ALERTS_PER_CHECK) {
                    val title = probe.title.ifBlank { trackedMatch?.title.orEmpty() }
                    if (title.isNotBlank()) {
                        alerts += ReleasedReservation(
                            seriesId = probe.seriesId,
                            title = title,
                            cover = probe.cover.ifBlank { trackedMatch?.cover.orEmpty() },
                            episodeCount = probe.episodeCount,
                            detectedAtMs = nowMs,
                        )
                    }
                }
            }
        }

        val trimmedNotified = if (notifiedSet.size > MAX_NOTIFIED_IDS) {
            notifiedSet.toList().takeLast(MAX_NOTIFIED_IDS)
        } else {
            notifiedSet.toList()
        }

        return EvaluationResult(
            nextTracked = trackedById.values.sortedByDescending { it.trackedAtMs },
            nextNotifiedIds = trimmedNotified,
            alerts = alerts,
            baselineNowInitialized = baselineInitialized || cloudOnline != null,
        )
    }

    private fun candidateKeys(seriesId: String, subscribeItemId: String): List<String> =
        listOf(seriesId.trim(), subscribeItemId.trim()).filter { it.isNotBlank() }.distinct()

    private fun findTrackedMatch(
        trackedById: Map<String, TrackedReservation>,
        keys: List<String>,
    ): TrackedReservation? {
        for (key in keys) {
            trackedById[key]?.let { return it }
        }
        return trackedById.values.firstOrNull { item ->
            item.subscribeItemId in keys || item.seriesId in keys
        }
    }

    /** 将官方预计上线时间戳（秒）格式化为手表紧凑可读文本（如「12月25日上线」）。 */
    fun formatExpectedPublishTime(epochSeconds: Long): String {
        if (epochSeconds <= 0L) return ""
        val millis = if (epochSeconds < 10_000_000_000L) epochSeconds * 1_000L else epochSeconds
        val formatter = SimpleDateFormat("M月d日", Locale.CHINA)
        return "预计 ${formatter.format(Date(millis))} 上线"
    }

    /** 构造列表卡片副标题（优先预计时间 / 热度 / 集数，不造假）。 */
    fun buildCardMeta(
        online: Boolean?,
        episodeCount: Int,
        expectedText: String,
        expectedPublishTimeSec: Long,
        hotText: String,
        subInfo: String,
    ): String {
        val parts = LinkedHashSet<String>()
        if (online == true) {
            if (episodeCount > 0) parts += "已上线 · 全${episodeCount}集" else parts += "已上线"
            if (hotText.isNotBlank()) parts += hotText
            else if (subInfo.isNotBlank()) parts += subInfo
        } else {
            val timeText = expectedText.trim().ifBlank { formatExpectedPublishTime(expectedPublishTimeSec) }
            if (timeText.isNotBlank()) parts += timeText
            if (hotText.isNotBlank() && hotText != timeText) parts += hotText
            else if (subInfo.isNotBlank() && subInfo != timeText) parts += subInfo
            if (parts.isEmpty()) parts += "待上线"
        }
        return parts.take(2).joinToString(" · ")
    }
}
