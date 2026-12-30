package com.hongguo.watch.upstream

import com.hongguo.watch.data.XiaoguoHistory
import com.hongguo.watch.data.XiaoguoResponses
import com.hongguo.watch.data.AssistantTask
import com.hongguo.watch.data.changeVerifiedSubscription
import com.hongguo.watch.ui.XiaoQuestion
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import kotlinx.coroutines.runBlocking

class XiaoguoStreamTest {
    private fun frame(message: JSONObject, command: Int = 1) = JSONObject().put("code", 0)
        .put("event_cmd", command)
        .put("event_body", JSONObject().put("cmd_type", command).put("msg_data", message.toString()))
    private fun feed(parser: XiaoguoStream, value: JSONObject) {
        parser.line("event: message")
        parser.line("data: " + value.toString())
        parser.line("")
    }

    @Test fun initializedConversationUsesOnlyTheOfficialAppAndSelectedQuestion() {
        assertEquals(1000, XiaoguoSession.initialize().getInt("conv_app_id"))
        val info = JSONObject("""{"code":0,"conv_user_id":"u","conversation_infos":[
            {"conv_app_id":1,"conversation_id":"bad"},{"conv_app_id":1000,"conversation_id":"test"}]}""")
        val chat = XiaoguoSession.parse(info)
        val data = chat.request("讲一讲刚才的第二部")
        assertEquals("test", data.getString("conversation_id"))
        assertEquals("讲一讲刚才的第二部", data.getString("query"))
        assertEquals("test", chat.history().getString("conversation_id"))
        assertEquals("test", chat.guideParams()["ai_conversation_id"])
        assertThrows(IOException::class.java) { XiaoguoSession.parse(JSONObject("""{"code":0}""")) }
        assertThrows(IOException::class.java) { XiaoguoSession.parse(info.put("code", 101104)) }
        assertTrue(XiaoguoRoute.entries.all { it.path.startsWith("/reading/") && !it.path.contains("://") })
    }

    @Test fun chatCombinesDeltasIgnoresUnrelatedEventsAndParsesNestedCards() {
        val stream = XiaoguoStream("推荐悬疑剧")
        val longText = "这是第一个推荐理由。".repeat(15)
        for (piece in longText.chunked(10)) feed(stream, frame(JSONObject().put("message", piece)))
        val tags = JSONArray("""[{"TagInfo":{"TagID":"5","Data":{"CellData":[{"cell_data":[{
             "video_data":[{"video_detail":{"series_id":"723456789","series_title":"剧甲","episode_cnt":12}},
                           {"video_detail":{"series_id":"723456789","series_title":"剧甲"}}]}]}]}}}]""")
        feed(stream, frame(JSONObject().put("message","<data-block id=\"5\"></data-block>").put("text_tags", tags)))
        feed(stream, frame(JSONObject().put("message","不应出现的控制消息"), 10))
        feed(stream, frame(JSONObject().put("texts", JSONArray("""["再来一部","再来一部","https://example.com"]""")), 3))
        val answer = stream.snapshot(true)
        assertEquals(AiSearchPhase.COMPLETED,answer.phase)
        assertEquals(longText,answer.summary)
        assertEquals("剧甲",answer.items.single().title)
        assertEquals(12,answer.items.single().episodeCount)
        assertEquals(listOf("再来一部"), answer.suggestions)
    }

    @Test fun refusalOrAnEmptyStreamCannotImpersonateAnAnswer() {
        assertEquals(AiSearchPhase.FAILED, XiaoguoStream("x").snapshot(true).phase)
        val s = XiaoguoStream("x")
        feed(s, JSONObject().put("code", 101104).put("err_msg", "internal detail"))
        assertEquals(AiSearchPhase.FAILED, s.snapshot(true).phase)
        assertFalse(s.snapshot(true).errorMessage.contains("internal detail"))
        assertTrue(XiaoQuestion.forEpisode("《剧甲》第3集","人物关系？").contains("避免透露"))
        assertTrue(XiaoQuestion.forEpisode("《剧甲》第3集","结局是什么？").contains("先标注剧透"))
        assertTrue(XiaoQuestion.forEpisode("《剧甲》第3集","不要说结局").contains("避免透露"))
    }

    @Test fun endMarkerFinishesWithoutClosingConnectionOrRepeatingLastDelta() {
        val s = XiaoguoStream("x")
        val value = frame(JSONObject().put("message", "一次"))
        s.line("\uFEFFdata: $value\r")
        s.line("data: [DONE]\r")
        assertTrue(s.complete)
        feed(s, value)
        assertEquals("一次", s.snapshot(true).summary)
        assertEquals(AiSearchPhase.COMPLETED, s.snapshot(true).phase)
    }

    @Test fun rawJsonErrorAndErrorEventTerminateWithoutReturningProviderText() {
        for (prefix in listOf("", "data: ")) {
            val s = XiaoguoStream("x")
            s.line(prefix + """{"code":"100103","err_msg":"internal detail"}""")
            if (prefix.isNotEmpty()) s.line("")
            assertTrue(s.complete)
            assertEquals(100103, s.rejection)
            assertFalse(s.snapshot(true).errorMessage.contains("internal detail"))
        }
        val s = XiaoguoStream("x")
        s.line("event: error")
        s.line("")
        assertTrue(s.complete)
        assertEquals(AiSearchPhase.FAILED, s.snapshot(true).phase)
    }

    @Test fun partialAnswerIsRetainedWhenAnErrorEndsTheStream() {
        val s = XiaoguoStream("x")
        feed(s, frame(JSONObject().put("message", "已收到的部分")))
        feed(s, JSONObject().put("code", 429))
        val answer = s.snapshot(true)
        assertEquals(429, s.rejection)
        assertEquals("已收到的部分", answer.summary)
        assertEquals(AiSearchPhase.FAILED, answer.phase)
    }

    @Test fun followUpNamesOnlyTheCardsInThisTurnAndRespectsSpoilerRequests() {
        assertEquals("下周上新什么", XiaoQuestion.followUp(listOf("甲"), "下周上新什么"))
        assertEquals("第二部", XiaoQuestion.followUp(emptyList(), "第二部"))
        val numbered = XiaoQuestion.followUp(listOf("甲","乙","丙"), "第二部好看吗？")
        assertTrue(numbered.contains("2《乙》"))
        assertTrue(numbered.endsWith("第二部好看吗？"))
        assertTrue(XiaoQuestion.followUp(List(12) { "甲".repeat(90) }, "刚才" + "问".repeat(298)).length <= 640)
        assertTrue(XiaoQuestion.forEpisode("《剧乙》第2集","不要告诉我结局").contains("避免透露"))
    }

    @Test fun welcomeUsesTypedCellsAndNeverOpensADeepLink() {
        val plan = JSONObject("""{"data":[{"show_type":671,"cell_data":[
            {"cell_id_str":"123","cell_name":"猜你想问","show_type":672},
            {"cell_id":456,"cell_name":"好剧速递","show_type":672},
            {"cell_id_str":"1","cell_name":"广告","show_type":99}]}]}""")
        assertEquals(listOf("123" to "猜你想问","456" to "好剧速递"), XiaoguoResponses.guideCells(plan))
        val data = JSONObject("""{"data":{"cell_view":{"search_tag_data":[
            {"tag_title":"猜一猜","tag_url":"intent://hidden"},{"tag_title":"http://invalid"},{"tag_title":"好剧来了"}]}}}""")
        assertEquals(listOf("猜一猜","好剧来了"),XiaoguoResponses.guideTags(data))
    }

    @Test fun historyIsScopedAndDoesNotRenderControlFramesAsMessages() {
        val turns = JSONArray()
        fun add(n: Int, message: String) {
            turns.put(JSONObject().put("question_id","one").put("cmd_type",n)
                .put("msg_data",JSONObject().put("message",message).toString()))
        }
        add(1,"回答")
        add(2,"欢迎卡")
        add(10,"是谁")
        assertEquals(listOf(XiaoguoHistory.Entry("是谁","回答")),
            XiaoguoResponses.history(JSONObject().put("conv_messages",turns)))
        val entries = List(20) { XiaoguoHistory.Entry("题"+it,"答") }
        assertEquals(entries.take(12),XiaoguoHistory.decode(XiaoguoHistory.encode(entries)))
        assertTrue(XiaoguoHistory.encode(List(12){XiaoguoHistory.Entry("问题","回答".repeat(7000))})
            .toString().toByteArray().size < 64*1024)
    }

    @Test fun cancelAndRestoreOnlyAfterCheckingTheSubscriptionAndReadingItBack() = runBlocking {
        for (status in 1..2) {
            val item = AssistantTask("id", "每日推荐", "", status, "")
            val writes = mutableListOf<JSONObject>()
            val reads = mutableListOf<Int>()
            assertTrue(changeVerifiedSubscription(item, list = { state ->
                reads += state
                listOf(item.copy(status = state))
            }) { writes += it })
            assertEquals(listOf(status, 3 - status), reads)
            assertEquals(status, writes.single().getInt("op"))
            assertEquals("id", writes.single().getString("task_id"))
            assertEquals(2, writes.single().length())
        }
    }

    @Test fun noDeleteNoWriteOnStaleRecordAndNoSuccessWithoutConfirmation() = runBlocking {
        val item = AssistantTask("id", "上新提醒", "", 1, "")
        var writes = 0
        assertFalse(changeVerifiedSubscription(item, { listOf(item.copy(title = "已修改")) }) { writes++ })
        assertTrue(runCatching { changeVerifiedSubscription(item.copy(status = 3), { listOf(item) }) { writes++ } }.isFailure)
        assertEquals(0, writes)
        assertFalse(changeVerifiedSubscription(item, { listOf(item) }) { writes++ })
        assertEquals(1, writes)
    }

    @Test fun subscriptionsKeepDistinctOperationsAndOnlyUseReturnedTaskIds() {
        val tasks = XiaoguoResponses.tasks(JSONObject("""{"cards":[
            {"task_id":"a","title":"每日好剧","status":1},
            {"task_id":"b","title":"今日上新","status":2},{"sub_title":"无标题"}]}"""))
        assertEquals(listOf("a","b"),tasks.map{it.id})
        assertEquals(listOf(1,2),tasks.map{it.status})
        assertThrows(IOException::class.java){XiaoguoResponses.tasks(JSONObject())}
    }
}
