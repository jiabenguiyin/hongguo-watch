package com.hongguo.watch.data.model

import com.hongguo.watch.upstream.AiSearchPhase
import com.hongguo.watch.upstream.XiaoguoToolAction

data class AiRecommendedSeries(
    val series: Series,
    val reason: String,
    val upcoming: Boolean = false,
    val subscribed: Boolean = false,
)

sealed interface AiAnswerSegment {
    data class Text(val text: String) : AiAnswerSegment
    data class Cards(val heading: String, val items: List<AiRecommendedSeries>) : AiAnswerSegment
}

data class AiSearchState(
    val query: String,
    val phase: AiSearchPhase,
    val summary: String = "",
    val items: List<AiRecommendedSeries> = emptyList(),
    val errorMessage: String = "",
    val suggestions: List<String> = emptyList(),
    val toolActions: List<XiaoguoToolAction> = emptyList(),
    val segments: List<AiAnswerSegment> = emptyList(),
)
