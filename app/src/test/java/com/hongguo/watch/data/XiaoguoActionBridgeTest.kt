// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.data

import com.hongguo.watch.data.db.WatchHistoryEntity
import com.hongguo.watch.data.redfruit.RedfruitCloudException
import com.hongguo.watch.data.redfruit.RedfruitReservation
import com.hongguo.watch.data.redfruit.RedfruitReservationPage
import com.hongguo.watch.upstream.AiSearchPhase
import com.hongguo.watch.upstream.XiaoguoSegment
import com.hongguo.watch.upstream.XiaoguoStream
import com.hongguo.watch.upstream.XiaoguoToolAction
import com.hongguo.watch.upstream.XiaoguoToolKind
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class XiaoguoActionBridgeTest {
    private fun feedMessage(stream: XiaoguoStream, msgData: JSONObject) {
        val envelope = JSONObject()
            .put("code", 0)
            .put("event_cmd", 1)
            .put(
                "event_body",
                JSONObject().put("cmd_type", 1).put("msg_data", msgData.toString()),
            )
        stream.line("event: message")
        stream.line("data: $envelope")
        stream.line("")
    }

    private fun reservationRow(
        seriesId: String,
        subscribeItemId: String = seriesId,
        itemType: Int = 1,
    ) = RedfruitReservation(
        seriesId = seriesId,
        seriesTitle = "测试剧",
        cover = "",
        episodeCount = 0,
        hotValue = 0L,
        hotText = "",
        online = false,
        subscribedAt = 1_700_000_000_000L,
        subscribeItemId = subscribeItemId,
        itemType = itemType,
        hasSubscribed = true,
    )

    private fun page(
        items: List<RedfruitReservation>, next: Int = 0, expected: Int = 0, reliable: Boolean = true,
    ) = RedfruitReservationPage(
        items, next > 0, next, "page-$next", 0, expected, "", reliableForLookup = reliable,
    )

    @Test fun cancellationFindsTheTargetBeyondTheThirdPageAndChecksTheActualItemId() = runBlocking {
        val writes = mutableListOf<Pair<String, Int>>()
        val cursors = mutableListOf<Pair<Int, String>>()
        val result = XiaoguoActionPolicy.executeVerifiedCloudReservation(
            seriesId = "drama", subscribe = false, candidateTypes = listOf(1),
            trackedSubscribeItemId = "item",
            write = { id, type -> writes += id to type },
            readComing = {
                loadPendingReservations("drama", "item") { offset, session ->
                    cursors += offset to session
                    when {
                        writes.isNotEmpty() -> page(emptyList())
                        offset < 3 -> page(listOf(reservationRow("other-$offset")), next = offset + 1)
                        else -> page(listOf(reservationRow("alternate", "item", 14)))
                    }
                }
            },
            waitMs = {},
        )
        assertEquals(listOf("item" to 14), writes)
        assertEquals(listOf(0 to "", 1 to "page-1", 2 to "page-2", 3 to "page-3", 0 to ""), cursors)
        assertFalse((result as ReservationSyncOutcome.ConfirmedCloud).subscribed)
    }

    @Test fun releasedAndUnsubscribedCardsCannotConfirmAPendingReservation() = runBlocking {
        val inactive = listOf(
            reservationRow("inactive").copy(hasSubscribed = false),
            reservationRow("released").copy(online = true),
        )
        for (row in inactive) {
            val result = XiaoguoActionPolicy.executeVerifiedCloudReservation(
                seriesId = row.seriesId, subscribe = true, candidateTypes = listOf(1),
                write = { _, _ -> },
                readComing = { loadPendingReservations(row.seriesId) { _, _ -> page(inactive) } },
                waitMs = {},
            )
            assertTrue(result is ReservationSyncOutcome.Unverified)
        }
    }

    @Test fun incompletePageCannotProveAnExistingReservationWasCancelled() = runBlocking {
        val first = page(listOf(reservationRow("other")), next = 1)
        val badTails = listOf(
            null, first, page(emptyList(), next = 2), page(emptyList(), expected = 2),
            page(emptyList(), reliable = false), page(listOf(reservationRow("other")), next = 2),
        )
        for (tail in badTails) {
            val result = XiaoguoActionPolicy.executeVerifiedCloudReservation(
                seriesId = "target", subscribe = false, candidateTypes = listOf(1),
                write = { _, _ -> error("unexpected write on incomplete read") },
                readComing = { loadPendingReservations { start, _ -> if (start == 0) first else tail } },
                waitMs = {},
            )
            assertTrue(result is ReservationSyncOutcome.Unverified)
        }
    }

    @Test fun incompleteReadbackAfterCancellationDoesNotClaimSuccessOrRepeatWrite() = runBlocking {
        var writes = 0
        val result = XiaoguoActionPolicy.executeVerifiedCloudReservation(
            seriesId = "target", subscribe = false, candidateTypes = listOf(1),
            write = { _, _ -> writes++ },
            readComing = {
                loadPendingReservations { _, _ ->
                    if (writes == 0) page(listOf(reservationRow("target"))) else null
                }
            },
            waitMs = {},
        )
        assertEquals(1, writes)
        assertTrue(result is ReservationSyncOutcome.Unverified)
    }

    @Test fun pageLimitAndMissingPagesNeverTriggerAnotherSubscriptionWrite() = runBlocking {
        var pages = 0
        var writes = 0
        val result = XiaoguoActionPolicy.executeVerifiedCloudReservation(
            seriesId = "target", subscribe = true, candidateTypes = listOf(1, 14),
            write = { _, _ -> writes++ },
            readComing = {
                loadPendingReservations { offset, _ ->
                    check(++pages < 100)
                    page(listOf(reservationRow("other-$offset")), next = offset + 1)
                }
            },
            waitMs = {},
        )
        assertTrue(result is ReservationSyncOutcome.Unverified)
        assertEquals(1, writes)
        assertTrue(pages in 4..99)
    }

    @Test fun historyUsesTheSourceThatActuallyReturnedTheRows() = runBlocking {
        val record = WatchHistoryEntity("one", "test", "", "e", 1, 1000, 5000, 10, "APP")
        val local = listOf(record)
        assertEquals(AccountHistorySnapshot(local, false), loadAccountHistory({ emptyList() }, { local }))
        assertEquals(AccountHistorySnapshot(local, false), loadAccountHistory({ throw IOException() }, { local }))
        assertEquals(AccountHistorySnapshot(local, true), loadAccountHistory({ local }, { error("local") }))
        val error = runCatching { loadAccountHistory({ throw IOException() }, { emptyList() }) }.exceptionOrNull()
        assertTrue(error is IOException)
        val cancel = runCatching { loadAccountHistory({ throw CancellationException() }, { local }) }.exceptionOrNull()
        assertTrue(cancel is CancellationException)
    }

    @Test fun parsesLiveToolExecStateForAutoReserveWithout64BitPrecisionLoss() {
        val stream = XiaoguoStream("帮我预约《万妖图录传第十七季》")
        val tags = JSONArray(
            """[{
                "Type":0,
                "TagInfo":{
                    "TagType":3,
                    "TagID":100,
                    "Data":{
                        "CellData":[{
                            "cell_name":"已自动执行",
                            "show_type":623,
                            "picture_data":[{
                                "tool_exec_state":{
                                    "tool_name":"tool_reserve_series",
                                    "exec_state":1,
                                    "report_params":{
                                        "set_content":"auto_reserve",
                                        "virtual_book_id":"7720663010221493272",
                                        "reserve_card_type":"playlet"
                                    },
                                    "payload_list":[{
                                        "title":"万妖图录传第十七季",
                                        "sub_title":"已预约",
                                        "head_img":"https://p3-reading-sign.fqnovelpic.com/cover.image"
                                    }],
                                    "through_info":"{\"book_id\":7720663010221493272,\"film_name\":\"万妖图录传第十七季\",\"sub_title\":\"已预约\"}"
                                }
                            }]
                        }]
                    }
                }
            }]""",
        )
        feedMessage(
            stream,
            JSONObject()
                .put("message", "<data-block id=100></data-block>好的，小果已经帮你预约《万妖图录传第十七季》了。")
                .put("text_tags", tags),
        )
        val snap = stream.snapshot(done = true)
        assertEquals(AiSearchPhase.COMPLETED, snap.phase)
        assertEquals(1, snap.toolActions.size)
        val action = snap.toolActions.single()
        assertEquals(XiaoguoToolKind.RESERVE_SERIES, action.kind)
        assertTrue(action.autoExecuted)
        assertTrue(action.serverSucceeded)
        assertEquals("7720663010221493272", action.seriesId)
        assertEquals("万妖图录传第十七季", action.title)
        assertEquals(1, action.subscribeItemType)
    }

    @Test fun parsesToolOnlyUncollectFrameWithoutFailingAsEmpty() {
        val stream = XiaoguoStream("帮我取消收藏《万妖图录传第一季》")
        val tags = JSONArray(
            """[{
                "Type":0,
                "TagInfo":{
                    "TagType":3,
                    "TagID":100,
                    "Data":{
                        "CellData":[{
                            "cell_name":"取消收藏",
                            "show_type":623,
                            "picture_data":[{
                                "tool_info":{
                                    "tool_name":"tool_uncollect_film",
                                    "op_type":2,
                                    "through_info":"{\"book_id\":7621200213801176126,\"film_name\":\"万妖图录传第一季\"}"
                                },
                                "button_text":"一键执行"
                            }]
                        }]
                    }
                }
            }]""",
        )
        feedMessage(
            stream,
            JSONObject()
                .put("message", "<data-block id=100></data-block>")
                .put("text_tags", tags),
        )
        val snap = stream.snapshot(done = true)
        assertEquals(AiSearchPhase.COMPLETED, snap.phase)
        assertEquals("", snap.summary)
        val action = snap.toolActions.single()
        assertEquals(XiaoguoToolKind.UNCOLLECT_SERIES, action.kind)
        assertFalse(action.autoExecuted)
        assertEquals("7621200213801176126", action.seriesId)
        assertEquals("万妖图录传第一季", action.title)
        assertEquals("一键执行", action.buttonText)
    }

    @Test fun parsesUpcomingVideoCardWithSubscribedStateAndItemType() {
        val stream = XiaoguoStream("取消预约《女相师2》")
        val tags = JSONArray(
            """[{
                "Type":0,
                "TagInfo":{
                    "TagType":3,
                    "TagID":100,
                    "Data":{
                        "CellData":[{
                            "show_type":669,
                            "cell_data":[{
                                "video_data":[{
                                    "series_id":"7600680161347898430",
                                    "title":"女相师2",
                                    "content_type":1002,
                                    "online_subscribed":true,
                                    "sub_title_list":[
                                        {"content":"预告"},
                                        {"content":"1082.5万人预约"},
                                        {"content":"1月上线"}
                                    ]
                                }]
                            }]
                        }]
                    }
                }
            }]""",
        )
        feedMessage(
            stream,
            JSONObject()
                .put("message", "你可以点击下方按钮确认取消预约《女相师2》哦。<data-block id=100></data-block>")
                .put("text_tags", tags),
        )
        val item = stream.snapshot(done = true).items.single()
        assertTrue(item.upcoming)
        assertTrue(item.subscribed)
        assertEquals(1, item.subscribeItemType)
        assertEquals("1082.5万人预约 · 1月上线", item.upcomingHint)
    }

    @Test fun verifiedReservationFallsBackFromShortPlayToMotionComicItemTypeAndConfirmsViaReadback() = runBlocking {
        val writes = mutableListOf<Pair<String, Int>>()
        var cloudRows = emptyList<RedfruitReservation>()
        val outcome = XiaoguoActionPolicy.executeVerifiedCloudReservation(
            seriesId = "7720663010221493272",
            subscribe = true,
            candidateTypes = XiaoguoActionPolicy.candidateItemTypes(preferred = 1),
            write = { id, itemType ->
                writes += id to itemType
                if (itemType == 14) {
                    cloudRows = listOf(reservationRow(seriesId = id, itemType = 14))
                }
            },
            readComing = { cloudRows },
            waitMs = {},
        )
        assertEquals(
            listOf("7720663010221493272" to 1, "7720663010221493272" to 14),
            writes,
        )
        val confirmed = outcome as ReservationSyncOutcome.ConfirmedCloud
        assertTrue(confirmed.subscribed)
        assertEquals(14, confirmed.itemType)
    }

    @Test fun verifiedReservationNeverFakesSuccessWhenReadbackCannotConfirm() = runBlocking {
        val outcome = XiaoguoActionPolicy.executeVerifiedCloudReservation(
            seriesId = "7720663010221493272",
            subscribe = true,
            candidateTypes = listOf(1, 14),
            write = { _, _ -> },
            readComing = { emptyList() },
            waitMs = {},
        )
        assertTrue(outcome is ReservationSyncOutcome.Unverified)
    }

    @Test fun verifiedReservationAbortsImmediatelyOnAuthRejectionWithoutRetryingAlternateItemType() = runBlocking {
        var attempts = 0
        val outcome = XiaoguoActionPolicy.executeVerifiedCloudReservation(
            seriesId = "7600680161347898430",
            subscribe = true,
            candidateTypes = listOf(1, 14),
            write = { _, _ ->
                attempts++
                throw RedfruitCloudException("登录已失效", authenticationRejected = true, httpStatus = 401)
            },
            readComing = { emptyList() },
            waitMs = {},
        )
        assertEquals(1, attempts)
        val failed = outcome as ReservationSyncOutcome.Failed
        assertTrue(failed.authRequired)
    }

    @Test fun verifiedCancelUsesExactCloudItemTypeAndConfirmsRemoval() = runBlocking {
        val writes = mutableListOf<Pair<String, Int>>()
        var cloudRows = listOf(reservationRow(seriesId = "7720663010221493272", subscribeItemId = "7720663010221493272", itemType = 14))
        val outcome = XiaoguoActionPolicy.executeVerifiedCloudReservation(
            seriesId = "7720663010221493272",
            subscribe = false,
            candidateTypes = listOf(1, 14),
            write = { id, itemType ->
                writes += id to itemType
                cloudRows = emptyList()
            },
            readComing = { cloudRows },
            waitMs = {},
        )
        assertEquals(listOf("7720663010221493272" to 14), writes)
        val confirmed = outcome as ReservationSyncOutcome.ConfirmedCloud
        assertFalse(confirmed.subscribed)
        assertEquals(14, confirmed.itemType)
    }

    @Test fun unbridgedCloudClaimDetectionCatchesPlainTextSuccessAndIgnoresBridgedOrRefusals() {
        assertTrue(
            XiaoguoActionPolicy.hasUnbridgedCloudClaim(
                "好的，小果已经帮你预约《女相师2》了，你可以在「我的」-「预约」中查看。",
                emptyList(),
            ),
        )
        assertFalse(
            XiaoguoActionPolicy.hasUnbridgedCloudClaim(
                "好的，小果已经帮你预约《女相师2》了。",
                listOf(
                    XiaoguoToolAction(
                        kind = XiaoguoToolKind.RESERVE_SERIES,
                        toolName = "tool_reserve_series",
                        autoExecuted = true,
                        serverSucceeded = true,
                        seriesId = "7600680161347898430",
                    ),
                ),
            ),
        )
        assertFalse(
            XiaoguoActionPolicy.hasUnbridgedCloudClaim(
                "目前没有找到对应的剧集信息，没办法直接帮你预约哦～",
                emptyList(),
            ),
        )
        assertFalse(
            XiaoguoActionPolicy.hasUnbridgedCloudClaim(
                "该剧已经正式上架啦，不需要预约提醒哦。",
                emptyList(),
            ),
        )
    }

    @Test fun parsesLiveMotionComicCancelCardWithItemType14() {
        val stream = XiaoguoStream("取消预约《万妖图录传第十七季》")
        val tags = JSONArray(
            """[{
                "Type":0,
                "TagInfo":{
                    "TagType":3,
                    "TagID":100,
                    "Data":{
                        "CellData":[{
                            "show_type":669,
                            "cell_data":[{
                                "video_data":[{
                                    "series_id":"7720663010221493272",
                                    "title":"万妖图录传第十七季",
                                    "content_type":1007,
                                    "online_subscribed":true,
                                    "sub_title_list":[
                                        {"content":"预告"},
                                        {"content":"554.7万人预约"},
                                        {"content":"1月16日上线"}
                                    ]
                                }]
                            }]
                        }]
                    }
                }
            }]""",
        )
        feedMessage(
            stream,
            JSONObject()
                .put("message", "你可以点击下方按钮取消预约哦～\n\n<data-block id=100></data-block>")
                .put("text_tags", tags),
        )
        val item = stream.snapshot(done = true).items.single()
        assertEquals("7720663010221493272", item.seriesId)
        assertTrue(item.upcoming)
        assertTrue(item.subscribed)
        assertEquals(14, item.subscribeItemType)
        assertEquals("554.7万人预约 · 1月16日上线", item.upcomingHint)
    }

    @Test fun detectsDanglingCancelButtonIntentAndMatchesPendingTitles() {
        val dangling = XiaoguoActionPolicy.detectCancelReservationIntent(
            question = "取消预约《万妖图录传第十七季》",
            answerText = "你可以点击下方按钮取消《万妖图录传第十七季》的预约哦。",
        )
        assertEquals("万妖图录传第十七季", dangling?.targetTitle)
        assertTrue(dangling?.promisesButton == true)

        val noBrackets = XiaoguoActionPolicy.detectCancelReservationIntent(
            question = "取消预约 万妖图录传第十七季吧",
            answerText = "当前未查到预约记录。",
        )
        assertEquals("万妖图录传第十七季", noBrackets?.targetTitle)
        assertFalse(noBrackets?.promisesButton == true)

        val unrelated = XiaoguoActionPolicy.detectCancelReservationIntent(
            question = "推荐三部古装悬疑短剧",
            answerText = "为你推荐以下三部热门古装悬疑短剧。",
        )
        assertEquals(null, unrelated)

        assertEquals(2, XiaoguoActionPolicy.matchPendingTitle("《万妖图录传第十七季》", "万妖图录传第十七季"))
        assertEquals(1, XiaoguoActionPolicy.matchPendingTitle("万妖图录传", "万妖图录传第十七季"))
        assertEquals(0, XiaoguoActionPolicy.matchPendingTitle("女相师2", "万妖图录传第十七季"))
    }

    @Test fun detectsPersonalAccountQueriesWithoutHijackingSpecificDramaActions() {
        assertEquals(
            XiaoguoAccountQueryIntent.Reservations(focusOnline = true),
            XiaoguoActionPolicy.detectAccountQueryIntent("我预约的剧有没有新上线的"),
        )
        assertEquals(
            XiaoguoAccountQueryIntent.Reservations(focusOnline = false),
            XiaoguoActionPolicy.detectAccountQueryIntent("查查我的预约"),
        )
        assertEquals(null, XiaoguoActionPolicy.detectAccountQueryIntent("帮我预约《万妖图录传第十七季》"))
        assertEquals(null, XiaoguoActionPolicy.detectAccountQueryIntent("取消预约《万妖图录传第十七季》"))

        assertEquals(
            XiaoguoAccountQueryIntent.RecentHistory,
            XiaoguoActionPolicy.detectAccountQueryIntent("找回我最近在看的短剧"),
        )
        assertEquals(
            XiaoguoAccountQueryIntent.RecentHistory,
            XiaoguoActionPolicy.detectAccountQueryIntent("查查我最近看的短剧"),
        )

        assertEquals(
            XiaoguoAccountQueryIntent.Favorites,
            XiaoguoActionPolicy.detectAccountQueryIntent("我收藏了哪些剧"),
        )
        assertEquals(null, XiaoguoActionPolicy.detectAccountQueryIntent("帮我收藏《万妖图录传》"))

        assertTrue(
            XiaoguoActionPolicy.detectAccountQueryIntent("帮我调整我的偏好")
                is XiaoguoAccountQueryIntent.Preferences,
        )
        assertTrue(
            XiaoguoActionPolicy.detectAccountQueryIntent("多推悬疑、仙侠，少推古言", awaitingPreferenceReply = true)
                is XiaoguoAccountQueryIntent.Preferences,
        )
        assertEquals(
            null,
            XiaoguoActionPolicy.detectAccountQueryIntent("推荐三部古装短剧", awaitingPreferenceReply = true),
        )
        assertEquals(
            null,
            XiaoguoActionPolicy.detectAccountQueryIntent("给我推荐三部新热剧", awaitingPreferenceReply = true),
        )
    }

    @Test fun plansCloudPreferenceEditsWithAliasesRemovalsAudienceAndUnmappedHints() {
        val current = ViewingInterests(
            audience = Audience.ALL,
            labels = linkedMapOf(
                "古言" to InterestGroup.THEME,
                "都市" to InterestGroup.ERA,
            ),
        )
        val plan = XiaoguoActionPolicy.planPreferenceEdit(
            message = "男生向，多推悬疑、修仙、古装、漫剧，少推古言",
            page = ViewingInterestPage(value = current),
        )
        assertTrue(plan.hasChanges)
        assertEquals(Audience.BOYS, plan.audienceChangedTo)
        assertEquals(Audience.BOYS, plan.target.audience)
        assertTrue("悬疑" in plan.addedLabels)
        assertTrue("仙侠" in plan.addedLabels)
        assertTrue("古代" in plan.addedLabels)
        assertEquals(listOf("古言"), plan.removedLabels)
        assertTrue("都市" in plan.target.labels)
        assertFalse("古言" in plan.target.labels)
        assertEquals(listOf("漫剧"), plan.unmappedHints)
    }

    @Test fun formatsWatchProgressLikeOfficialXiaoguoSummary() {
        assertEquals(
            "看到第 156 集，全剧共 179 集，还剩 23 集未看完",
            XiaoguoActionPolicy.formatWatchProgress(156, 179),
        )
        assertEquals(
            "看到第 80 集，全剧共 80 集，已看完",
            XiaoguoActionPolicy.formatWatchProgress(80, 80),
        )
        assertEquals(
            "看到第 12 集",
            XiaoguoActionPolicy.formatWatchProgress(12, 0),
        )
        assertEquals(
            "最近观看过",
            XiaoguoActionPolicy.formatWatchProgress(0, 0),
        )
    }

    @Test fun buildsOrderedInterleavedSegmentsWithHeadingsFromDataBlocks() {
        val stream = XiaoguoStream("给我推荐三部新热剧")
        val tags = JSONArray(
            """[
                {
                    "TagInfo":{
                        "TagID":101,
                        "Data":{
                            "CellData":[{
                                "video_data":[{
                                    "series_id":"7600000000000000101",
                                    "title":"盛夏芬德拉",
                                    "episode_cnt":80
                                }]
                            }]
                        }
                    }
                },
                {
                    "TagInfo":{
                        "TagID":102,
                        "Data":{
                            "CellData":[{
                                "cell_name":"相关推荐",
                                "video_data":[
                                    {"series_id":"7600000000000000102","title":"好一个乖乖女","episode_cnt":88},
                                    {"series_id":"7600000000000000103","title":"念念有词","episode_cnt":92}
                                ]
                            }]
                        }
                    }
                }
            ]""",
        )
        feedMessage(
            stream,
            JSONObject()
                .put(
                    "message",
                    "为你精选热门短剧：\n- 《盛夏芬德拉》：口碑爆款。\n<data-block id=101></data-block>\n另外，你还可以看看以下\n<data-block id=\"102\"></data-block>",
                )
                .put("text_tags", tags),
        )
        assertTrue(stream.snapshot(done = false).segments.isEmpty())
        val snap = stream.snapshot(done = true)
        assertEquals(AiSearchPhase.COMPLETED, snap.phase)
        assertEquals(4, snap.segments.size)
        val seg0 = snap.segments[0] as XiaoguoSegment.Text
        val seg1 = snap.segments[1] as XiaoguoSegment.Cards
        val seg2 = snap.segments[2] as XiaoguoSegment.Text
        val seg3 = snap.segments[3] as XiaoguoSegment.Cards
        assertTrue(seg0.text.contains("盛夏芬德拉"))
        assertEquals("", seg1.heading)
        assertEquals(listOf("7600000000000000101"), seg1.items.map { it.seriesId })
        assertEquals("另外，你还可以看看以下", seg2.text)
        assertEquals("相关推荐", seg3.heading)
        assertEquals(
            listOf("7600000000000000102", "7600000000000000103"),
            seg3.items.map { it.seriesId },
        )
    }
}
