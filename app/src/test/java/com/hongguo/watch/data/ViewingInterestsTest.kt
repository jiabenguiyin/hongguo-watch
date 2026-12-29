package com.hongguo.watch.data

import com.hongguo.watch.data.model.Series
import com.hongguo.watch.data.redfruit.CloudViewingInterests
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ViewingInterestsTest {
    @Test fun cloudChoicesAreNotTheCatalogue() {
        val response = JSONObject("""{
            "is_double_gender":true,
            "common_data_list":[
              {"title":"主题情节","content":[{"content":"悬疑","status":1},{"content":"动作","status":0}]},
              {"title":"角色设定","content":[{"content":"萌宠","status":"like"},{"content":"路人"}]},
              {"title":"时代背景","content":[{"content":"民国","status":"1"},{"content":"校园","status":2}]}
            ]}""")
        val value = requireNotNull(CloudViewingInterests.parse(response, 1))
        assertEquals(Audience.ALL, value.audience)
        assertEquals(mapOf("悬疑" to InterestGroup.THEME, "萌宠" to InterestGroup.ROLE, "民国" to InterestGroup.ERA), value.labels)
        assertEquals(setOf("校园"), value.avoided)
        assertEquals(value, ViewingInterests.decode(value.encode()))
    }

    @Test fun channelPreferencesAndMalformedResponses() {
        val json = JSONObject("""{"common_data":{"content":[]},"male_data":{"content":[{"content":"动作","status":1}]},
            "female_data":{"content":[{"content":"女性成长","status":1}]}}""")
        assertEquals(Audience.GIRLS, CloudViewingInterests.parse(json, 0)?.audience)
        assertEquals(setOf("动作"), CloudViewingInterests.parse(json, 1)?.labels?.keys)
        assertTrue(requireNotNull(CloudViewingInterests.parse(json, 2)).empty)
        assertNull(CloudViewingInterests.parse(JSONObject(), 1))
        assertNull(CloudViewingInterests.parse(JSONObject("""{"common_data_list":["not a group"]}"""), null))
        assertNull(ViewingInterests.decode("broken data"))
        assertEquals("guest", ViewingInterestStore.key("guest"))
        assertNotEquals(ViewingInterestStore.key("1234"), ViewingInterestStore.key("5678"))
    }

    @Test fun rankingOnlyMovesExistingShowsAndKeepsTiesStable() {
        val original = listOf(Series("1","校园日记"),Series("2","平常的一天"),Series("3","失踪谜案"),
            Series("4","雨夜", tags = listOf("悬疑")), Series("5","另一个故事"))
        val choices = ViewingInterests(labels = mapOf("悬疑" to InterestGroup.THEME), avoided = setOf("校园"))
        assertEquals(listOf("4","3","2","5","1"), choices.order(original).map { it.id })
        assertEquals(listOf("1","2","3","4","5"), ViewingInterests().order(original).map { it.id })
        assertEquals(choices.copy(labels = emptyMap()), choices.toggle("悬疑", InterestGroup.THEME))
    }

    @Test fun changingGroupsCannotSelectMoreThanThirtyOrKeepRejectedTags() {
        var value = ViewingInterests(avoided = setOf("喜剧"))
        value = value.toggle("喜剧", InterestGroup.THEME)
        assertTrue(value.avoided.isEmpty())
        for (n in 1..50) value = value.toggle("分类" + n, InterestGroup.ROLE)
        assertEquals(30, value.labels.size)
        assertEquals(value, ViewingInterests.decode(value.encode()))
    }

    @Test fun editsWhileLoadingKeepPhoneSelectionsAndUnrelatedDislikes() {
        val start = ViewingInterests()
        val draft = start.toggle("悬疑", InterestGroup.THEME)
        val fresh = ViewingInterests(Audience.ALL, mapOf("校园" to InterestGroup.ERA), setOf("动作", "悬疑"))
        val merged = fresh.withEdits(start, draft)
        assertEquals(Audience.ALL, merged.audience)
        assertEquals(setOf("校园", "悬疑"), merged.labels.keys)
        assertEquals(setOf("动作"), merged.avoided)
        assertEquals(merged, merged.withEdits(start, draft))
    }

    @Test fun onlyExplicitRemovalsAndAudienceEditsApplyToNewerCloudData() {
        val base = ViewingInterests(Audience.ALL, mapOf("校园" to InterestGroup.ERA))
        val after = base.copy(audience = Audience.GIRLS, labels = emptyMap())
        val actual = base.toggle("悬疑", InterestGroup.THEME).withEdits(base, after)
        assertEquals(Audience.GIRLS, actual.audience)
        assertEquals(setOf("悬疑"), actual.labels.keys)
    }

    @Test fun submissionRespectsScopeEvenDuringInitialReadOrRetry() {
        val draft = ViewingInterests(Audience.ALL)
        assertFalse(ViewingState().canSubmit(draft))
        assertFalse(ViewingState(scope = "guest", loading = true).canSubmit(draft))
        assertTrue(ViewingState(scope = "guest", source = ViewingState.Source.GUEST).canSubmit(draft))
        val account = ViewingState(scope = "account", loading = true)
        assertTrue(account.canSubmit(draft))
        assertFalse(account.canSubmit(account.value))
        assertTrue(account.copy(source = ViewingState.Source.UNKNOWN, failed = true, loading = false).canSubmit(draft))
        val oversized = (0..ViewingInterests.MAX_LABELS).associate { "标签$it" to InterestGroup.THEME }
        assertFalse(account.canSubmit(draft.copy(labels = oversized)))
    }

    @Test fun liveChoicesReplaceBuiltInsWithoutDroppingAnEditMadeWhileLoading() {
        val fresh = ViewingState(
            scope = "member", source = ViewingState.Source.CLOUD,
            options = mapOf(InterestGroup.THEME to listOf("小镇日常", "喜剧"), InterestGroup.ERA to listOf("民国")),
        )
        val guest = ViewingState(scope = "guest", source = ViewingState.Source.GUEST)
        val draft = ViewingInterests().toggle("悬疑", InterestGroup.THEME)
        assertEquals(InterestGroup.THEME.filters, guest.choices(InterestGroup.THEME, draft))
        assertNull(guest.unavailable(draft))
        assertEquals(listOf("悬疑", "小镇日常", "喜剧"), fresh.choices(InterestGroup.THEME, draft))
        assertEquals("悬疑", fresh.unavailable(draft))
        val changed = draft.toggle("悬疑", InterestGroup.THEME).toggle("小镇日常", InterestGroup.THEME)
        assertEquals(listOf("小镇日常", "喜剧"), fresh.choices(InterestGroup.THEME, changed))
        assertNull(fresh.unavailable(changed))
        assertTrue(fresh.choices(InterestGroup.ROLE, changed).isEmpty())
    }

    @Test fun aTagMovedBetweenSectionsDoesNotShowTwice() {
        val state = ViewingState(scope = "member", options = mapOf(InterestGroup.ROLE to listOf("青春")))
        val draft = ViewingInterests().toggle("青春", InterestGroup.THEME)
        assertTrue(state.choices(InterestGroup.THEME, draft).isEmpty())
        assertEquals(listOf("青春"), state.choices(InterestGroup.ROLE, draft))
        assertNull(state.unavailable(draft))
    }
}
