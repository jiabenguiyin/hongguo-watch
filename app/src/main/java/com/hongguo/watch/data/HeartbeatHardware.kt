// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.data

import android.app.ActivityManager
import android.app.Application
import android.content.res.Configuration
import android.hardware.display.DisplayManager
import android.os.Build
import android.view.Display
import java.util.Locale
import kotlin.math.roundToInt
import org.json.JSONObject

/** 只在已启用的前台心跳中取样。使用系统屏幕模式及 Application 的密度，不读取页面缩放值。 */
internal object HeartbeatHardware {
    private const val MIB = 1_048_576L
    private val chipName = Regex("[A-Za-z0-9][A-Za-z0-9 ._+()/-]{0,47}")
    private val identifier = Regex("[0-9a-fA-F]{16,}|[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-|[0-9]{10,}")
    private val nonModels = setOf(
        "unknown", "null", "none", "n/a", "generic", "qcom", "qualcomm", "mediatek", "mtk", "sprd",
        "unisoc", "arm", "arm64", "ranchu", "goldfish", "cuttlefish", "qemu", "emulator",
    )
    private val legacyChip = Regex(
        "(?:mt[0-9]{4}[a-z]{0,3}|(?:msm|sdm|sm|qcm|apq|sc|ums)[0-9]{3,5}[a-z]{0,3}|" +
            "exynos[ _-]?[a-z]?[0-9]{3,5}|rk[0-9]{4}[a-z]?)",
        RegexOption.IGNORE_CASE,
    )

    fun read(app: Application): JSONObject? {
        val display = optional { app.getSystemService(DisplayManager::class.java)?.getDisplay(Display.DEFAULT_DISPLAY) }
        val mode = optional { display?.mode }
        val memory = optional {
            val manager = app.getSystemService(ActivityManager::class.java) ?: return@optional null
            ActivityManager.MemoryInfo().also(manager::getMemoryInfo)
        }
        return fields(
            width = optional { mode?.physicalWidth },
            height = optional { mode?.physicalHeight },
            density = optional { app.resources.displayMetrics.densityDpi },
            refresh = optional { display?.refreshRate },
            total = memory?.totalMem,
            available = memory?.availMem,
            soc = optional { if (Build.VERSION.SDK_INT >= 31) Build.SOC_MODEL else null },
            hardware = optional { Build.HARDWARE },
            uiMode = optional { app.resources.configuration.uiMode },
        )
    }

    /** 单一厂商接口异常时，其余字段照常采集。 */
    private inline fun <T> optional(read: () -> T?): T? = try {
        read()
    } catch (_: RuntimeException) {
        null
    } catch (_: LinkageError) {
        null
    }

    internal fun fields(
        width: Int? = null,
        height: Int? = null,
        density: Int? = null,
        refresh: Float? = null,
        total: Long? = null,
        available: Long? = null,
        soc: String? = null,
        hardware: String? = null,
        uiMode: Int? = null,
    ): JSONObject? = JSONObject().apply {
        if (width != null && height != null && width in 64..16384 && height in 64..16384) {
            put("width_px", width)
            put("height_px", height)
        }
        if (density != null && density in 40..1600) put("density_dpi", density)
        if (refresh != null && refresh.isFinite() && refresh in 1f..1000f) {
            put("refresh", when (refresh.roundToInt()) {
                in 1..30 -> "le30"
                in 31..49 -> "31_49"
                in 50..60 -> "50_60"
                in 61..89 -> "61_89"
                in 90..119 -> "90_119"
                else -> "ge120"
            })
        }
        if (total != null && total > 0) {
            put("ram_total", when (total / MIB) {
                in 0L..511L -> "lt512m"
                in 512L..1023L -> "512m_1g"
                in 1024L..2047L -> "1g_2g"
                in 2048L..3071L -> "2g_3g"
                in 3072L..4095L -> "3g_4g"
                in 4096L..6143L -> "4g_6g"
                in 6144L..8191L -> "6g_8g"
                else -> "ge8g"
            })
        }
        if (available != null && available > 0 && (total == null || available <= total)) {
            put("ram_available", when (available / MIB) {
                in 0L..127L -> "lt128m"
                in 128L..255L -> "128m_256m"
                in 256L..511L -> "256m_512m"
                in 512L..1023L -> "512m_1g"
                in 1024L..2047L -> "1g_2g"
                in 2048L..4095L -> "2g_4g"
                else -> "ge4g"
            })
        }
        chip(soc, hardware)?.let { put("cpu_model", it) }
        val type = when (uiMode?.and(Configuration.UI_MODE_TYPE_MASK)) {
            Configuration.UI_MODE_TYPE_NORMAL -> "normal"
            Configuration.UI_MODE_TYPE_WATCH -> "watch"
            Configuration.UI_MODE_TYPE_TELEVISION -> "television"
            Configuration.UI_MODE_TYPE_CAR -> "car"
            Configuration.UI_MODE_TYPE_DESK -> "desk"
            Configuration.UI_MODE_TYPE_APPLIANCE -> "appliance"
            Configuration.UI_MODE_TYPE_VR_HEADSET -> "vr_headset"
            else -> null
        }
        if (type != null) put("device_type", type)
    }.takeIf { it.length() > 0 }

    /** 老系统仅在硬件字段本身是可辨认的芯片型号时使用，不上传通用硬件名或整份 CPU 信息。 */
    internal fun chip(soc: String?, hardware: String?): String? {
        val name = soc.orEmpty().trim()
        if (chipName.matches(name) && name.any { it.isLetter() } && !identifier.containsMatchIn(name) &&
            name.lowercase(Locale.ROOT) !in nonModels
        ) return name.uppercase(Locale.ROOT)
        return hardware?.trim()?.takeIf(legacyChip::matches)?.uppercase(Locale.ROOT)
    }
}

/** 在原有心跳中每小时至多取样一次。网络失败时复用待发样本，不另起定时器。 */
internal class HardwareSampleSchedule(private val sample: () -> JSONObject?) {
    private var sampledAt: Long? = null
    private var pending: JSONObject? = null

    @Synchronized
    fun forHeartbeat(nowMs: Long): JSONObject? {
        val previous = sampledAt
        if (previous == null || nowMs < previous || nowMs - previous >= 60 * 60_000L) {
            sampledAt = nowMs
            pending = try {
                sample()
            } catch (_: Exception) {
                null
            } catch (_: LinkageError) {
                null
            }
        }
        return pending
    }

    @Synchronized
    fun acknowledged(value: JSONObject?) {
        if (pending === value) pending = null
    }
}
