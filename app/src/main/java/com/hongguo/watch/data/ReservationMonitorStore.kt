package com.hongguo.watch.data

import android.content.Context
import com.hongguo.watch.data.redfruit.RedfruitCloudLibrary
import org.json.JSONArray
import org.json.JSONObject

/**
 * 手表端预约上线监测本地状态仓（SharedPreferences JSON）。
 * 账号切换时按 `accountKey` 自动隔离基线，防止误报他人历史已上线预约。
 */
internal class ReservationMonitorStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val lock = Any()

    data class Snapshot(
        val accountKey: String,
        val baselineInitialized: Boolean,
        val tracked: List<TrackedReservation>,
        val notifiedIds: List<String>,
        val releasedHistory: List<ReleasedReservation>,
        val lastCheckAtMs: Long,
        val onlineUnreadText: String,
    )

    fun snapshot(currentAccountKey: String): Snapshot = synchronized(lock) {
        val storedKey = prefs.getString(KEY_ACCOUNT, "").orEmpty()
        val sameAccount = storedKey == currentAccountKey
        val baselineInitialized = sameAccount && prefs.getBoolean(KEY_BASELINE_INIT, false)
        val tracked = parseTracked(prefs.getString(KEY_TRACKED, null))
            .filter { sameAccount || !it.cloudSynced }
        val notifiedIds = if (sameAccount) parseStringList(prefs.getString(KEY_NOTIFIED_IDS, null)) else emptyList()
        val released = if (sameAccount) parseReleased(prefs.getString(KEY_RELEASED_HISTORY, null)) else emptyList()
        val lastCheck = if (sameAccount) prefs.getLong(KEY_LAST_CHECK_MS, 0L) else 0L
        val unread = if (sameAccount) prefs.getString(KEY_ONLINE_UNREAD_TEXT, "").orEmpty() else ""
        Snapshot(
            accountKey = currentAccountKey,
            baselineInitialized = baselineInitialized,
            tracked = tracked,
            notifiedIds = notifiedIds,
            releasedHistory = released,
            lastCheckAtMs = lastCheck,
            onlineUnreadText = ReservationBadgePolicy.visible(unread),
        )
    }

    fun isTracked(seriesId: String, currentAccountKey: String): Boolean = synchronized(lock) {
        val id = seriesId.trim()
        if (id.isEmpty()) return false
        snapshot(currentAccountKey).tracked.any { it.seriesId == id || it.subscribeItemId == id }
    }

    fun trackPending(item: TrackedReservation, currentAccountKey: String) = synchronized(lock) {
        val current = snapshot(currentAccountKey)
        val next = current.tracked.filterNot {
            it.seriesId == item.seriesId || it.subscribeItemId == item.subscribeItemId
        } + item
        // 若用户重新预约该剧，允许后续上线再通知
        val nextNotified = current.notifiedIds.filterNot {
            it == item.seriesId || it == item.subscribeItemId
        }
        saveLocked(
            accountKey = currentAccountKey,
            baselineInitialized = current.baselineInitialized,
            tracked = next,
            notifiedIds = nextNotified,
            releasedHistory = current.releasedHistory,
            lastCheckAtMs = current.lastCheckAtMs,
            onlineUnreadText = current.onlineUnreadText,
        )
    }

    fun untrack(seriesId: String, currentAccountKey: String) = synchronized(lock) {
        val id = seriesId.trim()
        if (id.isEmpty()) return
        val current = snapshot(currentAccountKey)
        val next = current.tracked.filterNot { it.seriesId == id || it.subscribeItemId == id }
        saveLocked(
            accountKey = currentAccountKey,
            baselineInitialized = current.baselineInitialized,
            tracked = next,
            notifiedIds = current.notifiedIds,
            releasedHistory = current.releasedHistory,
            lastCheckAtMs = current.lastCheckAtMs,
            onlineUnreadText = current.onlineUnreadText,
        )
    }

    fun removeReleased(seriesId: String, currentAccountKey: String) = synchronized(lock) {
        val id = seriesId.trim()
        if (id.isEmpty()) return
        val current = snapshot(currentAccountKey)
        val nextReleased = current.releasedHistory.filterNot { it.seriesId == id }
        saveLocked(
            accountKey = currentAccountKey,
            baselineInitialized = current.baselineInitialized,
            tracked = current.tracked,
            notifiedIds = current.notifiedIds,
            releasedHistory = nextReleased,
            lastCheckAtMs = current.lastCheckAtMs,
            onlineUnreadText = current.onlineUnreadText,
        )
    }

    fun markOnlineSeen(ids: List<String>, currentAccountKey: String) = synchronized(lock) {
        val current = snapshot(currentAccountKey)
        saveLocked(
            accountKey = currentAccountKey,
            baselineInitialized = current.baselineInitialized,
            tracked = current.tracked,
            notifiedIds = current.notifiedIds,
            releasedHistory = current.releasedHistory,
            lastCheckAtMs = current.lastCheckAtMs,
            onlineUnreadText = "",
            seenOnlineIds = ids.distinct().take(100),
        )
    }

    fun commitEvaluation(
        currentAccountKey: String,
        result: ReservationNotificationPolicy.EvaluationResult,
        checkedAtMs: Long,
        onlineUnreadText: String? = null,
        onlineIds: List<String>? = null,
    ) = synchronized(lock) {
        val current = snapshot(currentAccountKey)
        val same = prefs.getString(KEY_ACCOUNT, "") == currentAccountKey
        val seen = if (same) prefs.getString(KEY_SEEN_ONLINE, null)?.let(::parseStringList) else null
        val badge = ReservationBadgePolicy.resolve(
            current.onlineUnreadText, onlineUnreadText, seen, onlineIds,
            stale = same && checkedAtMs <= prefs.getLong(KEY_SEEN_AT, 0L),
        )
        val mergedReleased = (result.alerts + current.releasedHistory)
            .distinctBy { it.seriesId }
            .take(ReservationNotificationPolicy.MAX_LOCAL_ONLINE_HISTORY)
        saveLocked(
            accountKey = currentAccountKey,
            baselineInitialized = result.baselineNowInitialized,
            tracked = result.nextTracked,
            notifiedIds = result.nextNotifiedIds,
            releasedHistory = mergedReleased,
            lastCheckAtMs = checkedAtMs,
            onlineUnreadText = badge,
        )
    }

    private fun saveLocked(
        accountKey: String,
        baselineInitialized: Boolean,
        tracked: List<TrackedReservation>,
        notifiedIds: List<String>,
        releasedHistory: List<ReleasedReservation>,
        lastCheckAtMs: Long,
        onlineUnreadText: String,
        seenOnlineIds: List<String>? = null,
    ) {
        val edit = prefs.edit()
        if (seenOnlineIds != null) {
            edit.putString(KEY_SEEN_ONLINE, encodeStringList(seenOnlineIds))
                .putLong(KEY_SEEN_AT, System.currentTimeMillis())
        } else if (prefs.getString(KEY_ACCOUNT, "") != accountKey) {
            edit.remove(KEY_SEEN_ONLINE).remove(KEY_SEEN_AT)
        }
        edit
            .putString(KEY_ACCOUNT, accountKey)
            .putBoolean(KEY_BASELINE_INIT, baselineInitialized)
            .putString(KEY_TRACKED, encodeTracked(tracked))
            .putString(KEY_NOTIFIED_IDS, encodeStringList(notifiedIds))
            .putString(KEY_RELEASED_HISTORY, encodeReleased(releasedHistory))
            .putLong(KEY_LAST_CHECK_MS, lastCheckAtMs)
            .putString(KEY_ONLINE_UNREAD_TEXT, onlineUnreadText)
            .apply()
    }

    private fun encodeTracked(list: List<TrackedReservation>): String {
        val array = JSONArray()
        for (item in list.take(200)) {
            array.put(
                JSONObject()
                    .put("seriesId", item.seriesId)
                    .put("subscribeItemId", item.subscribeItemId)
                    .put("title", item.title)
                    .put("cover", item.cover)
                    .put("expectedText", item.expectedText)
                    .put("expectedPublishTimeSec", item.expectedPublishTimeSec)
                    .put("trackedAtMs", item.trackedAtMs)
                    .put("itemType", item.itemType)
                    .put("cloudSynced", item.cloudSynced),
            )
        }
        return array.toString()
    }

    private fun parseTracked(raw: String?): List<TrackedReservation> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching {
            val array = JSONArray(raw)
            buildList(array.length()) {
                for (i in 0 until array.length()) {
                    val obj = array.optJSONObject(i) ?: continue
                    val id = obj.optString("seriesId").trim()
                    if (id.isEmpty()) continue
                    add(
                        TrackedReservation(
                            seriesId = id,
                            subscribeItemId = obj.optString("subscribeItemId").trim().ifEmpty { id },
                            title = obj.optString("title").trim(),
                            cover = obj.optString("cover").trim(),
                            expectedText = obj.optString("expectedText").trim(),
                            expectedPublishTimeSec = obj.optLong("expectedPublishTimeSec", 0L),
                            trackedAtMs = obj.optLong("trackedAtMs", 0L),
                            itemType = obj.optInt("itemType", RedfruitCloudLibrary.DEFAULT_SUBSCRIBE_ITEM_TYPE),
                            cloudSynced = obj.optBoolean("cloudSynced", false),
                        ),
                    )
                }
            }
        }.getOrDefault(emptyList())
    }

    private fun encodeReleased(list: List<ReleasedReservation>): String {
        val array = JSONArray()
        for (item in list.take(ReservationNotificationPolicy.MAX_LOCAL_ONLINE_HISTORY)) {
            array.put(
                JSONObject()
                    .put("seriesId", item.seriesId)
                    .put("title", item.title)
                    .put("cover", item.cover)
                    .put("episodeCount", item.episodeCount)
                    .put("detectedAtMs", item.detectedAtMs),
            )
        }
        return array.toString()
    }

    private fun parseReleased(raw: String?): List<ReleasedReservation> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching {
            val array = JSONArray(raw)
            buildList(array.length()) {
                for (i in 0 until array.length()) {
                    val obj = array.optJSONObject(i) ?: continue
                    val id = obj.optString("seriesId").trim()
                    if (id.isEmpty()) continue
                    add(
                        ReleasedReservation(
                            seriesId = id,
                            title = obj.optString("title").trim(),
                            cover = obj.optString("cover").trim(),
                            episodeCount = obj.optInt("episodeCount", 0),
                            detectedAtMs = obj.optLong("detectedAtMs", 0L),
                        ),
                    )
                }
            }
        }.getOrDefault(emptyList())
    }

    private fun encodeStringList(list: List<String>): String {
        val array = JSONArray()
        list.forEach(array::put)
        return array.toString()
    }

    private fun parseStringList(raw: String?): List<String> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching {
            val array = JSONArray(raw)
            buildList(array.length()) {
                for (i in 0 until array.length()) {
                    val s = array.optString(i).trim()
                    if (s.isNotEmpty()) add(s)
                }
            }
        }.getOrDefault(emptyList())
    }

    private companion object {
        const val PREFS_NAME = "reservation_monitor"
        const val KEY_ACCOUNT = "account_key"
        const val KEY_BASELINE_INIT = "baseline_init"
        const val KEY_TRACKED = "tracked_json"
        const val KEY_NOTIFIED_IDS = "notified_ids_json"
        const val KEY_RELEASED_HISTORY = "released_history_json"
        const val KEY_LAST_CHECK_MS = "last_check_ms"
        const val KEY_SEEN_ONLINE = "seen_online_ids"
        const val KEY_SEEN_AT = "seen_online_at"
        const val KEY_ONLINE_UNREAD_TEXT = "online_unread_text"
    }
}
