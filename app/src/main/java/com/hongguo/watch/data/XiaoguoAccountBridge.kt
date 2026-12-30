// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.data

import com.hongguo.watch.data.db.FavoriteEntity
import com.hongguo.watch.data.db.WatchHistoryEntity
import com.hongguo.watch.data.model.SeriesSource
import com.hongguo.watch.data.redfruit.RedfruitAccountManager
import com.hongguo.watch.data.redfruit.RedfruitCloudException
import com.hongguo.watch.data.redfruit.RedfruitCloudLibrary
import com.hongguo.watch.data.redfruit.RedfruitReservation
import com.hongguo.watch.data.redfruit.RedfruitReservationPage
import com.hongguo.watch.data.redfruit.RedfruitReservationTab
import com.hongguo.watch.data.redfruit.SyncIssue
import com.hongguo.watch.player.PlayerDiagLog
import com.hongguo.watch.upstream.XiaoguoToolAction
import com.hongguo.watch.upstream.XiaoguoToolKind
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay

internal sealed interface ReservationSyncOutcome {
    data class ConfirmedCloud(
        val seriesId: String,
        val subscribeItemId: String,
        val itemType: Int,
        val subscribed: Boolean,
        val alreadyInState: Boolean = false,
    ) : ReservationSyncOutcome

    data class LocalOnly(
        val seriesId: String,
        val subscribed: Boolean,
    ) : ReservationSyncOutcome

    data class Unverified(val reason: String) : ReservationSyncOutcome

    data class Failed(val reason: String, val authRequired: Boolean = false) : ReservationSyncOutcome
}

internal sealed interface FavoriteSyncOutcome {
    data class Done(val added: Boolean, val cloudAutoSync: Boolean) : FavoriteSyncOutcome
    data class Failed(val reason: String) : FavoriteSyncOutcome
}

internal data class CancelReservationHint(
    val targetTitle: String,
    val promisesButton: Boolean,
)

internal data class PendingReservationCandidate(
    val seriesId: String,
    val subscribeItemId: String,
    val title: String,
    val cover: String,
    val expectedText: String,
    val itemType: Int,
)

internal sealed interface XiaoguoAccountQueryIntent {
    data class Reservations(val focusOnline: Boolean) : XiaoguoAccountQueryIntent
    data object RecentHistory : XiaoguoAccountQueryIntent
    data object Favorites : XiaoguoAccountQueryIntent
    data class Preferences(val rawMessage: String) : XiaoguoAccountQueryIntent
}

internal data class AccountReservationsSnapshot(
    val online: List<RedfruitReservation>,
    val coming: List<RedfruitReservation>,
    val moreOnline: Boolean,
)

internal data class AccountHistorySnapshot(
    val records: List<WatchHistoryEntity>,
    val fromCloud: Boolean,
)

internal suspend fun loadAccountHistory(
    cloud: suspend () -> List<WatchHistoryEntity>,
    local: suspend () -> List<WatchHistoryEntity>,
): AccountHistorySnapshot {
    val remote = try {
        cloud()
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (error: Exception) {
        val cached = local()
        if (cached.isEmpty()) throw error
        return AccountHistorySnapshot(cached, fromCloud = false)
    }
    return if (remote.isNotEmpty()) AccountHistorySnapshot(remote, fromCloud = true)
    else AccountHistorySnapshot(local(), fromCloud = false)
}

private class PartialReservations : java.io.IOException("预约列表未读取完整，请到「新剧预约」刷新核对")

private fun RedfruitReservation.matchesReservation(series: String, item: String?): Boolean =
    seriesId == series || subscribeItemId == series || (!item.isNullOrBlank() && subscribeItemId == item)

/** Finding a target is conclusive immediately. Its absence requires a complete, consistent list. */
internal suspend fun loadPendingReservations(
    seriesId: String? = null,
    subscribeItemId: String? = null,
    fetch: suspend (offset: Int, session: String) -> RedfruitReservationPage?,
): List<RedfruitReservation> {
    val rows = linkedMapOf<String, RedfruitReservation>()
    var offset = 0
    var session = ""
    var expected = 0
    val pageLimit = RedfruitCloudLibrary.MAX_RESERVATION_ROWS / RedfruitCloudLibrary.RESERVATIONS_PAGE_SIZE
    repeat(pageLimit) {
        val page = fetch(offset, session) ?: throw PartialReservations()
        expected = maxOf(expected, page.offlineTotalCount)
        val previousSize = rows.size
        for (row in page.items) {
            // A recommendation or a released title can be mixed into a pending page.
            // Neither is evidence that the user currently has a pending subscription.
            if (!row.hasSubscribed || row.online == true) continue
            if (seriesId != null && row.matchesReservation(seriesId, subscribeItemId)) return listOf(row)
            rows[row.seriesId] = row
        }
        if (!page.reliableForLookup || rows.size > RedfruitCloudLibrary.MAX_RESERVATION_ROWS) {
            throw PartialReservations()
        }
        if (!page.hasMore) {
            if (rows.size < expected) throw PartialReservations()
            return rows.values.toList()
        }
        if (page.nextOffset <= offset || rows.size == previousSize) throw PartialReservations()
        offset = page.nextOffset
        session = page.sessionId.ifBlank { session }
    }
    throw PartialReservations()
}

internal data class PreferenceEditPlan(
    val target: ViewingInterests,
    val addedLabels: List<String>,
    val removedLabels: List<String>,
    val audienceChangedTo: Audience?,
    val unmappedHints: List<String>,
) {
    val hasChanges: Boolean get() = addedLabels.isNotEmpty() || removedLabels.isNotEmpty() || audienceChangedTo != null
}

/**
 * Pure policies for bridging Xiaoguo AI tool actions to the user's real Redfruit account and
 * preventing misleading "预约成功" claims when an anonymous visitor-fallback session cannot sync.
 */
internal object XiaoguoActionPolicy {
    const val ITEM_TYPE_SHORT_PLAY = 1
    const val ITEM_TYPE_MOTION_COMIC = 14
    const val ITEM_TYPE_DEFAULT = RedfruitCloudLibrary.DEFAULT_SUBSCRIBE_ITEM_TYPE

    private val CLOUD_SUCCESS_CLAIM = Regex(
        """(已(经)?(帮|为)你.{0,6}(预约|订阅|取消预约|开启.{0,4}提醒|设置.{0,4}提醒)|预约成功|已为你?完成预约|订阅成功)""",
    )
    private val NEGATION_CONTEXT = Regex(
        """(无法|没办法|不能|未能|暂不支持|需要先登录|请先登录|没有找到|暂未找到|无需|不需要|手动)""",
    )
    private val CANCEL_QUESTION_INTENT = Regex("""(取消.{0,4}预约|不想预约|退订预约)""")
    private val CANCEL_BUTTON_PROMISE = Regex("""点击下方按钮.{0,12}取消.{0,40}预约""")
    private val BOOK_TITLE_BRACKETS = Regex("""《([^》]{1,60})》""")
    private val CANCEL_TRAILING_TITLE = Regex("""(?:取消预约|不想预约)[\s:：]*([^\n，。！？,.!?]{2,40})""")
    private val SPECIFIC_RESERVE_ACTION = Regex("""((帮我|替我|给我|我要|想|麻烦|请).{0,4}(取消)?预约|取消.{0,4}预约|预约一下)""")
    private val RESERVATION_QUERY = Regex(
        """((我|我的).{0,4}预约.*(上线|更新|开播|能看|剧|哪些|什么|查|看|列表)|预约的剧.*(上线|更新|开播|能看|哪些|什么|有没有)|哪些预约.{0,4}(上线|开播|了)|(查|看看|列出|显示).{0,6}(我的)?预约|我的预约$)""",
    )
    private val RESERVATION_ONLINE_FOCUS = Regex("""(上线|开播|更新|能看|播了)""")
    private val RECENT_HISTORY_QUERY = Regex(
        """(找回.{0,6}(我|最近).{0,6}(看|刷)|查(查|看|找)?.{0,6}(我)?最近.{0,4}(在看|看过|看的)|我最近.{0,4}(在看|看过|看的|追)|最近.{0,4}(在看|看过)的.{0,6}(短剧|漫剧|剧)|(我的)?观看(历史|记录)|上次看到哪)""",
    )
    private val SPECIFIC_FAVORITE_ACTION = Regex("""((帮我|替我|给我|我要|想|麻烦|请).{0,4}(取消)?收藏|取消.{0,4}收藏|收藏一下)""")
    private val FAVORITES_QUERY = Regex(
        """((我|我的).{0,4}收藏(了|的|有|列表|$)|(查|看看|列出|显示).{0,6}(我的)?收藏|收藏了(哪些|什么))""",
    )
    private val PREFERENCE_QUERY = Regex(
        """((调整|修改|更改|设置|更新|查看|看看|改一下).{0,6}(我的)?(看剧|观影|推荐)?(偏好|喜好|口味)|(我的)?看剧偏好|(帮我)?记住.{0,6}(看剧)?(喜好|偏好|口味)|^(以后)?(多推|少推|不推|别推|屏蔽).{1,40})""",
    )
    private val NEGATIVE_PREF_CLAUSE = Regex("""(少推|不推|别推|不想看|不看|去掉|取消|删掉|删除|屏蔽)""")
    private val POSITIVE_PREF_CLAUSE = Regex("""(多推|喜欢|偏爱|爱看|想看|加上|添加|增加|偏好)""")
    private val RECOMMEND_REQUEST = Regex("""(推荐|找一部|找几部|有没有好看|有什么好看|新热剧)""")

    private val PREFERENCE_ALIASES: Map<String, List<String>> = mapOf(
        "古代" to listOf("古装", "古代"),
        "古言" to listOf("古言", "古代言情", "古装言情"),
        "现言" to listOf("现言", "现代言情"),
        "甜蜜" to listOf("甜蜜", "甜宠", "甜甜"),
        "仙侠" to listOf("仙侠", "修仙", "修真"),
        "玄幻" to listOf("玄幻", "玄幻仙侠"),
        "喜剧" to listOf("喜剧", "搞笑", "轻松喜剧"),
        "恐怖" to listOf("恐怖", "惊悚", "灵异"),
        "悬疑" to listOf("悬疑", "破案", "探案"),
        "科幻" to listOf("科幻", "星际"),
        "民国" to listOf("民国", "民国剧"),
        "民国爱情" to listOf("民国爱情", "民国言情"),
        "都市" to listOf("都市", "现代都市"),
        "武侠" to listOf("武侠", "江湖武侠"),
        "求生" to listOf("求生", "末世", "末日"),
        "大男主" to listOf("大男主", "男主"),
        "大女主" to listOf("大女主", "女主"),
    )

    /**
     * Detects personal Redfruit account queries (reservations, watch history, favorites, viewing
     * preferences) that a Web-QR anonymous visitor session cannot answer accurately, so the watch
     * can answer them directly from the user's real Redfruit cloud account.
     *
     * Native `aid=8662` mobile sessions NEVER call this interceptor and go straight to official AI.
     */
    fun detectAccountQueryIntent(
        question: String,
        awaitingPreferenceReply: Boolean = false,
    ): XiaoguoAccountQueryIntent? {
        val q = question.trim()
        if (q.isEmpty()) return null
        val hasBookTitle = BOOK_TITLE_BRACKETS.containsMatchIn(q)
        if (!hasBookTitle && !SPECIFIC_RESERVE_ACTION.containsMatchIn(q) && RESERVATION_QUERY.containsMatchIn(q)) {
            return XiaoguoAccountQueryIntent.Reservations(focusOnline = RESERVATION_ONLINE_FOCUS.containsMatchIn(q))
        }
        if (!hasBookTitle && RECENT_HISTORY_QUERY.containsMatchIn(q)) {
            return XiaoguoAccountQueryIntent.RecentHistory
        }
        if (!hasBookTitle && !SPECIFIC_FAVORITE_ACTION.containsMatchIn(q) && FAVORITES_QUERY.containsMatchIn(q)) {
            return XiaoguoAccountQueryIntent.Favorites
        }
        if (PREFERENCE_QUERY.containsMatchIn(q)) {
            return XiaoguoAccountQueryIntent.Preferences(q)
        }
        if (awaitingPreferenceReply && !RECOMMEND_REQUEST.containsMatchIn(q) && !hasBookTitle) {
            val probe = planPreferenceEdit(q, ViewingInterestPage(ViewingInterests()))
            if (probe.hasChanges || probe.unmappedHints.isNotEmpty() ||
                POSITIVE_PREF_CLAUSE.containsMatchIn(q) || NEGATIVE_PREF_CLAUSE.containsMatchIn(q)
            ) {
                return XiaoguoAccountQueryIntent.Preferences(q)
            }
        }
        return null
    }

    fun formatWatchProgress(episodeNumber: Int, episodeCount: Int): String = when {
        episodeCount > 0 && episodeNumber >= episodeCount ->
            "看到第 $episodeNumber 集，全剧共 $episodeCount 集，已看完"
        episodeCount > 0 && episodeNumber > 0 ->
            "看到第 $episodeNumber 集，全剧共 $episodeCount 集，还剩 ${episodeCount - episodeNumber} 集未看完"
        episodeNumber > 0 ->
            "看到第 $episodeNumber 集"
        else ->
            "最近观看过"
    }

    fun planPreferenceEdit(message: String, page: ViewingInterestPage): PreferenceEditPlan {
        val current = page.value
        val candidateGroups = LinkedHashMap<String, InterestGroup>()
        if (page.options.isNotEmpty()) {
            page.options.forEach { (group, labels) ->
                labels.forEach { candidateGroups[it] = group }
            }
        } else {
            InterestGroup.entries.forEach { group ->
                group.filters.forEach { candidateGroups[it] = group }
            }
        }

        val audience = when {
            Regex("""(我都爱看|男女都看|不限频道|都爱看)""").containsMatchIn(message) -> Audience.ALL
            Regex("""(男生向|男频|男生频道|偏男生|看男频)""").containsMatchIn(message) -> Audience.BOYS
            Regex("""(女生向|女频|女生频道|偏女生|看女频)""").containsMatchIn(message) -> Audience.GIRLS
            else -> null
        }

        val clauses = message.split(Regex("""[，,。！？!?;；\n]+"""))
            .map { it.trim() }
            .filter { it.isNotEmpty() }

        val toAdd = linkedMapOf<String, InterestGroup>()
        val toRemove = linkedSetOf<String>()

        fun findMentionedLabels(clause: String): List<Pair<String, InterestGroup>> {
            val hits = mutableListOf<Pair<String, InterestGroup>>()
            for ((label, group) in candidateGroups) {
                val aliases = PREFERENCE_ALIASES[label].orEmpty()
                val matched = clause.contains(label) || aliases.any { it.length >= 2 && clause.contains(it) }
                if (matched) hits += label to group
            }
            return hits
        }

        for (clause in clauses) {
            val negIdx = NEGATIVE_PREF_CLAUSE.find(clause)?.range?.first
            val posIdx = POSITIVE_PREF_CLAUSE.find(clause)?.range?.first
            if (negIdx != null && posIdx != null && negIdx > posIdx) {
                val posPart = clause.substring(0, negIdx)
                val negPart = clause.substring(negIdx)
                findMentionedLabels(posPart).forEach { (l, g) -> toAdd[l] = g; toRemove.remove(l) }
                findMentionedLabels(negPart).forEach { (l, _) -> toRemove += l; toAdd.remove(l) }
            } else if (negIdx != null && (posIdx == null || negIdx < posIdx)) {
                findMentionedLabels(clause).forEach { (l, _) -> toRemove += l; toAdd.remove(l) }
            } else {
                findMentionedLabels(clause).forEach { (l, g) -> toAdd[l] = g; toRemove.remove(l) }
            }
        }

        val nextLabels = LinkedHashMap(current.labels)
        val actuallyRemoved = mutableListOf<String>()
        for (r in toRemove) {
            if (nextLabels.remove(r) != null) actuallyRemoved += r
        }
        val actuallyAdded = mutableListOf<String>()
        for ((l, g) in toAdd) {
            if (l !in nextLabels && nextLabels.size < ViewingInterests.MAX_LABELS && ViewingInterests.validLabel(l)) {
                nextLabels[l] = g
                actuallyAdded += l
            }
        }
        val nextAudience = audience ?: current.audience
        val audienceChangedTo = audience?.takeIf { it != current.audience }
        val target = current.copy(
            audience = nextAudience,
            labels = nextLabels,
            avoided = current.avoided - actuallyAdded.toSet(),
        )
        val unmappedHints = listOf("漫剧", "真人剧", "AI仿真人剧", "动漫")
            .filter { message.contains(it) && it !in candidateGroups }
        return PreferenceEditPlan(
            target = target,
            addedLabels = actuallyAdded,
            removedLabels = actuallyRemoved,
            audienceChangedTo = audienceChangedTo,
            unmappedHints = unmappedHints,
        )
    }

    fun normalizeTitleForMatch(raw: String): String =
        raw.replace(Regex("""[《》「」『』“”"'·\s]"""), "").lowercase()

    fun matchPendingTitle(targetTitle: String, candidateTitle: String): Int {
        val target = normalizeTitleForMatch(targetTitle)
        val candidate = normalizeTitleForMatch(candidateTitle)
        if (target.isEmpty() || candidate.isEmpty()) return 0
        if (target == candidate) return 2
        if (target.length >= 2 && (candidate.contains(target) || target.contains(candidate))) return 1
        return 0
    }

    /**
     * Detects when a turn asks to cancel a drama reservation (or Xiaoguo explicitly tells the user
     * to tap a cancel button below) without returning a structured cancel card.
     */
    fun detectCancelReservationIntent(question: String, answerText: String): CancelReservationHint? {
        val promisesButton = CANCEL_BUTTON_PROMISE.containsMatchIn(answerText)
        val asksCancel = CANCEL_QUESTION_INTENT.containsMatchIn(question)
        if (!promisesButton && !asksCancel) return null
        val fromQuestion = BOOK_TITLE_BRACKETS.find(question)?.groupValues?.getOrNull(1)?.trim().orEmpty()
        val fromAnswer = BOOK_TITLE_BRACKETS.find(answerText)?.groupValues?.getOrNull(1)?.trim().orEmpty()
        val fromTail = CANCEL_TRAILING_TITLE.find(question)?.groupValues?.getOrNull(1)?.trim()
            ?.removeSuffix("的预约")
            ?.removeSuffix("预约")
            ?.trimEnd('吧', '哦', '啊', '呀', '吗', '呢', '了')
            ?.trim()
            .orEmpty()
        val target = listOf(fromQuestion, fromAnswer, fromTail).firstOrNull { it.isNotBlank() }.orEmpty()
        return CancelReservationHint(targetTitle = target, promisesButton = promisesButton)
    }

    fun candidateItemTypes(preferred: Int = 0, trackedItemType: Int = 0): List<Int> = buildList {
        fun addValid(type: Int) {
            if (type > 0 && type !in this) add(type)
        }
        addValid(trackedItemType)
        addValid(preferred)
        addValid(ITEM_TYPE_SHORT_PLAY)
        addValid(ITEM_TYPE_MOTION_COMIC)
        addValid(ITEM_TYPE_DEFAULT)
    }

    /**
     * Detects when Xiaoguo's text claims a reservation/subscription succeeded while running in
     * Web-QR visitor-fallback mode WITHOUT emitting a structured tool action we could bridge.
     */
    fun hasUnbridgedCloudClaim(answerText: String, actions: List<XiaoguoToolAction>): Boolean {
        if (answerText.isBlank()) return false
        val hasBridgedAction = actions.any {
            it.autoExecuted && it.serverSucceeded && it.seriesId.isNotBlank() &&
                it.kind in setOf(XiaoguoToolKind.RESERVE_SERIES, XiaoguoToolKind.UNRESERVE_SERIES)
        }
        if (hasBridgedAction) return false
        return CLOUD_SUCCESS_CLAIM.containsMatchIn(answerText) &&
            !NEGATION_CONTEXT.containsMatchIn(answerText)
    }

    /**
     * Executes a single-shot reservation write against the user's real Redfruit account and
     * verifies the outcome by reading back `MySubscribedClient(13)` (`COMING`).
     *
     * Because Xiaoguo's `tool_exec_state` labels both live-action short plays (`item_type=1`) and
     * motion comics (`item_type=14`) as `"playlet"`, if the primary `item_type` is rejected by a
     * non-auth business error or fails to appear in `COMING` on readback, we try the alternate
     * official `item_type` once before reporting unverified.
     */
    suspend fun executeVerifiedCloudReservation(
        seriesId: String,
        subscribe: Boolean,
        candidateTypes: List<Int>,
        trackedSubscribeItemId: String = seriesId,
        write: suspend (subscribeItemId: String, itemType: Int) -> Unit,
        readComing: suspend () -> List<RedfruitReservation>,
        waitMs: suspend (Long) -> Unit = { delay(it) },
    ): ReservationSyncOutcome {
        val targetId = seriesId.trim()
        if (targetId.isEmpty()) return ReservationSyncOutcome.Failed("剧集编号无效")
        val types = candidateTypes.ifEmpty { listOf(ITEM_TYPE_SHORT_PLAY, ITEM_TYPE_MOTION_COMIC) }

        fun findMatch(rows: List<RedfruitReservation>): RedfruitReservation? =
            rows.firstOrNull { it.matchesReservation(targetId, trackedSubscribeItemId) }

        if (!subscribe) {
            val before = try {
                readComing()
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (partial: PartialReservations) {
                return ReservationSyncOutcome.Unverified(partial.message.orEmpty())
            } catch (error: Exception) {
                return failFromError(error, "无法核对红果云端预约列表")
            }
            val existing = findMatch(before)
                ?: return ReservationSyncOutcome.ConfirmedCloud(
                    seriesId = targetId,
                    subscribeItemId = trackedSubscribeItemId.ifBlank { targetId },
                    itemType = types.first(),
                    subscribed = false,
                    alreadyInState = true,
                )
            try {
                write(existing.subscribeItemId.ifBlank { targetId }, existing.itemType)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                return failFromError(error, "取消预约失败")
            }
            repeat(2) { attempt ->
                if (attempt > 0) waitMs(350L)
                val after = try {
                    readComing()
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (_: Exception) {
                    return@repeat
                }
                if (findMatch(after) == null) {
                    return ReservationSyncOutcome.ConfirmedCloud(
                        seriesId = targetId,
                        subscribeItemId = existing.subscribeItemId.ifBlank { targetId },
                        itemType = existing.itemType,
                        subscribed = false,
                    )
                }
            }
            return ReservationSyncOutcome.Unverified("云端尚未确认取消预约，请到「新剧预约」刷新核对")
        }

        // Subscribe: try up to 2 official item_type candidates (e.g. 1=ShortPlay, 14=MotionComic).
        var lastError: Exception? = null
        var anyWriteAccepted = false
        for (itemType in types.take(2)) {
            val writeOk = try {
                write(trackedSubscribeItemId.ifBlank { targetId }, itemType)
                true
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                lastError = error
                if (isTerminalError(error)) return failFromError(error, "同步预约失败")
                false
            }
            if (!writeOk) continue
            anyWriteAccepted = true
            repeat(2) { attempt ->
                if (attempt > 0) waitMs(350L)
                val after = try {
                    readComing()
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (partial: PartialReservations) {
                    return ReservationSyncOutcome.Unverified(partial.message.orEmpty())
                } catch (error: Exception) {
                    if (isTerminalError(error)) return failFromError(error, "无法核对红果预约")
                    null
                }
                val matched = after?.let(::findMatch)
                if (matched != null) {
                    return ReservationSyncOutcome.ConfirmedCloud(
                        seriesId = matched.seriesId,
                        subscribeItemId = matched.subscribeItemId.ifBlank { targetId },
                        itemType = matched.itemType.takeIf { it > 0 } ?: itemType,
                        subscribed = true,
                    )
                }
            }
        }
        return if (anyWriteAccepted) {
            ReservationSyncOutcome.Unverified("红果云端预约列表中未核对到该剧，请到「新剧预约」确认")
        } else {
            failFromError(lastError, "同步到红果预约失败")
        }
    }

    private fun isTerminalError(error: Exception): Boolean {
        if (error is RedfruitCloudException) {
            if (error.authenticationRejected || error.httpStatus in setOf(401, 403, 429)) return true
            val issue = SyncIssue.classify(error)
            if (issue in setOf(SyncIssue.SESSION, SyncIssue.RATE_LIMIT, SyncIssue.TIMEOUT, SyncIssue.DNS, SyncIssue.CONNECTION)) {
                return true
            }
        }
        return error is java.io.InterruptedIOException || error is java.net.SocketException
    }

    private fun failFromError(error: Exception?, fallback: String): ReservationSyncOutcome.Failed {
        val auth = (error as? RedfruitCloudException)?.authenticationRejected == true ||
            (error as? RedfruitCloudException)?.httpStatus in setOf(401, 403)
        val msg = error?.message?.takeIf { it.isNotBlank() } ?: fallback
        return ReservationSyncOutcome.Failed(msg, authRequired = auth)
    }
}

/**
 * Bridges Xiaoguo AI reservation and favorite actions into the user's real Redfruit account,
 * local reservation monitor, and account library.
 */
internal class XiaoguoAccountBridge(
    private val account: RedfruitAccountManager,
    private val monitor: ReservationCheckCoordinator,
    private val repository: ContentRepository,
    private val invalidateReservationCache: () -> Unit,
    private val viewingInterests: ViewingInterestStore? = null,
) {
    /**
     * Synchronizes a drama reservation (`subscribe = true`) or cancellation (`subscribe = false`).
     *
     * - Signed-in + Web-QR fallback (or manual button click): writes to the user's real Redfruit
     *   account via `setReservation` and verifies via `COMING` readback.
     * - Signed-in + native mobile session (`alreadyExecutedOnAccount = true`): verifies via
     *   `COMING` readback, syncs `reservationMonitor`, and invalidates `ReservationsActivity` cache.
     * - Guest: records into local `reservationMonitor` so 「我的 → 预约」 actually shows it on watch.
     */
    suspend fun syncReservation(
        owner: String,
        seriesId: String,
        title: String,
        cover: String = "",
        expectedText: String = "",
        preferredItemType: Int = 0,
        subscribe: Boolean,
        alreadyExecutedOnAccount: Boolean = false,
    ): ReservationSyncOutcome {
        account.awaitRestored()
        if (owner != account.readerOwner()) throw CancellationException("账号已切换")

        val safeTitle = title.trim().ifBlank { "剧集 $seriesId" }
        val tracked = monitor.trackedPending().firstOrNull { it.seriesId == seriesId }

        if (owner == "guest" || !account.hasCloudSession()) {
            if (owner != "guest" && !account.hasCloudSession()) {
                return ReservationSyncOutcome.Failed("请先在「红果账号」完成登录合并后再同步预约")
            }
            if (subscribe) {
                monitor.recordPending(
                    seriesId = seriesId,
                    subscribeItemId = seriesId,
                    title = safeTitle,
                    cover = cover,
                    expectedText = expectedText,
                    itemType = preferredItemType.takeIf { it > 0 } ?: XiaoguoActionPolicy.ITEM_TYPE_SHORT_PLAY,
                    cloudSynced = false,
                )
                monitor.syncSchedule()
            } else {
                monitor.recordUntracked(seriesId)
            }
            invalidateReservationCache()
            return ReservationSyncOutcome.LocalOnly(seriesId = seriesId, subscribed = subscribe)
        }

        if (alreadyExecutedOnAccount) {
            // A failed read cannot justify replaying a write or reporting a cancellation.
            val coming = try {
                readCloudComing(owner, seriesId, tracked?.subscribeItemId)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                return ReservationSyncOutcome.Unverified("暂时无法核对云端预约，请到「新剧预约」刷新核对")
            }
            val matched = coming.firstOrNull { it.matchesReservation(seriesId, tracked?.subscribeItemId) }
            if (subscribe && matched != null) {
                monitor.absorbCloudComing(coming)
                monitor.syncSchedule()
                invalidateReservationCache()
                return ReservationSyncOutcome.ConfirmedCloud(
                    seriesId = matched.seriesId,
                    subscribeItemId = matched.subscribeItemId,
                    itemType = matched.itemType,
                    subscribed = true,
                )
            }
            if (!subscribe && matched == null) {
                monitor.recordUntracked(seriesId)
                invalidateReservationCache()
                return ReservationSyncOutcome.ConfirmedCloud(
                    seriesId = seriesId,
                    subscribeItemId = tracked?.subscribeItemId ?: seriesId,
                    itemType = tracked?.itemType ?: XiaoguoActionPolicy.ITEM_TYPE_SHORT_PLAY,
                    subscribed = false,
                )
            }
            return ReservationSyncOutcome.Unverified("云端状态尚未更新，请到「新剧预约」刷新核对")
        }

        val candidates = XiaoguoActionPolicy.candidateItemTypes(
            preferred = preferredItemType,
            trackedItemType = tracked?.itemType ?: 0,
        )
        val outcome = XiaoguoActionPolicy.executeVerifiedCloudReservation(
            seriesId = seriesId,
            subscribe = subscribe,
            candidateTypes = candidates,
            trackedSubscribeItemId = tracked?.subscribeItemId ?: seriesId,
            write = { itemId, itemType ->
                if (owner != account.readerOwner()) throw CancellationException("账号已切换")
                account.setReservation(seriesId = itemId, subscribe = subscribe, itemType = itemType)
            },
            readComing = { readCloudComing(owner, seriesId, tracked?.subscribeItemId) },
        )
        if (owner != account.readerOwner()) throw CancellationException("账号已切换")
        if (outcome is ReservationSyncOutcome.ConfirmedCloud) {
            if (subscribe) {
                monitor.recordPending(
                    seriesId = outcome.seriesId,
                    subscribeItemId = outcome.subscribeItemId,
                    title = safeTitle,
                    cover = cover,
                    expectedText = expectedText,
                    itemType = outcome.itemType,
                    cloudSynced = true,
                )
                monitor.syncSchedule()
            } else {
                monitor.recordUntracked(seriesId)
            }
            invalidateReservationCache()
            PlayerDiagLog.i("XiaoguoBridge op=reserve subscribe=$subscribe itemType=${outcome.itemType} result=confirmed")
        } else {
            PlayerDiagLog.w("XiaoguoBridge op=reserve subscribe=$subscribe result=${outcome::class.simpleName}")
        }
        return outcome
    }

    suspend fun syncFavorite(
        owner: String,
        seriesId: String,
        title: String,
        cover: String = "",
        add: Boolean,
    ): FavoriteSyncOutcome {
        account.awaitRestored()
        if (owner != account.readerOwner()) throw CancellationException("账号已切换")
        if (seriesId.isBlank()) return FavoriteSyncOutcome.Failed("剧集编号无效")
        return try {
            val safeTitle = title.trim().ifBlank { "剧集 $seriesId" }
            repository.setFavorite(
                seriesId = seriesId,
                seriesTitle = safeTitle,
                cover = cover,
                source = SeriesSource.APP,
                episodeCount = 0,
                added = add,
            )
            FavoriteSyncOutcome.Done(
                added = add,
                cloudAutoSync = owner != "guest" && account.status.value.autoSyncEnabled,
            )
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Exception) {
            FavoriteSyncOutcome.Failed(error.message?.takeIf { it.isNotBlank() } ?: "操作失败")
        }
    }

    fun findLocalPendingReservation(targetTitle: String): PendingReservationCandidate? {
        if (targetTitle.isBlank()) return null
        val best = monitor.trackedPending()
            .mapNotNull { row ->
                val score = XiaoguoActionPolicy.matchPendingTitle(targetTitle, row.title)
                if (score > 0) score to row else null
            }
            .maxByOrNull { it.first }
            ?.second ?: return null
        return PendingReservationCandidate(
            seriesId = best.seriesId,
            subscribeItemId = best.subscribeItemId.ifBlank { best.seriesId },
            title = best.title,
            cover = best.cover,
            expectedText = best.expectedText,
            itemType = best.itemType,
        )
    }

    suspend fun findCloudPendingReservation(owner: String, targetTitle: String): PendingReservationCandidate? {
        if (targetTitle.isBlank() || owner == "guest") return null
        account.awaitRestored()
        if (owner != account.readerOwner() || !account.hasCloudSession()) return null
        val coming = try {
            readCloudComing(owner)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            return null
        }
        monitor.absorbCloudComing(coming)
        val best = coming
            .mapNotNull { row ->
                val score = XiaoguoActionPolicy.matchPendingTitle(targetTitle, row.seriesTitle)
                if (score > 0) score to row else null
            }
            .maxByOrNull { it.first }
            ?.second ?: return null
        return PendingReservationCandidate(
            seriesId = best.seriesId,
            subscribeItemId = best.subscribeItemId.ifBlank { best.seriesId },
            title = best.seriesTitle,
            cover = best.cover,
            expectedText = best.hotText,
            itemType = best.itemType,
        )
    }

    suspend fun queryAccountReservations(owner: String): AccountReservationsSnapshot {
        account.awaitRestored()
        if (owner == "guest" || owner != account.readerOwner()) throw CancellationException("账号已切换")
        return coroutineScope {
            val onlineDef = async {
                account.libraryReservationPage(
                    tab = RedfruitReservationTab.ONLINE,
                    offset = 0,
                    limit = 20,
                ) ?: throw PartialReservations()
            }
            val comingDef = async { readCloudComing(owner) }
            val online = onlineDef.await()
            val coming = comingDef.await()
            if (owner != account.readerOwner()) throw CancellationException("账号已切换")
            monitor.absorbCloudComing(coming)
            AccountReservationsSnapshot(
                online = online.items,
                coming = coming,
                moreOnline = online.hasMore || online.onlineTotalCount > online.items.size,
            )
        }
    }

    suspend fun queryAccountRecentHistory(owner: String): AccountHistorySnapshot {
        account.awaitRestored()
        fun checkOwner() {
            if (owner == "guest" || owner != account.readerOwner()) throw CancellationException("账号已切换")
        }
        checkOwner()
        return loadAccountHistory(
            cloud = { account.assistantRecent(owner) },
            local = { checkOwner(); repository.recentHistory() },
        ).also { checkOwner() }
    }

    suspend fun queryAccountFavorites(owner: String): List<FavoriteEntity> {
        account.awaitRestored()
        if (owner == "guest" || owner != account.readerOwner()) throw CancellationException("账号已切换")
        return account.libraryFavorites()
    }

    suspend fun queryAccountPreferences(owner: String): ViewingInterestPage {
        account.awaitRestored()
        if (owner == "guest" || owner != account.readerOwner()) throw CancellationException("账号已切换")
        return account.readViewingInterests(owner)
    }

    suspend fun saveAccountPreferences(
        owner: String,
        original: ViewingInterests,
        target: ViewingInterests,
    ): ViewingInterests {
        account.awaitRestored()
        if (owner == "guest" || owner != account.readerOwner()) throw CancellationException("账号已切换")
        val saved = account.saveViewingInterests(owner, original, target)
        if (owner != account.readerOwner()) throw CancellationException("账号已切换")
        viewingInterests?.inherit(ViewingInterestStore.key(owner))
        return saved
    }

    private suspend fun readCloudComing(
        owner: String, seriesId: String? = null, subscribeItemId: String? = null,
    ): List<RedfruitReservation> = loadPendingReservations(seriesId, subscribeItemId) { offset, sessionId ->
        if (owner != account.readerOwner()) throw CancellationException("账号已切换")
        val page = account.libraryReservationPage(
            tab = RedfruitReservationTab.COMING,
            offset = offset,
            limit = RedfruitCloudLibrary.RESERVATIONS_PAGE_SIZE,
            sessionId = sessionId,
        )
        if (owner != account.readerOwner()) throw CancellationException("账号已切换")
        page
    }
}
