package com.hongguo.watch.data.reader

import org.junit.Assert.*
import org.junit.Test

class NovelGapsTest {
    @Test fun restoresOldPartialOnlyTotalsWithoutInventingTimeouts() {
        val legacy = "有 7 章内容不完整"
        assertEquals("还缺 12 章 · 7 章不完整 · 5 章待核对", NovelGaps.restoredReason(12, legacy, false))
        assertEquals("还缺 11 章", NovelGaps.restoredReason(11, legacy, true))
        assertEquals(legacy, NovelGaps.restoredReason(7, legacy, false))
        assertEquals("还缺 3 章 · 1 章不完整 · 2 章待核对", NovelGaps.restoredReason(3, "第 2 章内容不完整", false))
        assertEquals("还缺 1 章", NovelGaps.restoredReason(1, legacy, false))
        assertEquals("已全部缓存", NovelGaps.restoredReason(0, legacy, true))
        assertEquals("请求过于频繁", NovelGaps.restoredReason(8, "请求过于频繁", true))
    }

    @Test fun fullBookOf2084WithSevenPartialsAndFiveOtherGaps() {
        val ids = (1..2084).map { (8100000 + it).toString() }
        val dir = NovelDirectory(Novel("8000001", "本地测试"), ids.mapIndexed { n, id -> NovelChapter(id, "第 ${n + 1} 章") })
        val absent = listOf(1, 2, 17, 48, 49, 50, 51, 100, 1234, 2082, 2083, 2084)
        val ready = ids.toSet() - absent.map { ids[it-1] }.toSet()
        assertEquals(2072, ready.size)
        val gaps = NovelGaps.list(ids.reversed() + ids.last(), ready, dir)
        assertEquals(absent, gaps.map { it.number })
        assertEquals("第 2084 章", gaps.last().label)
        val stats = NovelDownloadProgress(totalCount = 2084, doneCount = 2072, skippedPreviewCount = 7)
        assertEquals("还缺 12 章 · 7 章不完整 · 5 章待补", NovelGaps.reason(gaps.size, stats))
        assertEquals("还缺 12 章 · 7 章不完整 · 5 章失败", NovelGaps.reason(12, stats.copy(failedCount = 5)))
    }

    @Test fun staleCatalogueDoesNotShiftOrInventNumbers() {
        val dir = NovelDirectory(Novel("8000001", "测试"), listOf(
            NovelChapter("8200002", "卷首"), NovelChapter("8200001", ""),
        ))
        val rows = NovelGaps.list(listOf("8200001", "8200002", "8200003"), setOf("8200002"), dir)
        assertEquals(listOf(2, null), rows.map { it.number })
        assertEquals("第 2 章", rows.first().label)
        assertEquals("8200003", rows.last().id)
        assertTrue(NovelGaps.list(listOf("1"), setOf("1"), null).isEmpty())
        assertEquals("权限受限", NovelGaps.reason(12, NovelDownloadProgress(stopReason="权限受限")))
        assertEquals("", NovelGaps.reason(0, NovelDownloadProgress(skippedPreviewCount=2)))
    }
}
