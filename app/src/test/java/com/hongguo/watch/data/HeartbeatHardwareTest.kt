// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.data

import android.content.res.Configuration
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

class HeartbeatHardwareTest {
    private val mib = 1_048_576L

    @Test
    fun sendsPixelsAndSystemDensityButOnlyBucketsForRatesAndMemory() {
        val data = HeartbeatHardware.fields(
            width = 410, height = 502, density = 210, refresh = 59.94f,
            total = 1885 * mib, available = 567 * mib, soc = "Exynos W920",
            hardware = "board-name", uiMode = Configuration.UI_MODE_TYPE_NORMAL or Configuration.UI_MODE_NIGHT_YES,
        )!!
        assertEquals(setOf("width_px", "height_px", "density_dpi", "refresh", "ram_total", "ram_available",
            "cpu_model", "device_type"), data.keys().asSequence().toSet())
        assertEquals(410, data.getInt("width_px"))
        assertEquals(502, data.getInt("height_px"))
        assertEquals(210, data.getInt("density_dpi"))
        assertEquals("50_60", data.getString("refresh"))
        assertEquals("1g_2g", data.getString("ram_total"))
        assertEquals("512m_1g", data.getString("ram_available"))
        assertEquals("EXYNOS W920", data.getString("cpu_model"))
        assertEquals("normal", data.getString("device_type"))
        assertFalse(data.toString().contains("board-name"))
    }

    @Test
    fun doesNotGuessMissingMetricsOrReportGenericBoardNames() {
        assertNull(HeartbeatHardware.fields())
        assertNull(HeartbeatHardware.fields(454, null, 0, Float.NaN, 0L, 0L, "unknown", "qcom", 0))
        assertEquals("MT6761", HeartbeatHardware.chip(null, "mt6761"))
        assertEquals("EXYNOS W920", HeartbeatHardware.chip("unknown", "Exynos W920"))
        for (generic in listOf("RANCHU", "Goldfish", "Cuttlefish", "QCOM", "ARM", "UNISOC")) {
            assertNull(HeartbeatHardware.chip(generic, "generic"))
        }
        for (candidate in listOf("abcdef1234567890", "ACME12345678901", "0".repeat(30), "unknown", "X\n1234", "S".repeat(49))) {
            assertNull(HeartbeatHardware.chip(candidate, "ranchu"))
        }
        val watch = HeartbeatHardware.fields(total = 1024 * mib, available = 1280 * mib,
            uiMode = Configuration.UI_MODE_TYPE_WATCH or Configuration.UI_MODE_NIGHT_NO)!!
        assertEquals("watch", watch.getString("device_type"))
        assertFalse(watch.has("ram_available"))
        assertFalse(watch.has("width_px"))
    }

    @Test
    fun refreshAndMemoryRangesAreContinuous() {
        val rates = mapOf(1f to "le30", 30f to "le30", 31f to "31_49", 49f to "31_49",
            50f to "50_60", 60.01f to "50_60", 61f to "61_89", 89.9f to "90_119",
            119f to "90_119", 119.91f to "ge120")
        rates.forEach { (rate, value) ->
            assertEquals(value, HeartbeatHardware.fields(refresh = rate)!!.getString("refresh"))
        }
        val totals = mapOf(511 to "lt512m", 512 to "512m_1g", 1024 to "1g_2g", 2048 to "2g_3g",
            3072 to "3g_4g", 4096 to "4g_6g", 6144 to "6g_8g", 8192 to "ge8g")
        totals.forEach { (size, group) ->
            assertEquals(group, HeartbeatHardware.fields(total = size * mib)!!.getString("ram_total"))
        }
        val free = mapOf(127 to "lt128m", 128 to "128m_256m", 256 to "256m_512m",
            512 to "512m_1g", 1024 to "1g_2g", 2048 to "2g_4g", 4096 to "ge4g")
        free.forEach { (size, group) ->
            assertEquals(group, HeartbeatHardware.fields(available = size * mib)!!.getString("ram_available"))
        }
    }

    @Test
    fun failedHeartbeatsReuseSnapshotAndLateAckDoesNotClearNewerOne() {
        var samples = 0
        val schedule = HardwareSampleSchedule { JSONObject().put("density_dpi", 200 + ++samples) }
        assertEquals(0, samples)
        val first = schedule.forHeartbeat(0)!!
        assertSame(first, schedule.forHeartbeat(180_000))
        schedule.acknowledged(first)
        assertNull(schedule.forHeartbeat(3_599_999))
        val second = schedule.forHeartbeat(3_600_000)!!
        schedule.acknowledged(first)
        assertSame(second, schedule.forHeartbeat(3_780_000))
        assertEquals(2, samples)
        schedule.acknowledged(second)
        assertNull(schedule.forHeartbeat(4_000_000))
    }

    @Test
    fun unsupportedApiDoesNotInterruptTheNextHeartbeat() {
        var reads = 0
        val schedule = HardwareSampleSchedule {
            reads++
            if (reads == 1) throw NoSuchMethodError("Vendor API")
            if (reads == 2) throw SecurityException("Unavailable")
            JSONObject().put("density_dpi", 320)
        }
        assertNull(schedule.forHeartbeat(0))
        assertNull(schedule.forHeartbeat(180_000))
        assertNull(schedule.forHeartbeat(3_600_000))
        assertEquals(320, schedule.forHeartbeat(7_200_000)!!.getInt("density_dpi"))
    }
}
