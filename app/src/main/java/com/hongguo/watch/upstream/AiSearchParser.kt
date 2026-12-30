package com.hongguo.watch.upstream

import org.json.JSONArray
import org.json.JSONObject

enum class AiSearchPhase {
    THINKING,
    STREAMING,
    COMPLETED,
    FAILED,
}

enum class XiaoguoToolKind {
    RESERVE_SERIES,
    UNRESERVE_SERIES,
    COLLECT_SERIES,
    UNCOLLECT_SERIES,
    ADJUST_PREFERENCE,
    FOLLOW_ACTOR,
    LIKE_EPISODE,
    OTHER,
}

data class XiaoguoToolAction(
    val kind: XiaoguoToolKind,
    val toolName: String,
    /** True when the server auto-executed (`tool_exec_state`); false when the server offers a button (`tool_info`). */
    val autoExecuted: Boolean,
    /** For auto-executed actions: true when `exec_state == 1` (SUCCESS). */
    val serverSucceeded: Boolean,
    val seriesId: String = "",
    val title: String = "",
    val cover: String = "",
    val subtitle: String = "",
    val buttonText: String = "",
    /** Official `SubscribeTypeEnum` when known (`1`=ShortPlay, `14`=MotionComic, `0`=unknown). */
    val subscribeItemType: Int = 0,
) {
    val dedupeKey: String get() = "$kind:$autoExecuted:$seriesId:$toolName"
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
    val upcoming: Boolean = false,
    val subscribed: Boolean = false,
    val subscribeItemType: Int = 0,
    val upcomingHint: String = "",
)

data class XiaoguoTagBlock(
    val tagId: String,
    val heading: String,
    val items: List<AiSearchItem>,
)

sealed interface XiaoguoSegment {
    data class Text(val text: String) : XiaoguoSegment
    data class Cards(val heading: String, val items: List<AiSearchItem>) : XiaoguoSegment
}

data class AiSearchSnapshot(
    val query: String,
    val phase: AiSearchPhase,
    val summary: String = "",
    val items: List<AiSearchItem> = emptyList(),
    val errorMessage: String = "",
    val suggestions: List<String> = emptyList(),
    val toolActions: List<XiaoguoToolAction> = emptyList(),
    val segments: List<XiaoguoSegment> = emptyList(),
)

/**
 * 红果 `POST /reading/ai_answer_card_stream/v` 零登录 SSE 流式协议解析器。
 * 纯 JVM 实现，不依赖 Android Framework，供单测直接验证分帧解析与异常容错。
 */
object AiSearchParser {
    private val SERIES_ID = Regex("^[1-9][0-9]{5,29}$")
    internal val DATA_BLOCK_REGEX = Regex("""<data-block\s+[^>]*id=["']?([^"'\s>]+)["']?[^>]*>\s*</data-block>""")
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
     * 按 `TagID` 分组解析 `msg_data.text_tags` 中的剧集卡块，保留顺序与分组标题（如「相关推荐」），
     * 供小果聊天气泡按 `<data-block id=N>` 穿插展示正文与剧集卡片。
     */
    fun parseTaggedBlocks(
        textTags: JSONArray,
        blockReasons: Map<String, String> = emptyMap(),
    ): List<XiaoguoTagBlock> {
        val blocks = mutableListOf<XiaoguoTagBlock>()
        for (tag in textTags.objects()) {
            val tagInfo = tag.optJSONObject("TagInfo") ?: continue
            val tagId = tagInfo.opt("TagID")?.toString()?.trim().orEmpty()
            val fallbackReason = blockReasons[tagId].orEmpty()
            val dataObj = tagInfo.optJSONObject("Data") ?: continue
            val cells = dataObj.optJSONArray("CellData")?.objects().orEmpty()
            val blockItems = mutableListOf<AiSearchItem>()
            val blockSeen = HashSet<String>()
            var heading = ""
            fun addCell(cell: JSONObject, depth: Int) {
                if (heading.isBlank()) {
                    val cellName = cell.str("cell_name").trim()
                    if (cellName.isNotBlank() && cellName != "已自动执行") {
                        heading = cellName.take(24)
                    }
                }
                val videos = cell.optJSONArray("video_data")?.objects().orEmpty()
                for (video in videos) {
                    val item = parseVideoItem(video, fallbackReason) ?: continue
                    if (blockSeen.add(item.seriesId)) {
                        blockItems += item
                    }
                }
                if (depth < 3) cell.optJSONArray("cell_data")?.objects()?.forEach { addCell(it, depth + 1) }
            }
            cells.forEach { addCell(it, 0) }
            if (blockItems.isNotEmpty()) {
                blocks += XiaoguoTagBlock(tagId = tagId, heading = heading, items = blockItems)
            }
        }
        return blocks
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
        for (block in parseTaggedBlocks(textTags, blockReasons)) {
            for (item in block.items) {
                if (seen.add(item.seriesId)) {
                    out += item
                }
            }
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
        val contentType = video.optInt("content_type", detail?.optInt("content_type", 0) ?: 0)
        val hasOnlineSub = video.has("online_subscribed") || video.has("has_subscribed")
        val subscribed = video.optBoolean("online_subscribed", video.optBoolean("has_subscribed", false))

        val subTitles = video.optJSONArray("sub_title_list")?.objects().orEmpty()
            .map { it.str("content").trim() }
            .filter { it.isNotBlank() }
        val secondaryTexts = video.optJSONArray("secondary_info_list")?.objects().orEmpty()
            .map { it.str("content").trim() }
            .filter { it.isNotBlank() }
        val allHints = (subTitles + secondaryTexts).distinct()
        val upcoming = contentType == 1002 || contentType == 1007 || hasOnlineSub ||
            (episodeCount == 0 && allHints.any { it.contains("预约") || it.contains("预告") || it.contains("上线") })
        val subscribeItemType = when {
            contentType == 1007 -> 14
            contentType == 1002 -> 1
            video.optInt("item_type", 0) > 0 -> video.optInt("item_type", 0)
            else -> 0
        }
        val recItemText = video.optJSONObject("rec_text_item")?.let {
            it.str("RecommendText").ifBlank { it.str("recommend_text") }
        }.orEmpty().trim()
        val upcomingHint = if (upcoming) {
            allHints.filter { it.contains("预约") || it.contains("上线") || it.contains("期待") }
                .ifEmpty { listOfNotNull(recItemText.takeIf { it.isNotBlank() }) }
                .take(2)
                .joinToString(" · ")
        } else ""

        val tags = mutableListOf<String>()
        val tagSeen = HashSet<String>()
        for (content in subTitles) {
            if (EPISODE_TAG_REGEX.matches(content)) continue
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
            upcoming = upcoming,
            subscribed = subscribed,
            subscribeItemType = subscribeItemType,
            upcomingHint = upcomingHint,
        )
    }

    /**
     * 解析 `msg_data.text_tags` 中的小果自动执行结果（`tool_exec_state`）与交互按钮（`tool_info`）。
     * 用于在网页扫码降级本机对话时把预约/收藏等操作桥接到用户真实红果账号，或呈现可操作按钮。
     */
    fun parseToolActions(textTags: JSONArray): List<XiaoguoToolAction> {
        val out = mutableListOf<XiaoguoToolAction>()
        val seen = HashSet<String>()
        for (tag in textTags.objects()) {
            val dataObj = tag.optJSONObject("TagInfo")?.optJSONObject("Data") ?: continue
            val cells = dataObj.optJSONArray("CellData")?.objects().orEmpty()
            fun scanCell(cell: JSONObject, depth: Int) {
                val cellName = cell.str("cell_name").trim().take(40)
                val pictures = cell.optJSONArray("picture_data")?.objects().orEmpty()
                for (pic in pictures) {
                    if (out.size >= 10) return
                    val exec = pic.optJSONObject("tool_exec_state")
                    if (exec != null) {
                        parseExecState(exec)?.let { action ->
                            if (seen.add(action.dedupeKey)) out += action
                        }
                    }
                    val info = pic.optJSONObject("tool_info")
                    if (info != null) {
                        parseToolInfo(info, pic, cellName)?.let { action ->
                            if (seen.add(action.dedupeKey)) out += action
                        }
                    }
                }
                if (depth < 3) {
                    cell.optJSONArray("cell_data")?.objects()?.forEach { scanCell(it, depth + 1) }
                }
            }
            cells.forEach { scanCell(it, 0) }
        }
        return out
    }

    private fun parseExecState(exec: JSONObject): XiaoguoToolAction? {
        val toolName = exec.str("tool_name").trim()
        val report = exec.optJSONObject("report_params")
        val setContent = report?.str("set_content").orEmpty().trim()
        if (toolName.isBlank() && setContent.isBlank()) return null
        val kind = classifyToolKind(toolName, setContent)
        val execState = exec.optInt("exec_state", 0)
        val throughRaw = exec.str("through_info")
        val through = runCatching { if (throughRaw.isNotBlank()) JSONObject(throughRaw) else null }.getOrNull()
        val payload = exec.optJSONArray("payload_list")?.optJSONObject(0)
        val seriesId = extractSeriesId(
            through?.exactDecimalString("book_id"),
            through?.exactDecimalString("series_id"),
            through?.exactDecimalString("item_id"),
            report?.str("virtual_book_id"),
            report?.str("material_id"),
            report?.str("src_material_id"),
            extractBookIdFromRaw(throughRaw),
        )
        val title = listOf(
            payload?.str("title").orEmpty(),
            through?.str("film_name").orEmpty(),
            through?.str("material_name").orEmpty(),
            through?.str("actor_name").orEmpty(),
        ).firstOrNull { it.isNotBlank() }.orEmpty().trim().take(80)
        val cover = payload?.str("head_img").orEmpty().trim()
        val subtitle = payload?.str("sub_title").orEmpty()
            .ifBlank { through?.str("sub_title").orEmpty() }
            .trim()
            .take(60)
        val cardType = report?.str("reserve_card_type").orEmpty().trim().lowercase()
        val subscribeItemType = when (cardType) {
            "motion_comic" -> 14
            "playlet", "series" -> 1
            else -> 0
        }
        return XiaoguoToolAction(
            kind = kind,
            toolName = toolName.ifBlank { setContent },
            autoExecuted = true,
            serverSucceeded = execState == 1,
            seriesId = seriesId,
            title = title,
            cover = cover,
            subtitle = subtitle,
            subscribeItemType = subscribeItemType,
        )
    }

    private fun parseToolInfo(info: JSONObject, pic: JSONObject, cellName: String): XiaoguoToolAction? {
        val toolName = info.str("tool_name").trim()
        if (toolName.isBlank()) return null
        val kind = classifyToolKind(toolName, "")
        val throughRaw = info.str("through_info")
        val through = runCatching { if (throughRaw.isNotBlank()) JSONObject(throughRaw) else null }.getOrNull()
        val seriesId = extractSeriesId(
            through?.exactDecimalString("book_id"),
            through?.exactDecimalString("series_id"),
            through?.exactDecimalString("item_id"),
            extractBookIdFromRaw(throughRaw),
        )
        val title = listOf(
            through?.str("film_name").orEmpty(),
            through?.str("material_name").orEmpty(),
            through?.str("title").orEmpty(),
            cellName,
        ).firstOrNull { it.isNotBlank() }.orEmpty().trim().take(80)
        val buttonText = pic.str("button_text").trim().ifBlank { cellName }.take(24)
        return XiaoguoToolAction(
            kind = kind,
            toolName = toolName,
            autoExecuted = false,
            serverSucceeded = false,
            seriesId = seriesId,
            title = title,
            buttonText = buttonText,
        )
    }

    private fun classifyToolKind(toolName: String, setContent: String): XiaoguoToolKind = when {
        toolName in setOf("tool_reserve_series", "tool_reserve_unreleased_series") ||
            setContent == "auto_reserve" -> XiaoguoToolKind.RESERVE_SERIES
        toolName in setOf("tool_unreserve_series", "tool_unreserve_unreleased_series") ||
            setContent == "auto_cancel_reserve" -> XiaoguoToolKind.UNRESERVE_SERIES
        toolName == "tool_collect_film" || setContent == "auto_follow_video" -> XiaoguoToolKind.COLLECT_SERIES
        toolName == "tool_uncollect_film" || setContent == "auto_cancel_follow_video" -> XiaoguoToolKind.UNCOLLECT_SERIES
        toolName == "tool_adjust_preference" || setContent == "set_recommend" -> XiaoguoToolKind.ADJUST_PREFERENCE
        toolName == "tool_follow_actor" ||
            setContent in setOf("auto_follow_user", "auto_cancel_follow_user") -> XiaoguoToolKind.FOLLOW_ACTOR
        toolName == "tool_star_episode" ||
            setContent in setOf("auto_dig_video", "auto_cancel_like") -> XiaoguoToolKind.LIKE_EPISODE
        else -> XiaoguoToolKind.OTHER
    }

    private fun extractSeriesId(vararg candidates: String?): String =
        candidates.firstNotNullOfOrNull { raw ->
            raw?.trim()?.takeIf { SERIES_ID.matches(it) }
        }.orEmpty()

    private fun JSONObject.exactDecimalString(key: String): String? = when (val value = opt(key)) {
        is Int, is Long, is java.math.BigInteger -> value.toString()
        is String -> value.trim().takeIf { SERIES_ID.matches(it) }
        else -> null
    }

    private fun extractBookIdFromRaw(raw: String): String? {
        if (raw.isBlank()) return null
        return THROUGH_BOOK_ID_REGEX.find(raw)?.groupValues?.getOrNull(1)
            ?.takeIf { SERIES_ID.matches(it) }
    }

    private val THROUGH_BOOK_ID_REGEX = Regex(""""(?:book_id|series_id|item_id)"\s*:\s*"?([1-9][0-9]{5,29})"?""")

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
