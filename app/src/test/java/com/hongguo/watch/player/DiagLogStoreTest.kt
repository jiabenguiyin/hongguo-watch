package com.hongguo.watch.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DiagLogStoreTest {
    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun appendAndReadRoundTrip() {
        val file = temp.newFile("diagnostics.ndjson")
        val store = DiagLogStore(file, maxLines = 100, maxBytes = 64 * 1024)
        store.appendLine("""{"time":1,"name":"debug_log","details":{}}""")
        store.appendLine("""{"time":2,"name":"app_start","details":{}}""")
        assertEquals(2, store.readAllLines().size)
    }

    @Test
    fun trimsToMaxLinesKeepingNewest() {
        val file = temp.newFile("diagnostics.ndjson")
        val store = DiagLogStore(
            file,
            maxLines = 5,
            maxBytes = 64 * 1024,
            trimLineMargin = 0,
            trimByteMargin = 0L,
        )
        repeat(40) { index -> store.appendLine("""{"time":$index,"name":"debug_log","details":{}}""") }
        val lines = store.readAllLines()
        assertTrue("size=${lines.size}", lines.size <= 5)
        assertTrue(lines.last().contains("\"time\":39"))
    }

    @Test
    fun removeFirstLinesAfterUpload() {
        val file = temp.newFile("diagnostics.ndjson")
        val store = DiagLogStore(file, maxLines = 100, maxBytes = 64 * 1024)
        store.appendLine("a")
        store.appendLine("b")
        store.appendLine("c")
        store.removeFirstLines(2)
        assertEquals(listOf("c"), store.readAllLines())
    }

    @Test
    fun installIdPersistsAcrossLoads() {
        val idFile = temp.newFile("diag_install_id")
        idFile.writeText("")
        val first = DiagLogStore.loadOrCreateInstallId(idFile)
        val second = DiagLogStore.loadOrCreateInstallId(idFile)
        assertTrue(first.isNotBlank())
        assertEquals(first, second)
    }
}
