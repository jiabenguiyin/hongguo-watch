package com.hongguo.watch.upstream

import com.hongguo.watch.data.model.Audiobook
import com.hongguo.watch.data.model.AudiobookChapter
import com.hongguo.watch.data.model.AudiobookPage
import com.hongguo.watch.data.model.AudiobookStream
import com.hongguo.watch.data.model.AudiobookTone
import org.json.JSONArray
import org.json.JSONObject

/**
 * 红果听书（有声书）上游协议解析器。
 * 覆盖：书城听书推荐流（tab_type=5）、听书搜索（tab_type=2）、详情、音色列表、章节目录与音频流解密密钥解析。
 */
object AudiobookParser {
    private val BOOK_ID = Regex("^[1-9][0-9]{5,29}$")
    private val NO_TONE_CODES = setOf(101019, 101139)

    fun isNoSuchToneError(code: Int, message: String): Boolean =
        code in NO_TONE_CODES || message.contains("NO_THIS_TONE", ignoreCase = true)

    fun parseBook(
        obj: JSONObject,
        coverNormalizer: (String) -> String,
    ): Audiobook? {
        val id = obj.str("book_id")
            .ifBlank { obj.opt("book_id")?.toString()?.trim().orEmpty() }
        if (!BOOK_ID.matches(id)) return null
        val title = obj.str("book_name")
            .ifBlank { obj.str("original_book_name") }
            .ifBlank { obj.str("title") }
            .trim()
        if (title.isBlank()) return null

        val coverCandidates = listOf(
            obj.str("audio_thumb_uri"),
            obj.str("audio_thumb_url_hd"),
            obj.str("thumb_url"),
            obj.str("detail_page_thumb_url"),
            obj.str("expand_thumb_url"),
            obj.str("horiz_thumb_url"),
        )
        val cover = coverCandidates
            .map { coverNormalizer(it) }
            .firstOrNull { it.isNotBlank() }
            .orEmpty()

        val author = obj.str("author").trim()
        val abstractText = obj.str("book_abstract_v2")
            .ifBlank { obj.str("abstract") }
            .trim()

        val chapterCount = obj.str("serial_count").toIntOrNull()
            ?.takeIf { it > 0 }
            ?: obj.str("chapter_number").toIntOrNull()?.takeIf { it > 0 }
            ?: obj.optInt("serial_count", 0).coerceAtLeast(0)

        val rawScore = obj.str("score").trim()
        val score = rawScore.takeIf {
            it.isNotBlank() && it != "0" && it != "0.0" && it != "0.00"
        }.orEmpty()

        val listenText = obj.str("read_cnt_text").trim().ifBlank {
            formatListenCount(obj.str("read_count").toLongOrNull() ?: obj.optLong("read_count", 0L))
        }

        val tags = buildList {
            val seen = HashSet<String>()
            val rawTags = obj.str("tags")
            if (rawTags.isNotBlank()) {
                rawTags.split(',', '，', ' ')
                    .map { it.trim() }
                    .filter { it.isNotBlank() }
                    .forEach { t ->
                        if (seen.add(t) && size < 4) add(t)
                    }
            }
            val cat = obj.str("category").trim()
            if (cat.isNotBlank() && seen.add(cat) && size < 4) add(cat)
        }

        val bookType = obj.str("book_type").toIntOrNull()
            ?: obj.optInt("book_type", 1)
        val isHuman = obj.str("genre") == "4" || obj.str("tts_status") == "0"

        return Audiobook(
            id = id,
            title = title,
            cover = cover,
            author = author,
            abstractText = abstractText,
            chapterCount = chapterCount,
            score = score,
            listenCountText = listenText,
            tags = tags,
            bookType = bookType,
            isHumanNarrated = isHuman,
        )
    }

    /** 递归提取书城 `tab_type=5` 嵌套 `cell_data` 中的全部有声书。 */
    fun parseBookmallFeed(
        root: JSONObject,
        offset: Int,
        coverNormalizer: (String) -> String,
    ): AudiobookPage {
        val data = root.optJSONObject("data") ?: return AudiobookPage(emptyList())
        val tabItems = data.optJSONArray("tab_item")?.objects().orEmpty()
        val audioTab = tabItems.firstOrNull {
            it.str("tab_type") == "5" || it.optInt("tab_type") == 5
        } ?: tabItems.firstOrNull {
            (it.optJSONArray("cell_data")?.length() ?: 0) > 0
        }
        val rawBooks = mutableListOf<JSONObject>()
        collectBookObjects(audioTab ?: data, rawBooks)
        val seen = HashSet<String>()
        val items = mutableListOf<Audiobook>()
        for (raw in rawBooks) {
            val parsed = parseBook(raw, coverNormalizer) ?: continue
            if (seen.add(parsed.id)) items += parsed
        }
        val sessionId = audioTab?.str("session_id").orEmpty()
        val nextOffset = offset + items.size.coerceAtLeast(1)
        return AudiobookPage(
            items = items,
            hasMore = items.isNotEmpty() && offset < 200,
            nextOffset = nextOffset,
            sessionId = sessionId,
        )
    }

    /** 解析 `bookapi/search/tab/v` 中 `tab_type=2`（听书）搜索结果页。 */
    fun parseSearchTab(
        root: JSONObject,
        offset: Int,
        coverNormalizer: (String) -> String,
    ): AudiobookPage {
        val tabs = root.optJSONArray("search_tabs")
            ?: root.optJSONObject("data")?.optJSONArray("search_tabs")
            ?: return AudiobookPage(emptyList())
        val tab = tabs.objects().firstOrNull { it.optInt("tab_type") == 2 }
            ?: return AudiobookPage(emptyList())
        val cells = tab.optJSONArray("data")?.objects().orEmpty()
        val seen = HashSet<String>()
        val items = mutableListOf<Audiobook>()
        for (cell in cells) {
            val books = cell.optJSONArray("book_data")?.objects().orEmpty()
            for (b in books) {
                val parsed = parseBook(b, coverNormalizer) ?: continue
                if (seen.add(parsed.id)) items += parsed
            }
        }
        return AudiobookPage(
            items = items,
            hasMore = tab.optBoolean("has_more", false) && items.isNotEmpty(),
            nextOffset = offset + items.size.coerceAtLeast(1),
        )
    }

    /** 解析 `audio/toneinfo/` 返回的真人主播与 AI 多音色列表，并决定默认可用 `toneId`。 */
    fun parseTones(data: JSONObject): Pair<List<AudiobookTone>, Long> {
        val tones = mutableListOf<AudiobookTone>()
        val seenKeys = HashSet<String>()

        val audioTones = data.optJSONArray("audio_tones")?.objects().orEmpty()
        for (t in audioTones) {
            val title = t.str("title").ifBlank { "真人主播" }
            val abookId = t.opt("abook_id")?.toString()?.trim().orEmpty()
            val key = "human:$abookId:$title"
            if (seenKeys.add(key)) {
                tones += AudiobookTone(
                    toneId = 0L,
                    title = title,
                    description = "真人演播",
                    isHuman = true,
                    audioBookId = abookId,
                )
            }
        }

        val ttsTones = data.optJSONArray("tts_tones")?.objects().orEmpty()
        for (t in ttsTones) {
            val id = t.optLong("id", -1L)
            if (id <= 0L) continue
            val title = t.str("title").ifBlank { "AI 音色 $id" }
            val desc = t.str("description")
            if (seenKeys.add("tts:$id")) {
                tones += AudiobookTone(
                    toneId = id,
                    title = title,
                    description = desc,
                    isHuman = false,
                )
            }
        }

        val recommendTone = data.optLong("recommend_tone", 0L)
        val defaultToneId = when {
            tones.any { it.isHuman } -> 0L
            recommendTone > 0L && tones.any { !it.isHuman && it.toneId == recommendTone } -> recommendTone
            tones.isNotEmpty() -> tones.first().toneId
            recommendTone > 0L -> recommendTone
            else -> 0L
        }
        return tones to defaultToneId
    }

    /** 解析 `directory/all_items/v` 章节目录。 */
    fun parseDirectory(data: JSONObject, bookId: String): List<AudiobookChapter> {
        val arr = data.optJSONArray("item_data_list")?.objects().orEmpty()
        val seen = HashSet<String>()
        val out = mutableListOf<AudiobookChapter>()
        var idx = 0
        for (item in arr) {
            val id = item.str("item_id").ifBlank { item.opt("item_id")?.toString()?.trim().orEmpty() }
            if (!BOOK_ID.matches(id) || !seen.add(id)) continue
            idx++
            val title = item.str("title").ifBlank { "第${idx}章" }
            out += AudiobookChapter(
                id = id,
                index = idx,
                title = title,
                bookId = bookId,
                version = item.str("version"),
            )
        }
        return out
    }

    /**
     * 解析 `GET /reading/reader/audio/playinfo/`（`data` 为数组）或
     * `POST /reading/bookapi/audio/playurl/`（`data` 为对象）中的音频播放信息与解密密钥。
     */
    fun parsePlayStream(root: JSONObject, requestedToneId: Long): AudiobookStream? {
        if (root.optInt("code", 0) != 0) return null
        val dataObj = when (val raw = root.opt("data")) {
            is JSONArray -> raw.optJSONObject(0)
            is JSONObject -> raw
            else -> null
        } ?: return null

        val mainUrl = cleanUrl(dataObj.str("main_url"))
        val backupUrl = cleanUrl(dataObj.str("backup_url"))
        val effectiveUrl = mainUrl.ifBlank { backupUrl }
        if (effectiveUrl.isBlank()) return null

        val isEncrypt = dataObj.optBoolean("is_encrypt", false)
        val rawKey = dataObj.str("encryption_key")
        val derivedKey = if (isEncrypt && rawKey.isNotBlank()) {
            MediaCrypto.deriveKey(rawKey)
        } else {
            null
        }

        val vmStr = dataObj.str("video_model")
        val durationSec = if (vmStr.isNotBlank()) {
            runCatching { JSONObject(vmStr).optDouble("video_duration", 0.0) }
                .getOrDefault(0.0)
                .takeIf { it.isFinite() && it > 0.0 }
                ?: 0.0
        } else {
            0.0
        }

        val quality = dataObj.optInt("quality", 128).coerceAtLeast(32)
        return AudiobookStream(
            url = effectiveUrl,
            backupUrl = backupUrl.takeIf { it != effectiveUrl }.orEmpty(),
            decryptionKey = derivedKey,
            durationSec = durationSec,
            quality = quality,
            toneId = requestedToneId,
        )
    }

    private fun collectBookObjects(node: Any?, out: MutableList<JSONObject>) {
        when (node) {
            is JSONObject -> {
                val bd = node.optJSONArray("book_data")
                if (bd != null) {
                    for (i in 0 until bd.length()) {
                        bd.optJSONObject(i)?.let { out += it }
                    }
                }
                val keys = node.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    if (k == "book_data") continue
                    collectBookObjects(node.opt(k), out)
                }
            }
            is JSONArray -> {
                for (i in 0 until node.length()) {
                    collectBookObjects(node.opt(i), out)
                }
            }
        }
    }

    private fun formatListenCount(count: Long): String {
        if (count <= 0L) return ""
        return when {
            count >= 100_000_000L -> String.format("%.1f亿人在听", count / 100_000_000.0)
            count >= 10_000L -> String.format("%.1f万人在听", count / 10_000.0)
            else -> "${count}人在听"
        }
    }
}
