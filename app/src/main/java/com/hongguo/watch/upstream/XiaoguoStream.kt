// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.upstream

import java.io.IOException
import org.json.JSONObject

/** All assistant requests are pinned to the built-in official origin. */
internal enum class XiaoguoRoute(val path: String, val post: Boolean = true) {
    SESSION("/reading/ai_search_stream/conversation_info/v:version/"),
    MESSAGE("/reading/ai_search_stream/im_chat_event/v:version/"),
    PLAN("/reading/bookapi/plan/v:version/", false),
    CARD("/reading/bookapi/bookmall/cell/change/v", false),
    HISTORY("/reading/ai_search_stream/load_more_messages/v"),
    TASKS("/reading/ai_search_stream/list_subscriptions/v"),
    SUGGESTED("/reading/ai_search_stream/recommend_subscription/v"),
    CHANGE("/reading/ai_search_stream/update_subscription/v"),
}

/** The official visitor conversation is separate from the user's login and library. */
internal class XiaoguoSession private constructor(private val user: String, private val conversation: String) {
    fun guideParams() = mapOf(
        "ai_scene" to "sar_video_comment", "ai_conv_user_id" to user,
        "ai_conversation_id" to conversation,
    )

    fun history() = initialize().put("conv_user_id", user).put("conversation_id", conversation)
        .put("scene", "sar_video_comment").put("limit", 30)

    fun request(question: String): JSONObject = JSONObject()
        .put("query", question)
        .put("event", "search_book_stream_msg")
        .put("scene", "sar_video_comment")
        .put("conv_app_id", APP)
        .put("conv_user_id", user)
        .put("conversation_id", conversation)

    companion object {
        private const val APP = 1000
        fun memberGuideParams() = mapOf("ai_scene" to "sar_video_comment", "user_is_login" to "1")
        fun initialize(): JSONObject = JSONObject().put("conv_app_id", APP)

        fun parse(root: JSONObject): XiaoguoSession {
            if (root.optInt("code", -1) != 0) throw IOException("小果暂不可用")
            val rows = root.optJSONArray("conversation_infos")
            for (i in 0 until (rows?.length() ?: 0)) {
                val item = rows?.optJSONObject(i) ?: continue
                if (item.optInt("conv_app_id") != APP) continue
                val account = (root.optString("conv_user_id").takeUnless { it.isBlank() || it == "null" }
                    ?: item.optString("conv_user_id")).trim()
                val id = item.optString("conversation_id").trim()
                if (listOf(account, id).all { it.length in 1..256 && it != "null" }) {
                    return XiaoguoSession(account, id)
                }
            }
            throw IOException("暂未获得小果会话")
        }
    }
}

/** Consume assistant answer fragments, cards, follow-up suggestions, and typed tool metadata. */
internal class XiaoguoStream(private val query: String) {
    private val payload = StringBuilder()
    private val answer = StringBuilder()
    private val cards = linkedMapOf<String, AiSearchItem>()
    private val tagBlocks = linkedMapOf<String, XiaoguoTagBlock>()
    private val actions = linkedMapOf<String, XiaoguoToolAction>()
    private val suggestions = linkedSetOf<String>()
    private var event = ""
    private var failure = ""
    var complete = false
        private set
    var rejection: Int? = null
        private set

    fun line(value: String): Boolean {
        if (complete) return false
        val raw = value.trimEnd('\r').removePrefix("\uFEFF")
        if (raw.isEmpty()) return flush()
        // A business error may arrive as a JSON body with HTTP 200, outside SSE framing.
        if (payload.isEmpty() && raw.trimStart().startsWith("{")) {
            if (raw.length > 1_048_576) throw IOException("小果响应过长")
            payload.append(raw)
            return flush()
        }
        if (raw.startsWith("event:")) event = raw.substringAfter(':').trim()
        if (raw.startsWith("data:")) {
            if (raw.substringAfter(':').trim() == "[DONE]") {
                complete = true
                return flush()
            }
            if (raw.length + payload.length > 1_048_576) throw IOException("小果响应过长")
            if (payload.isNotEmpty()) payload.append('\n')
            payload.append(raw.substringAfter(':').trimStart())
        }
        return false
    }

    private fun flush(): Boolean {
        val data = payload.toString()
        payload.setLength(0)
        val failed = event.equals("error", ignoreCase = true)
        event = ""
        if (failed) {
            failure = "小果回答中断"
            complete = true
        }
        if (data.isBlank() || data == "[DONE]") return false
        val obj = runCatching { JSONObject(data) }.getOrNull() ?: return false
        val code = obj.optInt("code", 0)
        if (code != 0) {
            rejection = code
            complete = true
            failure = if (code == 429) "提问过于频繁，稍后再试" else "小果暂时没有回答，请稍后再试"
            return true
        }
        val body = obj.optJSONObject("event_body") ?: return false
        val message = body.optJSONObject("msg_data") ?: runCatching {
            JSONObject(body.optString("msg_data"))
        }.getOrNull() ?: return false
        when (obj.optInt("event_cmd", body.optInt("cmd_type", -1))) {
            1 -> {
                val text = message.opt("message") as? String ?: ""
                if (answer.length + text.length > MAX_TEXT) {
                    failure = "回答过长，已保留前面的内容"
                    return false
                }
                answer.append(text)
                val tags = message.optJSONArray("text_tags")
                if (tags != null) {
                    if (cards.size < 20) {
                        val reasons = AiSearchParser.extractBlockReasons(answer.toString())
                        for (block in AiSearchParser.parseTaggedBlocks(tags, reasons)) {
                            val accepted = mutableListOf<AiSearchItem>()
                            for (card in block.items) {
                                if (cards.size >= 20 && card.seriesId !in cards) break
                                cards[card.seriesId] = card
                                accepted += card
                            }
                            if (accepted.isNotEmpty() && block.tagId.isNotBlank()) {
                                tagBlocks[block.tagId] = block.copy(items = accepted)
                            }
                        }
                    }
                    if (actions.size < 10) {
                        for (action in AiSearchParser.parseToolActions(tags)) {
                            if (actions.size >= 10) break
                            actions[action.dedupeKey] = action
                        }
                    }
                }
                return text.isNotEmpty() || tags != null
            }
            3 -> {
                val texts = message.optJSONArray("texts") ?: return false
                for (i in 0 until minOf(texts.length(), 3)) {
                    (texts.opt(i) as? String)?.trim()?.takeIf { it.length in 2..60 && !it.contains("://") }
                        ?.let(suggestions::add)
                }
                return suggestions.isNotEmpty()
            }
        }
        return false
    }

    fun snapshot(done: Boolean = false): AiSearchSnapshot {
        if (done) flush()
        val rawAnswer = answer.toString()
        val text = cleanText(rawAnswer)
        val error = when {
            failure.isNotBlank() -> failure
            done && text.isBlank() && cards.isEmpty() && actions.isEmpty() -> "暂时没有收到有效回答"
            else -> ""
        }
        return AiSearchSnapshot(
            query = query,
            phase = when {
                error.isNotBlank() -> AiSearchPhase.FAILED
                done -> AiSearchPhase.COMPLETED
                text.isNotEmpty() || cards.isNotEmpty() || actions.isNotEmpty() -> AiSearchPhase.STREAMING
                else -> AiSearchPhase.THINKING
            },
            summary = text,
            items = cards.values.toList(),
            suggestions = suggestions.toList(),
            errorMessage = error,
            toolActions = actions.values.toList(),
            segments = if (done) buildSegments(rawAnswer) else emptyList(),
        )
    }

    private fun buildSegments(rawAnswer: String): List<XiaoguoSegment> {
        if (cards.isEmpty()) {
            val cleaned = cleanText(rawAnswer)
            return if (cleaned.isNotBlank()) listOf(XiaoguoSegment.Text(cleaned)) else emptyList()
        }
        val out = mutableListOf<XiaoguoSegment>()
        val emittedIds = HashSet<String>()
        var cursor = 0
        for (match in AiSearchParser.DATA_BLOCK_REGEX.findAll(rawAnswer)) {
            val tagId = match.groupValues.getOrNull(1)?.trim().orEmpty()
            val block = tagBlocks[tagId] ?: continue
            val before = cleanText(rawAnswer.substring(cursor, match.range.first))
            cursor = match.range.last + 1
            if (before.isNotBlank()) {
                out += XiaoguoSegment.Text(before)
            }
            val fresh = block.items.filter { emittedIds.add(it.seriesId) }
            if (fresh.isNotEmpty()) {
                out += XiaoguoSegment.Cards(block.heading, fresh)
            }
        }
        val tail = cleanText(rawAnswer.substring(cursor))
        if (tail.isNotBlank()) {
            out += XiaoguoSegment.Text(tail)
        }
        val remaining = cards.values.filter { emittedIds.add(it.seriesId) }
        if (remaining.isNotEmpty()) {
            out += XiaoguoSegment.Cards("", remaining)
        }
        return out
    }

    companion object {
        private const val MAX_TEXT = 24_000
        private val blocks = Regex("""<data-block\b[^>]*>(?:\s*</data-block>)?|</data-block>|<data-block[^>]*$""")
        private val formatting = Regex("""(?m)^\s*#{1,6}\s*|\*\*|__""")
        private val blankLines = Regex("""\n{3,}""")
        fun cleanText(text: String): String =
            text.replace(blocks, "\n").replace(formatting, "").replace(blankLines, "\n\n").trim()
    }
}
