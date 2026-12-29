package com.hongguo.watch.data

import com.hongguo.watch.data.model.Episode
import com.hongguo.watch.data.model.Series
import com.hongguo.watch.data.model.SeriesDetail
import com.hongguo.watch.data.model.SeriesSource
import com.hongguo.watch.upstream.str
import org.json.JSONArray
import org.json.JSONObject

/** Preserve structured failure causes even when the UI text changes. */
internal class ContentStatusException(label: String, val code: Int?, val missing: Boolean) :
    IllegalStateException("$label（code=${code?.toString() ?: if (missing) "missing" else "invalid"}）")

/** Do not coerce absent, fractional or malformed response codes to success (or log them as 0). */
internal fun JSONObject.requireAppSuccess(label: String) {
    val raw = opt("code")
    val code = when (raw) {
        is Int -> raw
        is Long, is String -> raw.toString().trim().toIntOrNull()
        else -> null
    }
    if (code == 0) return
    throw ContentStatusException(label, code, isNull("code"))
}

/**
 * 解析 `POST …/novel/player/video_detail/v1/`（单剧）与
 * `…/multi_video_detail/…`（按 series_id 键控）共用的 `video_data` 形体。
 *
 * 对照 openhongguo `protocol.ParseSeries` / `SeriesBody`（source=4），不嵌入 AAR。
 */
object VideoDetailParser {
    private val SERIES_ID = Regex("^[1-9][0-9]{5,29}$")

    /**
     * `video_detail/v1`：`data.video_data.video_list`。
     * 偶发「有壳无表」时抛 [IllegalStateException]「分集列表为空」。
     */
    fun parseSingle(root: JSONObject, requestedSeriesId: String): SeriesDetail {
        root.requireAppSuccess("App 分集接口暂不可用")
        val data = root.optJSONObject("data") ?: throw IllegalStateException("分集数据为空")
        val videoData = data.optJSONObject("video_data")
            ?: throw IllegalStateException("无 video_data")
        return fromVideoData(
            requestedSeriesId = requestedSeriesId,
            videoData = videoData,
            collectExtras = listOf(data),
        )
    }

    /**
     * `multi_video_detail`：`data[seriesId].video_data.video_list`。
     */
    fun parseKeyed(root: JSONObject, requestedSeriesId: String): SeriesDetail {
        root.requireAppSuccess("App 分集接口暂不可用")
        val data = root.optJSONObject("data") ?: throw IllegalStateException("分集数据为空")
        if (!data.has(requestedSeriesId)) throw IllegalStateException("返回剧集与请求不一致")
        val seriesNode = data.optJSONObject(requestedSeriesId)
            ?: throw IllegalStateException("返回剧集与请求不一致")
        val videoData = seriesNode.optJSONObject("video_data")
            ?: throw IllegalStateException("无 video_data")
        return fromVideoData(
            requestedSeriesId = requestedSeriesId,
            videoData = videoData,
            collectExtras = listOf(seriesNode),
        )
    }

    fun fromVideoData(
        requestedSeriesId: String,
        videoData: JSONObject,
        collectExtras: List<JSONObject> = emptyList(),
    ): SeriesDetail {
        val returnedId = videoData.str("series_id_str")
            .ifBlank { videoData.str("series_id") }
        if (returnedId.isNotBlank() && returnedId != requestedSeriesId) {
            throw IllegalStateException("返回剧集与请求不一致")
        }
        val list = videoData.optJSONArray("video_list") ?: JSONArray()
        if (list.length() == 0) throw IllegalStateException("分集列表为空")

        val title = videoData.str("series_title").ifBlank { "未命名短剧" }
        val cover = CoverUrls.normalize(
            videoData.str("series_cover").ifEmpty { videoData.str("cover_url") },
        )
        val episodes = ArrayList<Episode>(list.length())
        for (i in 0 until list.length()) {
            val item = list.optJSONObject(i) ?: continue
            val rowSeries = item.str("series_id_str").ifBlank { item.str("series_id") }
            if (rowSeries.isNotBlank() && rowSeries != "0" && rowSeries != requestedSeriesId) {
                throw IllegalStateException("返回剧集与请求不一致")
            }
            val vid = item.str("vid")
            if (!SERIES_ID.matches(vid)) continue
            val number = item.optInt("vid_index", i + 1).coerceAtLeast(1)
            episodes += Episode(
                id = vid,
                number = number,
                title = item.str("title").ifBlank { "第 $number 集" },
                seriesId = requestedSeriesId,
                seriesTitle = title,
                cover = CoverUrls.normalize(
                    item.str("cover_url")
                        .ifBlank { item.str("cover") }
                        .ifBlank { item.str("episode_cover") }
                        .ifBlank { cover },
                ),
            )
        }
        if (episodes.isEmpty()) throw IllegalStateException("分集列表为空")
        episodes.sortBy { it.number }

        val nodes = listOf(videoData) + collectExtras
        val collectCount = nodes
            .map { CollectCountParser.parse(it) }
            .firstOrNull { it > 0L }
            ?: 0L
        val declared = videoData.optInt("episode_cnt", 0).coerceAtLeast(0)
        // 7.5.1.32 declares this as a Boolean, not an alternate list. Total can include
        // future episodes, so only use it as a reason to check the directory.
        val total = videoData.optInt("episode_total_cnt", 0)
        val partial = videoData.optBoolean("video_list_simplified") || episodes.size < list.length() ||
            (total > episodes.size && (declared == 0 || episodes.first().number > 1))
        val ratingText = DetailSecondaryMeta.ratingText(*nodes.toTypedArray())
        val heatText = DetailSecondaryMeta.heatText(*nodes.toTypedArray())
        val genreTags = genreTagsFromSecondary(videoData)

        return SeriesDetail(
            series = Series(
                id = requestedSeriesId,
                title = title,
                cover = cover,
                description = videoData.str("series_intro").ifEmpty { videoData.str("video_desc") },
                episodeCount = maxOf(episodes.size, declared),
                tags = genreTags,
                source = SeriesSource.APP,
                collectCount = collectCount,
                ratingText = ratingText,
                heatText = heatText,
            ),
            episodes = if (partial) episodes else normalizeCompleteEpisodeNumbers(episodes, declared, list.length()),
            partialEpisodeList = partial,
            originalNovel = com.hongguo.watch.data.reader.OriginalNovel.resolve(requestedSeriesId, nodes),
        )
    }

    /** secondary_infos 题材芯片（data_type=3）；季/角色等留给别处。 */
    internal fun genreTagsFromSecondary(videoData: JSONObject): List<String> {
        val rows = videoData.optJSONArray("secondary_infos")
            ?: videoData.optJSONArray("secondary_info_list")
            ?: return emptyList()
        val out = ArrayList<String>(3)
        for (i in 0 until rows.length()) {
            val row = rows.optJSONObject(i) ?: continue
            val type = row.optInt("data_type", -1)
            if (type != 3 && type != 32) continue
            val content = row.optString("content").trim()
            if (content.isBlank() || content.length > 12) continue
            if (DetailSecondaryMeta.parseRatingFromLabel(content) != null) continue
            if (DetailSecondaryMeta.looksHeat(content)) continue
            if (content.contains("收藏")) continue
            if (out.none { it == content }) out += content
            if (out.size >= 3) break
        }
        return out
    }
}
