package com.hongguo.watch.data.model

import com.hongguo.watch.upstream.AiSearchPhase

data class AiRecommendedSeries(
    val series: Series,
    val reason: String,
)

data class AiSearchState(
    val query: String,
    val phase: AiSearchPhase,
    val summary: String = "",
    val items: List<AiRecommendedSeries> = emptyList(),
    val errorMessage: String = "",
)
