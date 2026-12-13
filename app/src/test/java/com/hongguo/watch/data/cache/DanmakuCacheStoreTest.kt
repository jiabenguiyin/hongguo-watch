package com.hongguo.watch.data.cache

import com.hongguo.watch.upstream.DanmakuItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException

class DanmakuCacheStoreTest {
    @get:Rule
    val tmp: TemporaryFolder = TemporaryFolder()

    @Test
    fun writeFailurePreservesPreviousRecordAndMetadata() {
        val dir = tmp.newFolder("danmaku_write_failure")
        val store = DanmakuCacheStore(dir)
        val old = store.write("1001", "2001", listOf(DanmakuItem("old", "原弹幕", 500L)), 1L)
        // 占用临时路径，跨平台模拟无法落盘，无需依赖文件系统权限。
        assertTrue(dir.resolve("1001__2001.json.tmp").mkdir())
        val failure = runCatching {
            store.write("1001", "2001", emptyList(), 2L)
        }.exceptionOrNull()
        assertTrue(failure is IOException)
        assertEquals(old.toMeta(), store.readMeta("1001", "2001"))
        assertEquals(old, DanmakuCacheStore(dir).read("1001", "2001"))
    }

    @Test
    fun writeReadAndCleanupRoundTrip() {
        val dir = tmp.newFolder("danmaku_cache")
        val store = DanmakuCacheStore(dir)
        assertFalse(store.has("1001", "2001"))
        assertNull(store.read("1001", "2001"))

        val written = store.write(
            seriesId = "1001",
            episodeId = "2001",
            items = listOf(
                DanmakuItem("b", "后一条", 5_000L),
                DanmakuItem("a", "前一条", 1_000L),
                DanmakuItem("a", "重复ID", 2_000L),
                DanmakuItem("empty", "   ", 3_000L),
            ),
            updatedAtMs = 123_456L,
        )
        assertEquals(2, written.items.size)
        assertEquals(listOf("a", "b"), written.items.map { it.id })
        assertTrue(store.has("1001", "2001"))

        // 新建实例验证磁盘持久化与元数据扫描
        val reloaded = DanmakuCacheStore(dir)
        val record = reloaded.read("1001", "2001")
        assertNotNull(record)
        assertEquals(123_456L, record!!.updatedAtMs)
        assertEquals(listOf("前一条", "后一条"), record.items.map { it.text })
        assertEquals(2, reloaded.snapshotMeta()[VideoCacheEntry.cacheId("1001", "2001")]?.itemCount)

        // 删除整剧应清空该剧所有分集
        reloaded.write("1001", "2002", listOf(DanmakuItem("c", "第二集", 500L)))
        reloaded.write("1002", "3001", listOf(DanmakuItem("d", "其他剧", 500L)))
        assertEquals(2, reloaded.removeSeries("1001"))
        assertFalse(reloaded.has("1001", "2001"))
        assertFalse(reloaded.has("1001", "2002"))
        assertTrue(reloaded.has("1002", "3001"))

        reloaded.clearAll()
        assertFalse(reloaded.has("1002", "3001"))
    }
}
