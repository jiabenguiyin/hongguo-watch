package com.hongguo.watch.data.model

data class Series(
    val id: String,
    val title: String,
    val cover: String = "",
    val description: String = "",
    val episodeCount: Int = 0,
    val tags: List<String> = emptyList(),
    val source: SeriesSource = SeriesSource.APP,
    /** 官方社交收藏人数（详情按钮）；0=未知。库卡进度勿用此字段。 */
    val collectCount: Long = 0L,
    /** 评分主体（不含「分」）；空=未知，详情勿造假。 */
    val ratingText: String = "",
    /** 热度主体（不含「热度」）；空=未知。 */
    val heatText: String = "",
    /** 上游给出的当前榜单主指标，例如「229万收藏」「17.9万人在追」。 */
    val rankMetric: String = "",
    val rankReservation: RankReservation? = null,
)

enum class SeriesSource {
    APP,
    OFFICIAL,
}

/**
 * 首页分类 Tab。榜单共用一个入口，分区、榜种、榜期和筛选由 [RankCatalog] 管理。
 */
data class HomeCategory(
    val id: String,
    val label: String,
    val filters: Map<String, String> = emptyMap(),
) {
    val isRecommend: Boolean get() = id == ID_RECOMMEND
    val isRank: Boolean get() = id == ID_RANK

    companion object {
        const val ID_RECOMMEND = "recommend"
        const val ID_RANK = "rank:official"
        fun recommend(): HomeCategory = HomeCategory(ID_RECOMMEND, "推荐")
        fun homeTabs() = listOf(recommend(), HomeCategory(ID_RANK, "榜单"))
    }
}

data class CategorySelectorOption(
    val id: String,
    val label: String,
)

data class CategorySelectorGroup(
    val key: String,
    val label: String,
    val options: List<CategorySelectorOption>,
)

data class CatalogPage(
    val items: List<Series>,
    val page: Int = 1,
    val hasMore: Boolean = false,
    /** 首次拉分类落地页时带回的可选分类（题材等）。 */
    val categories: List<HomeCategory> = emptyList(),
    /** 分类落地页完整多维筛选组（画风/排序/频道/状态/上新/题材/年代/角色）。 */
    val selectorGroups: List<CategorySelectorGroup> = emptyList(),
    /** 服务端续页游标（推荐/榜单/分类）。 */
    val nextOffset: Int = 0,
    val sessionId: String = "",
    val rankPage: RankPage? = null,
)

data class Episode(
    val id: String,
    val number: Int,
    val title: String = "",
    val seriesId: String,
    val seriesTitle: String,
    val cover: String = "",
)

data class SeriesDetail(
    val series: Series,
    val episodes: List<Episode>,
    val originalNovel: com.hongguo.watch.data.reader.Novel? = null,
    /** A partial upstream list must not be treated as a complete, misnumbered season. */
    val partialEpisodeList: Boolean = false,
)

data class StreamInfo(
    val url: String,
    val quality: String = "",
    val isPreview: Boolean = false,
    val referer: String? = null,
    val userAgent: String? = null,
    /** App 族 spade_a 派生密钥；非空时播放走 RemoteVideo / MediaCrypto。 */
    val decryptionKey: ByteArray? = null,
    /** 上游 codec_type 归一化标签（如 h264 / bytevc1）。 */
    val codec: String = "",
    val isCdnBackup: Boolean = false,
    /** Additional provenance shown to the user for a non-default fallback. */
    val sourceLabel: String = "",
)

data class SearchPage(
    val items: List<Series>,
    val page: Int,
    val hasMore: Boolean,
)

/** App 族相关季 / 同系列条目（对照 hongguoTV RelatedWork）。 */
data class RelatedWork(
    val series: Series,
    val seasonLabel: String = "",
    val upcoming: Boolean = false,
    val seasonIndex: Int = 0,
    val explicitlyUpcoming: Boolean = false,
) {
    val label: String
        get() = listOf(
            seasonLabel,
            if (upcoming) "待上线" else if (series.episodeCount > 0) "全${series.episodeCount}集" else "已上线",
        ).filter { it.isNotBlank() }.joinToString(" · ")
}
