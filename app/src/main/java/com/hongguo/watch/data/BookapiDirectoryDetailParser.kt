package com.hongguo.watch.data

import com.hongguo.watch.data.model.Episode
import com.hongguo.watch.data.model.Series
import com.hongguo.watch.data.model.SeriesDetail
import com.hongguo.watch.data.model.SeriesSource
import com.hongguo.watch.upstream.str
import org.json.JSONArray
import org.json.JSONObject

/**
 * 详情次兜底：bookapi 目录解析（主路径已改为 `video_detail/v1`）。
 *
 * - 元数据：`GET /reading/bookapi/multi-detail/v1/` → `data[0]`
 * - 选集：`GET /reading/bookapi/directory/all_items/v/` → `data.item_data_list`
 *
 * `item_id` 可直接作播放 episode id（2026-12-03 live 已验证）。
 */
object BookapiDirectoryDetailParser {
    private val SERIES_ID = Regex("^[1-9][0-9]{5,29}$")
    private val EPISODE_TITLE_NUMBER = Regex("""第\s*(\d+)\s*集""")

    /** video_detail / 旧 preload 空包或无分集时切 directory；网络硬错误不吞。 */
    fun shouldUseDirectoryFallback(error: Throwable): Boolean {
        val message = error.message.orEmpty()
        return message == "上游返回空响应" ||
            message == "分集数据为空" ||
            message == "分集列表为空" ||
            message == "无 video_data" ||
            message == "返回剧集与请求不一致" ||
            message.startsWith("App 分集接口暂不可用") ||
            error is org.json.JSONException
    }

    internal fun needsFullDirectory(detail: SeriesDetail): Boolean =
        detail.partialEpisodeList || detail.episodes.size < detail.series.episodeCount ||
            detail.episodes.withIndex().any { (i, row) -> row.number != i + 1 }

    /** Only replace a partial list with a complete directory containing the same episodes in order. */
    internal fun preferFullDirectory(primary: SeriesDetail, directory: SeriesDetail): SeriesDetail {
        val episodes = directory.episodes
        val expectedCount = maxOf(primary.series.episodeCount, directory.series.episodeCount)
        if (directory.series.id != primary.series.id || directory.partialEpisodeList ||
            episodes.size < primary.episodes.size || episodes.size < expectedCount ||
            (episodes.size == primary.episodes.size && !needsFullDirectory(primary)) ||
            episodes.withIndex().any { (index, episode) ->
                episode.seriesId != primary.series.id || episode.number != index + 1
            }
        ) {
            return primary
        }
        val primaryIds = primary.episodes.map { it.id }.distinct()
        val knownIds = primaryIds.toSet()
        val directoryIds = episodes.map { it.id }
        if (primaryIds.size != primary.episodes.size || directoryIds.toSet().size != directoryIds.size ||
            directoryIds.filter { it in knownIds } != primaryIds
        ) {
            return primary
        }
        if (episodes.size == primary.episodes.size &&
            episodes.indices.all { primary.episodes[it].number == episodes[it].number }
        ) return primary.copy(partialEpisodeList = false)
        return primary.copy(
            series = primary.series.copy(episodeCount = episodes.size),
            episodes = episodes,
            partialEpisodeList = false,
            originalNovel = primary.originalNovel ?: directory.originalNovel,
        )
    }

    data class Meta(
        val title: String,
        val cover: String,
        val description: String,
        val declaredEpisodeCount: Int,
        val collectCount: Long,
        val ratingText: String = "",
        val heatText: String = "",
        val originalNovel: com.hongguo.watch.data.reader.Novel? = null,
    )

    fun parseMeta(root: JSONObject, seriesId: String): Meta? {
        val row = findBookRow(root, seriesId) ?: return null
        val title = row.firstText("book_name", "series_title", "title")
            .ifBlank { "未命名短剧" }
        val cover = CoverUrls.normalize(
            row.firstText(
                "thumb_url",
                "audio_thumb_uri",
                "audio_thumb_url_hd",
                "series_cover_url",
                "cover_url",
                "series_cover",
            ),
        )
        val description = row.firstText("abstract", "series_intro", "book_abstract", "video_desc")
        val declared = listOf(
            row.optInt("drama_chapter_number", 0),
            row.optInt("serial_count", 0),
            row.optInt("chapter_number", 0),
            row.optInt("final_chapter_number", 0),
        ).firstOrNull { it > 0 } ?: 0
        val collectCount = CollectCountParser.parse(row)
        return Meta(
            title = title,
            cover = cover,
            description = description,
            declaredEpisodeCount = declared,
            collectCount = collectCount,
            ratingText = DetailSecondaryMeta.ratingText(row),
            heatText = DetailSecondaryMeta.heatText(row),
            originalNovel = com.hongguo.watch.data.reader.OriginalNovel.resolve(seriesId, listOf(row)),
        )
    }

    fun parseEpisodes(
        root: JSONObject,
        seriesId: String,
        seriesTitle: String,
        cover: String,
        declaredEpisodeCount: Int = 0,
    ): List<Episode> {
        val data = root.optJSONObject("data") ?: return emptyList()
        val returnedId = data.firstText("series_id_str", "series_id", "book_id_str", "book_id")
        if (returnedId.isNotBlank() && returnedId != seriesId) return emptyList()
        val list = data.optJSONArray("item_data_list")
            ?: data.optJSONArray("item_list")
            ?: JSONArray()
        if (list.length() == 0) return emptyList()

        val episodes = ArrayList<Episode>(list.length())
        var allTitlesNumbered = true
        for (i in 0 until list.length()) {
            val item = list.optJSONObject(i) ?: continue
            val rowSeriesId = item.firstText("series_id_str", "series_id")
            if (rowSeriesId.isNotBlank() && rowSeriesId != "0" && rowSeriesId != seriesId) return emptyList()
            val vid = item.firstText("item_id", "vid", "chapter_id", "group_id")
            if (!SERIES_ID.matches(vid)) continue
            val titleRaw = item.firstText("title", "chapter_title", "item_title")
            val titleNumber = EPISODE_TITLE_NUMBER.find(titleRaw)?.groupValues?.getOrNull(1)?.toIntOrNull()
            if (titleNumber == null) allTitlesNumbered = false
            val number = titleNumber
                ?: item.optInt("order", 0).takeIf { it > 0 }
                ?: item.optInt("index", 0).takeIf { it > 0 }
                ?: (i + 1)
            val title = titleRaw.ifBlank { "第 $number 集" }
            episodes += Episode(
                id = vid,
                number = number.coerceAtLeast(1),
                title = title,
                seriesId = seriesId,
                seriesTitle = seriesTitle,
                cover = CoverUrls.normalize(
                    item.firstText("cover_url", "thumb_url", "audio_thumb_uri").ifBlank { cover },
                ),
            )
        }
        if (episodes.isEmpty()) return emptyList()
        episodes.sortWith(compareBy<Episode> { it.number }.thenBy { it.id })
        val numbered = if (allTitlesNumbered && episodes.size == list.length() && list.length() == declaredEpisodeCount - 1) {
            normalizeSingleGap(episodes, declaredEpisodeCount)
        } else {
            normalizeCompleteEpisodeNumbers(episodes, declaredEpisodeCount, list.length())
        }
        return numbered.dedupeByNumberPreferFirst()
    }

    /**
     * 有时整段集号为 N+1 到 2N，期间恰好缺一集。只有上游标题明确给出
     * 两端集号、所有行有效且集号与分集 ID 各自唯一时，才减去固定偏移。
     * 例如 216、218…430 对应 1、3…215，不能把第 3 集当成第 2 集。
     */
    private fun normalizeSingleGap(sorted: List<Episode>, declared: Int): List<Episode> {
        if (declared < 3 || sorted.first().number != declared + 1 || sorted.last().number != declared * 2) {
            return sorted
        }
        val ids = HashSet<String>(sorted.size)
        var previous = declared
        return sorted.map { episode ->
            val match = EPISODE_TITLE_NUMBER.find(episode.title) ?: return sorted
            if (episode.number <= previous || !ids.add(episode.id) || match.next() != null) return sorted
            previous = episode.number
            val number = episode.number - declared
            val digits = match.groups[1] ?: return sorted
            episode.copy(number = number, title = episode.title.replaceRange(digits.range, number.toString()))
        }
    }

    fun toSeriesDetail(
        seriesId: String,
        meta: Meta?,
        episodes: List<Episode>,
    ): SeriesDetail {
        require(episodes.isNotEmpty()) { "分集列表为空" }
        val title = meta?.title?.takeIf { it.isNotBlank() }
            ?: episodes.first().seriesTitle.takeIf { it.isNotBlank() }
            ?: "未命名短剧"
        val cover = meta?.cover.orEmpty().ifBlank { episodes.firstOrNull()?.cover.orEmpty() }
        val withTitle = if (episodes.first().seriesTitle == title) {
            episodes
        } else {
            episodes.map { it.copy(seriesTitle = title) }
        }
        return SeriesDetail(
            series = Series(
                id = seriesId,
                title = title,
                cover = cover,
                description = meta?.description.orEmpty(),
                episodeCount = maxOf(withTitle.size, meta?.declaredEpisodeCount ?: 0),
                source = SeriesSource.APP,
                collectCount = meta?.collectCount ?: 0L,
                ratingText = meta?.ratingText.orEmpty(),
                heatText = meta?.heatText.orEmpty(),
            ),
            episodes = withTitle,
            partialEpisodeList = withTitle.size < (meta?.declaredEpisodeCount ?: 0),
            originalNovel = meta?.originalNovel,
        )
    }

    private fun findBookRow(root: JSONObject, seriesId: String): JSONObject? {
        when (val data = root.opt("data")) {
            is JSONArray -> {
                var single: JSONObject? = null
                for (i in 0 until data.length()) {
                    val row = data.optJSONObject(i) ?: continue
                    val id = row.firstText("book_id", "book_id_str", "series_id")
                    if (id == seriesId) return row
                    if (data.length() == 1 && id.isBlank()) single = row
                }
                return single
            }
            is JSONObject -> {
                val nested = data.optJSONArray("book_list") ?: data.optJSONArray("data")
                if (nested != null) {
                    return findBookRow(JSONObject().put("data", nested), seriesId)
                }
                val id = data.firstText("book_id", "book_id_str", "series_id")
                return if (id.isBlank() || id == seriesId) data else null
            }
            else -> return null
        }
    }

    private fun JSONObject.firstText(vararg keys: String): String {
        for (key in keys) {
            val value = str(key)
            if (value.isNotBlank()) return value
        }
        return ""
    }

    private fun List<Episode>.dedupeByNumberPreferFirst(): List<Episode> {
        if (size <= 1) return this
        val seen = HashSet<Int>()
        val out = ArrayList<Episode>(size)
        for (ep in this) {
            if (!seen.add(ep.number)) continue
            out += ep
        }
        return out
    }
}
