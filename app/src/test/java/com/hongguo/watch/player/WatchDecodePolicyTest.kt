package com.hongguo.watch.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WatchDecodePolicyTest {
    @Test
    fun smallModernWatchCanUsePlatformDecoderAndOldDevicesKeepCompatibility() {
        fun choose(
            sdk: Int = 30, fragile: Boolean = false, available: Boolean = true,
            kernel: PlayerKernel = PlayerKernel.AUTO, decode: DecodePath = DecodePath.AUTO,
        ) = WatchDecodePolicy.playbackPlan(sdk, true, fragile, 128, available, kernel, decode)

        assertEquals(WatchDecodePolicy.Plan(PlayerKernel.MEDIA3, false), choose())
        assertEquals(WatchDecodePolicy.Plan(PlayerKernel.IJK, true), choose(sdk = 27))
        assertEquals(WatchDecodePolicy.Plan(PlayerKernel.IJK, true), choose(fragile = true))
        assertEquals(WatchDecodePolicy.Plan(PlayerKernel.MEDIA3, true), choose(fragile = true, available = false))
        assertEquals(WatchDecodePolicy.Plan(PlayerKernel.IJK, true), choose(kernel = PlayerKernel.IJK))
        assertEquals(WatchDecodePolicy.Plan(PlayerKernel.MEDIA3, true), choose(decode = DecodePath.SOFTWARE))
        assertEquals(WatchDecodePolicy.Plan(PlayerKernel.MEDIA3, false), choose(27, decode = DecodePath.HARDWARE))
    }

    @Test
    fun watchLikeByModelOrSize() {
        assertTrue(
            WatchDecodePolicy.isWatchLike(
                model = "SmartWatch X",
                brand = "oem",
                manufacturer = "oem",
                product = "watch",
                widthPixels = 0,
                heightPixels = 0,
            ),
        )
        assertTrue(
            WatchDecodePolicy.isWatchLike(
                model = "CD12",
                brand = "oem",
                manufacturer = "oem",
                product = "phone",
                widthPixels = 480,
                heightPixels = 480,
            ),
        )
        assertTrue(
            WatchDecodePolicy.isWatchLike(
                model = "CD12 Max",
                brand = "oem",
                manufacturer = "oem",
                product = "phone",
                widthPixels = 0,
                heightPixels = 0,
            ),
        )
        assertFalse(
            WatchDecodePolicy.isWatchLike(
                model = "Pixel 8",
                brand = "google",
                manufacturer = "Google",
                product = "shiba",
                widthPixels = 1080,
                heightPixels = 2400,
            ),
        )
    }

    @Test
    fun fragileSocIncludesUnisocAndCd12() {
        assertTrue(
            WatchDecodePolicy.isFragileSoc(
                manufacturer = "Unisoc",
                brand = "sprd",
                hardware = "ums512",
                board = "ums512_1h10",
                model = "W527",
            ),
        )
        assertTrue(
            WatchDecodePolicy.isFragileSoc(
                manufacturer = "oem",
                brand = "oem",
                hardware = "qcom",
                board = "board",
                model = "CD12 Max",
            ),
        )
        // 真机 paste kzty6：sprd / uws6152
        assertTrue(
            WatchDecodePolicy.isFragileSoc(
                manufacturer = "sprd",
                brand = "BiDeZhi",
                hardware = "uws6152_1h10_go",
                board = "uws6152_1h10_go",
                model = "CD_Watch_A",
            ),
        )
        assertFalse(
            WatchDecodePolicy.isFragileSoc(
                manufacturer = "Google",
                brand = "google",
                hardware = "tensor",
                board = "shiba",
                model = "Pixel 8",
            ),
        )
    }

    @Test
    fun effectiveMaxQualityRespectsUserAfterConfirm() {
        // 不再静默钳到 480：知情确认后写入的 720/1080 原样生效
        org.junit.Assert.assertEquals(
            720,
            WatchDecodePolicy.effectiveMaxQuality(720, fragileSoc = true, memClassMb = 192),
        )
        org.junit.Assert.assertEquals(
            1080,
            WatchDecodePolicy.effectiveMaxQuality(1080, fragileSoc = true, memClassMb = 192),
        )
        org.junit.Assert.assertEquals(
            360,
            WatchDecodePolicy.effectiveMaxQuality(360, fragileSoc = true, memClassMb = 192),
        )
        org.junit.Assert.assertEquals(
            720,
            WatchDecodePolicy.effectiveMaxQuality(720, fragileSoc = false, memClassMb = 192),
        )
    }

    @Test
    fun softHevcDoesNotForce360ByDefault() {
        // 短播 / 起播：默认设置 480 时有效上限 480；久卡才会话降到 360
        org.junit.Assert.assertEquals(
            480,
            WatchDecodePolicy.effectiveMaxQuality(
                userMaxQuality = 480,
                fragileSoc = true,
                memClassMb = 192,
            ),
        )
        org.junit.Assert.assertEquals(
            360,
            WatchDecodePolicy.SOFT_LAG_STEP_DOWN_QUALITY,
        )
    }

    @Test
    fun needsAboveCapConfirmOnlyFragileLowMemAbove480() {
        assertTrue(
            WatchDecodePolicy.needsAboveCapConfirm(
                requestedQuality = 1080,
                fragileSoc = true,
                memClassMb = 192,
            ),
        )
        assertTrue(
            WatchDecodePolicy.needsAboveCapConfirm(
                requestedQuality = 720,
                fragileSoc = true,
                memClassMb = 192,
            ),
        )
        assertFalse(
            WatchDecodePolicy.needsAboveCapConfirm(
                requestedQuality = 480,
                fragileSoc = true,
                memClassMb = 192,
            ),
        )
        assertFalse(
            WatchDecodePolicy.needsAboveCapConfirm(
                requestedQuality = 1080,
                fragileSoc = false,
                memClassMb = 192,
            ),
        )
        assertFalse(
            WatchDecodePolicy.needsAboveCapConfirm(
                requestedQuality = 1080,
                fragileSoc = true,
                memClassMb = 256,
            ),
        )
    }

    @Test
    fun playbackMaxQualityEpisodeInformedDoesNotReplaceUserCapSemantics() {
        // 设置仍 480：本集知情 1080 仅临时抬高；无知情则保持 480
        org.junit.Assert.assertEquals(
            480,
            WatchDecodePolicy.playbackMaxQuality(userMaxQuality = 480),
        )
        org.junit.Assert.assertEquals(
            1080,
            WatchDecodePolicy.playbackMaxQuality(
                userMaxQuality = 480,
                episodeInformedMax = 1080,
            ),
        )
        // 切集后清空知情 → 下一集有 ≤480 时回到设置上限
        org.junit.Assert.assertEquals(
            480,
            WatchDecodePolicy.playbackMaxQuality(
                userMaxQuality = 480,
                episodeInformedMax = null,
            ),
        )
        // 卡顿后降档是当前硬上限，之前的知情越级不能撤销这次降档。
        org.junit.Assert.assertEquals(
            360,
            WatchDecodePolicy.playbackMaxQuality(
                userMaxQuality = 480,
                sessionSoftCap = 360,
            ),
        )
        org.junit.Assert.assertEquals(
            360,
            WatchDecodePolicy.playbackMaxQuality(
                userMaxQuality = 480,
                episodeInformedMax = 1080,
                sessionSoftCap = 360,
            ),
        )
        org.junit.Assert.assertEquals(
            480,
            WatchDecodePolicy.playbackMaxQuality(
                userMaxQuality = 480,
                sessionSoftCap = 720,
            ),
        )
    }

    @Test
    fun autoPathNeverAllowsAboveCapEscalation() {
        // 用户上限硬顶：硬解 / 非 fragile / 已确认更高 cap 也不得再静默越级
        org.junit.Assert.assertFalse(
            WatchDecodePolicy.allowAboveCapEscalation(
                softDecode = true,
                fragileSoc = true,
                effectiveMaxQuality = 480,
            ),
        )
        org.junit.Assert.assertFalse(
            WatchDecodePolicy.allowAboveCapEscalation(
                softDecode = false,
                fragileSoc = true,
                effectiveMaxQuality = 480,
            ),
        )
        org.junit.Assert.assertFalse(
            WatchDecodePolicy.allowAboveCapEscalation(
                softDecode = true,
                fragileSoc = false,
                effectiveMaxQuality = 480,
            ),
        )
        org.junit.Assert.assertFalse(
            WatchDecodePolicy.allowAboveCapEscalation(
                softDecode = true,
                fragileSoc = true,
                effectiveMaxQuality = 720,
            ),
        )
        org.junit.Assert.assertFalse(
            WatchDecodePolicy.allowAboveCapEscalation(
                softDecode = false,
                fragileSoc = false,
                effectiveMaxQuality = 1080,
            ),
        )
    }

    @Test
    fun danmakuFrameIntervalAdaptsToHardwareTier() {
        // 展讯/低内存/手表：统一封顶 30fps(32ms)，与短剧帧率对齐并降低手表掉电与发热
        org.junit.Assert.assertEquals(
            32_000_000L,
            WatchDecodePolicy.danmakuFrameIntervalNs(fragileSoc = true, memClassMb = 256),
        )
        org.junit.Assert.assertEquals(
            32_000_000L,
            WatchDecodePolicy.danmakuFrameIntervalNs(fragileSoc = false, memClassMb = 192),
        )
        org.junit.Assert.assertEquals(
            32_000_000L,
            WatchDecodePolicy.danmakuFrameIntervalNs(fragileSoc = false, memClassMb = 256, watchLike = true),
        )
        // 手机 / 平板等大屏非脆弱设备：满血 VSync 60fps(0ns)
        org.junit.Assert.assertEquals(
            0L,
            WatchDecodePolicy.danmakuFrameIntervalNs(fragileSoc = false, memClassMb = 256, watchLike = false),
        )
        org.junit.Assert.assertEquals(
            0L,
            WatchDecodePolicy.danmakuFrameIntervalNs(fragileSoc = false, memClassMb = 0, watchLike = false),
        )
    }
}
