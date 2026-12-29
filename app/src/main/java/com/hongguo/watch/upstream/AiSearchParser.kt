package com.hongguo.watch.upstream

import org.json.JSONArray
import org.json.JSONObject

enum class AiSearchPhase {
    THINKING,
    STREAMING,
    COMPLETED,
    FAILED,
}

data class AiSearchItem(
    val seriesId: String,
    val title: String,
    val cover: String,
    val description: String,
    val episodeCount: Int,
    val tags: List<String>,
    val collectCount: Long,
    val ratingText: String,
    val heatText: String,
    val reason: String,
)

data class AiSearchSnapshot(
    val query: String,
    val phase: AiSearchPhase,
    val summary: String = "",
    val items: List<AiSearchItem> = emptyList(),
    val errorMessage: String = "",
)

/**
 * 红果 `POST /reading/ai_answer_card_stream/v` 零登录 SSE 流式协议解析器。
 * 纯 JVM 实现，不依赖 Android Framework，供单测直接验证分帧解析与异常容错。
 */
object AiSearchParser {
    private val SERIES_ID = Regex("^[1-9][0-9]{5,29}$")
    private val DATA_BLOCK_REGEX = Regex("""<data-block\s+[^>]*id="([^"]+)"[^>]*>\s*</data-block>""")
    private val ANY_DATA_BLOCK_REGEX = Regex("""<data-block[^>]*>.*?</data-block>""", RegexOption.DOT_MATCHES_ALL)
    private val EPISODE_TAG_REGEX = Regex("^全?\\d+集$")

    /**
     * 增量消费 SSE 行流（`event:` / `data:` / 空行分帧）。
     * 每当摘要、推荐列表或阶段发生变化时，返回一个新的不可变 [AiSearchSnapshot]。
     */
    class SseAccumulator(
        private val query: String,
    ) {
        private var currentEvent = ""
        private val dataLines = StringBuilder()

        private var phase: AiSearchPhase = AiSearchPhase.THINKING
        private var summary: String = ""
        private val itemsById = LinkedHashMap<String, AiSearchItem>()
        private var errorMessage: String = ""

        fun currentSnapshot(): AiSearchSnapshot = AiSearchSnapshot(
            query = query,
            phase = phase,
            summary = summary,
            items = itemsById.values.toList(),
            errorMessage = errorMessage,
        )

        fun feedLine(rawLine: String): AiSearchSnapshot? {
            val line = rawLine.trimEnd('\r')
            if (line.isEmpty()) {
                return flushFrame()
            }
            if (line.startsWith(":")) return null
            val colon = line.indexOf(':')
            if (colon <= 0) return null
            val field = line.substring(0, colon).trim()
            val value = line.substring(colon + 1).trimStart(' ')
            when (field) {
                "event" -> currentEvent = value
                "data" -> {
                    if (dataLines.isNotEmpty()) dataLines.append('\n')
                    dataLines.append(value)
                }
            }
            return null
        }

        fun finish(): AiSearchSnapshot {
            flushFrame()
            if (phase == AiSearchPhase.THINKING || phase == AiSearchPhase.STREAMING) {
                phase = if (errorMessage.isNotBlank() && itemsById.isEmpty() && summary.isBlank()) {
                    AiSearchPhase.FAILED
                } else {
                    AiSearchPhase.COMPLETED
                }
            }
            return currentSnapshot()
        }

        private fun flushFrame(): AiSearchSnapshot? {
            val event = currentEvent.trim().lowercase()
            val payload = dataLines.toString().trim()
            currentEvent = ""
            dataLines.setLength(0)
            if (event.isEmpty() && payload.isEmpty()) return null
            return applyFrame(event, payload)
        }

        fun applyFrame(eventName: String, dataJson: String): AiSearchSnapshot? {
            val before = currentSnapshot()
            val obj = if (dataJson.isNotBlank()) {
                runCatching { JSONObject(dataJson) }.getOrNull()
            } else {
                null
            }

            if (obj != null) {
                val code = obj.optInt("code", 0)
                if (code != 0) {
                    val err = obj.str("err_msg").ifBlank { obj.str("message") }.ifBlank { "AI 搜剧暂不可用" }
                    if (itemsById.isEmpty() && summary.isBlank()) {
                        phase = AiSearchPhase.FAILED
                        errorMessage = err
                    }
                    return snapshotIfChanged(before)
                }
            }

            val eventBody = obj?.optJSONObject("event_body")
            val stage = eventBody?.optJSONObject("extra")?.str("answer_card_stage").orEmpty().lowercase()
            val msgDataRaw = eventBody?.str("msg_data").orEmpty()

            if (msgDataRaw.isNotBlank()) {
                val msgObj = runCatching { JSONObject(msgDataRaw) }.getOrNull()
                if (msgObj != null) {
                    parseMsgData(msgObj, stage)
                }
            }

            when {
                eventName == "error" -> {
                    if (itemsById.isEmpty() && summary.isBlank()) {
                        phase = AiSearchPhase.FAILED
                        if (errorMessage.isBlank()) errorMessage = "AI 搜剧请求失败"
                    }
                }
                eventName == "done" || eventName == "finished" || stage == "finished" -> {
                    if (phase != AiSearchPhase.FAILED) {
                        phase = AiSearchPhase.COMPLETED
                    }
                }
                eventName == "ack" || stage == "generating" -> {
                    if (phase == AiSearchPhase.THINKING && (summary.isNotBlank() || itemsById.isNotEmpty())) {
                        phase = AiSearchPhase.STREAMING
                    }
                }
                eventName == "message" -> {
                    if (summary.isNotBlank() || itemsById.isNotEmpty()) {
                        phase = AiSearchPhase.STREAMING
                    }
                }
            }
            return snapshotIfChanged(before)
        }

        private fun parseMsgData(msgObj: JSONObject, stage: String) {
            val rawMessage = msgObj.str("message")
            val blockReasons = extractBlockReasons(rawMessage)
            val tags = msgObj.optJSONArray("text_tags")
            val parsedItems = if (tags != null) parseTextTags(tags, blockReasons) else emptyList()
            for (item in parsedItems) {
                itemsById[item.seriesId] = item
            }

            if (rawMessage.isNotBlank()) {
                val intro = extractIntroSummary(rawMessage)
                if (intro.isNotBlank() && (stage == "preview" || summary.isBlank())) {
                    summary = intro
                }
            }
        }

        private fun snapshotIfChanged(before: AiSearchSnapshot): AiSearchSnapshot? {
            val after = currentSnapshot()
            return if (after != before) after else null
        }
    }

    /**
     * 解析 `msg_data.text_tags` 中的剧集推荐卡，并关联 `<data-block id="...">` 对应的推荐理由。
     */
    fun parseTextTags(
        textTags: JSONArray,
        blockReasons: Map<String, String> = emptyMap(),
    ): List<AiSearchItem> {
        val out = mutableListOf<AiSearchItem>()
        val seen = HashSet<String>()
        for (tag in textTags.objects()) {
            val tagInfo = tag.optJSONObject("TagInfo") ?: continue
            val tagId = tagInfo.opt("TagID")?.toString()?.trim().orEmpty()
            val fallbackReason = blockReasons[tagId].orEmpty()
            val dataObj = tagInfo.optJSONObject("Data") ?: continue
            val cells = dataObj.optJSONArray("CellData")?.objects().orEmpty()
            fun addCell(cell: JSONObject, depth: Int) {
                val videos = cell.optJSONArray("video_data")?.objects().orEmpty()
                for (video in videos) {
                    val item = parseVideoItem(video, fallbackReason) ?: continue
                    if (seen.add(item.seriesId)) {
                        out += item
                    }
                }
                // Some recommendation cards wrap the video list in nested cell_data.
                if (depth < 3) cell.optJSONArray("cell_data")?.objects()?.forEach { addCell(it, depth + 1) }
            }
            cells.forEach { addCell(it, 0) }
        }
        return out
    }

    private fun parseVideoItem(video: JSONObject, fallbackReason: String): AiSearchItem? {
        val detail = video.optJSONObject("video_detail")
        val id = video.str("series_id")
            .ifBlank { detail?.str("series_id_str").orEmpty() }
            .ifBlank { detail?.opt("series_id")?.toString()?.trim().orEmpty() }
            .ifBlank { video.str("book_id") }
        if (!SERIES_ID.matches(id)) return null

        val title = video.str("title")
            .ifBlank { detail?.str("series_title").orEmpty() }
            .ifBlank { video.str("series_title") }
            .trim()
        if (title.isBlank()) return null

        val cover = video.str("cover")
            .ifBlank { detail?.str("series_cover").orEmpty() }
            .ifBlank { video.str("cover_url") }
            .trim()

        val episodeCount = video.optInt("episode_cnt", 0)
            .takeIf { it > 0 }
            ?: detail?.optInt("episode_cnt", 0)?.coerceAtLeast(0)
            ?: 0

        val description = video.str("video_desc")
            .ifBlank { detail?.str("series_intro").orEmpty() }
            .trim()

        val rawScore = video.str("score").trim()
        val ratingText = rawScore.takeIf {
            it.isNotBlank() && it != "0" && it != "0.0" && it != "0.00"
        }.orEmpty()

        val recText = video.str("rec_text").trim()
        val heatText = recText.removeSuffix("热度").trim()
        val collectCount = detail?.optLong("followed_cnt", 0L)?.coerceAtLeast(0L) ?: 0L

        val tags = mutableListOf<String>()
        val tagSeen = HashSet<String>()
        for (sub in video.optJSONArray("sub_title_list")?.objects().orEmpty()) {
            val content = sub.str("content").trim()
            if (content.isBlank() || EPISODE_TAG_REGEX.matches(content)) continue
            if (tagSeen.add(content)) tags += content
            if (tags.size >= 3) break
        }
        if (recText.isNotBlank() && tagSeen.add(recText)) {
            tags += recText
        }

        val reason = cleanReasonText(
            video.str("recommend_info").trim().ifBlank { fallbackReason },
        )

        return AiSearchItem(
            seriesId = id,
            title = title,
            cover = cover,
            description = description,
            episodeCount = episodeCount,
            tags = tags,
            collectCount = collectCount,
            ratingText = ratingText,
            heatText = heatText,
            reason = reason,
        )
    }

    /** 从带 `<data-block id="...">` 占位的文本中提取每个 block 前紧邻的一条推荐理由。 */
    fun extractBlockReasons(message: String): Map<String, String> {
        if (!message.contains("<data-block")) return emptyMap()
        val result = LinkedHashMap<String, String>()
        var cursor = 0
        for (match in DATA_BLOCK_REGEX.findAll(message)) {
            val blockId = match.groupValues.getOrNull(1)?.trim().orEmpty()
            val segment = message.substring(cursor, match.range.first)
            cursor = match.range.last + 1
            if (blockId.isEmpty()) continue
            val bullet = segment
                .lines()
                .map { it.trim() }
                .lastOrNull { it.isNotBlank() }
                .orEmpty()
            val cleaned = cleanReasonText(bullet)
            if (cleaned.isNotBlank()) {
                result[blockId] = cleaned
            }
        }
        return result
    }

    /**
     * 仅提取单剧列表（`- ` / `• ` / `<data-block>`）之前的简短总览导语。
     * 避免流式中间帧把多部剧的分条简介全部塞进顶部总览卡，把下方可点击剧集卡顶出手表视口。
     */
    private fun extractIntroSummary(message: String): String {
        val firstBlock = DATA_BLOCK_REGEX.find(message)?.range?.first ?: message.length
        val prefix = message.substring(0, firstBlock)
        val introLines = mutableListOf<String>()
        for (rawLine in prefix.lines()) {
            val trimmed = rawLine.trim()
            if (trimmed.isEmpty()) {
                if (introLines.isNotEmpty()) break
                continue
            }
            if (isBulletLine(trimmed)) break
            introLines += trimmed
            if (introLines.joinToString(" ").length >= 72) break
        }
        val combined = cleanSummaryText(introLines.joinToString(" "))
        return if (combined.length > 76) combined.take(75).trimEnd() + "…" else combined
    }

    private fun isBulletLine(line: String): Boolean =
        line.startsWith("-") ||
            line.startsWith("*") ||
            line.startsWith("•") ||
            line.startsWith("·") ||
            Regex("^\\d+[.、)）]\\s*").containsMatchIn(line)

    fun cleanSummaryText(raw: String): String {
        val withoutBlocks = ANY_DATA_BLOCK_REGEX.replace(raw, " ")
        return withoutBlocks
            .replace(Regex("[*_`#]+"), "")
            .replace(Regex("\\s+"), " ")
            .trim()
    }

    private fun cleanReasonText(raw: String): String =
        cleanSummaryText(raw)
            .removePrefix("-")
            .removePrefix("•")
            .removePrefix("·")
            .trim()
}
