package com.hongguo.watch.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReservationNotificationPolicyTest {
    @Test
    fun firstCloudBaselineSilentlyMarksOldOnlineItemsWithoutSpamming() {
        val result = ReservationNotificationPolicy.evaluate(
            previousTracked = emptyList(),
            previousNotifiedIds = emptyList(),
            baselineInitialized = false,
            cloudComing = listOf(
                TrackedReservation(seriesId = "1001", title = "待上线新剧", trackedAtMs = 100L, cloudSynced = true),
            ),
            cloudOnline = listOf(
                OnlineReservationCandidate(seriesId = "2001", title = "旧已上线剧A", episodeCount = 60),
                OnlineReservationCandidate(seriesId = "2002", title = "旧已上线剧B", episodeCount = 80),
            ),
            localOnlineProbes = emptyList(),
            nowMs = 1_000L,
        )

        assertTrue(result.baselineNowInitialized)
        assertTrue(result.alerts.isEmpty())
        assertEquals(listOf("1001"), result.nextTracked.map { it.seriesId })
        assertTrue("2001" in result.nextNotifiedIds)
        assertTrue("2002" in result.nextNotifiedIds)
    }

    @Test
    fun alertsOnceWhenTrackedComingDramaMovesOnlineEvenWithDifferentSeriesId() {
        val first = ReservationNotificationPolicy.evaluate(
            previousTracked = listOf(
                TrackedReservation(
                    seriesId = "9001",
                    subscribeItemId = "9001",
                    title = "预热剧名",
                    cover = "https://example.com/old.jpg",
                    trackedAtMs = 100L,
                    cloudSynced = true,
                ),
            ),
            previousNotifiedIds = listOf("2001"),
            baselineInitialized = true,
            cloudComing = emptyList(),
            cloudOnline = listOf(
                OnlineReservationCandidate(
                    seriesId = "9901",
                    subscribeItemId = "9001",
                    title = "正式上线剧名",
                    cover = "https://example.com/new.jpg",
                    episodeCount = 72,
                ),
            ),
            localOnlineProbes = emptyList(),
            nowMs = 2_000L,
        )

        assertEquals(1, first.alerts.size)
        assertEquals("9901", first.alerts.single().seriesId)
        assertEquals("正式上线剧名", first.alerts.single().title)
        assertEquals(72, first.alerts.single().episodeCount)
        assertTrue(first.nextTracked.isEmpty())
        assertTrue("9901" in first.nextNotifiedIds)
        assertTrue("9001" in first.nextNotifiedIds)

        // 第二次相同结果绝不重复提醒
        val second = ReservationNotificationPolicy.evaluate(
            previousTracked = first.nextTracked,
            previousNotifiedIds = first.nextNotifiedIds,
            baselineInitialized = true,
            cloudComing = emptyList(),
            cloudOnline = listOf(
                OnlineReservationCandidate(
                    seriesId = "9901",
                    subscribeItemId = "9001",
                    title = "正式上线剧名",
                    episodeCount = 72,
                ),
            ),
            localOnlineProbes = emptyList(),
            nowMs = 3_000L,
        )
        assertTrue(second.alerts.isEmpty())
    }

    @Test
    fun localProbeAlertsGuestReservationWhenEpisodesAppear() {
        val result = ReservationNotificationPolicy.evaluate(
            previousTracked = listOf(
                TrackedReservation(
                    seriesId = "3001",
                    title = "游客预约剧",
                    cover = "https://example.com/c.jpg",
                    trackedAtMs = 500L,
                    cloudSynced = false,
                ),
            ),
            previousNotifiedIds = emptyList(),
            baselineInitialized = false,
            cloudComing = null,
            cloudOnline = null,
            localOnlineProbes = listOf(
                OnlineReservationCandidate(
                    seriesId = "3001",
                    title = "游客预约剧",
                    episodeCount = 55,
                ),
            ),
            nowMs = 4_000L,
        )

        assertFalse(result.baselineNowInitialized)
        assertEquals(1, result.alerts.size)
        assertEquals("3001", result.alerts.single().seriesId)
        assertEquals(55, result.alerts.single().episodeCount)
        assertTrue(result.nextTracked.isEmpty())
    }

    @Test
    fun capsAlertsPerCheckToAvoidWristSpam() {
        val online = (1..6).map { i ->
            OnlineReservationCandidate(seriesId = "500$i", title = "新剧$i", episodeCount = 50)
        }
        val result = ReservationNotificationPolicy.evaluate(
            previousTracked = emptyList(),
            previousNotifiedIds = emptyList(),
            baselineInitialized = true,
            cloudComing = emptyList(),
            cloudOnline = online,
            localOnlineProbes = emptyList(),
            nowMs = 5_000L,
        )

        assertEquals(ReservationNotificationPolicy.MAX_ALERTS_PER_CHECK, result.alerts.size)
        // 全部 6 条都已记录，下次不会再补发刷屏
        assertEquals(6, result.nextNotifiedIds.size)
    }

    @Test
    fun buildCardMetaFormatsOnlineAndComingStatesCleanly() {
        val onlineMeta = ReservationNotificationPolicy.buildCardMeta(
            online = true,
            episodeCount = 88,
            expectedText = "",
            expectedPublishTimeSec = 0L,
            hotText = "120万热度",
            subInfo = "",
        )
        assertEquals("已上线 · 全88集 · 120万热度", onlineMeta)

        val comingMeta = ReservationNotificationPolicy.buildCardMeta(
            online = false,
            episodeCount = 0,
            expectedText = "12月28日上线",
            expectedPublishTimeSec = 0L,
            hotText = "23万人已预约",
            subInfo = "",
        )
        assertEquals("12月28日上线 · 23万人已预约", comingMeta)

        val fallbackPending = ReservationNotificationPolicy.buildCardMeta(
            online = false,
            episodeCount = 0,
            expectedText = "",
            expectedPublishTimeSec = 0L,
            hotText = "",
            subInfo = "",
        )
        assertEquals("待上线", fallbackPending)
    }

    @Test
    fun periodicJobSchedulesOnlyWhenEnabledAndHasPendingReservations() {
        assertFalse(ReservationNotificationPolicy.shouldSchedulePeriodicJob(notifyEnabled = false, trackedPendingCount = 0))
        assertFalse(ReservationNotificationPolicy.shouldSchedulePeriodicJob(notifyEnabled = false, trackedPendingCount = 3))
        assertFalse(ReservationNotificationPolicy.shouldSchedulePeriodicJob(notifyEnabled = true, trackedPendingCount = 0))
        assertTrue(ReservationNotificationPolicy.shouldSchedulePeriodicJob(notifyEnabled = true, trackedPendingCount = 1))
    }
}
