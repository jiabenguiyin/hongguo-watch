package com.hongguo.watch.data

import com.hongguo.watch.data.model.Episode

private val episodePrefix = Regex("""^(\s*第\s*)(\d+)(\s*集)""")

/**
 * 两个目录偶尔把完整的 N 集编号为 N+1..2N（如 50 集被标成 51..100）。
 * 只修复可验证的整段偏移。必须在去重前用上游声明的总数和原始行数校验，
 * 不能用列表长度反推总集数，否则可能把缺失前段的剧误当成完整目录。
 */
internal fun normalizeCompleteEpisodeNumbers(
    sorted: List<Episode>,
    declaredCount: Int,
    rawCount: Int,
): List<Episode> {
    if (declaredCount < 2 || sorted.size != declaredCount || rawCount != declaredCount ||
        sorted.first().number != declaredCount + 1
    ) return sorted
    val ids = HashSet<String>(declaredCount)
    val seriesId = sorted.first().seriesId
    sorted.forEachIndexed { index, episode ->
        if (episode.number != declaredCount + index + 1 || episode.seriesId != seriesId ||
            episode.id.isBlank() || !ids.add(episode.id)
        ) return sorted
        val titleNumber = episodePrefix.find(episode.title)?.groupValues?.get(2)?.toIntOrNull()
        if (titleNumber != null && titleNumber != episode.number && titleNumber != index + 1) return sorted
    }
    return sorted.mapIndexed { index, episode ->
        val number = index + 1
        val title = episodePrefix.replace(episode.title) { match ->
            match.groupValues[1] + number + match.groupValues[3]
        }
        episode.copy(number = number, title = title)
    }
}
