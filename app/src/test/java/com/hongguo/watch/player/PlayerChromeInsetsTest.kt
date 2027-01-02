// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.player

import androidx.core.graphics.Insets
import com.hongguo.watch.ui.WatchDisplayGeometry
import kotlin.math.roundToInt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PlayerChromeInsetsTest {
    @Test
    fun roundMiniTrackFitsBothTheDialAndItsDrawingArea() {
        for (edge in listOf(240, 320, 384, 410, 454, 502)) {
            for (bottom in listOf(0, 22)) {
                val track = PlayerChromeInsets.miniTrack(edge, true, 0, edge / 260f, Insets.of(0, 0, 0, bottom))
                val cap = track.stroke * .5f + 1f
                assertTrue(track.radius + cap <= edge / 2f - bottom)
                val angle = Math.toRadians(PlayerChromeInsets.MiniTrack.HALF_ANGLE.toDouble())
                assertTrue(edge / 2f - track.radius * kotlin.math.cos(angle) + cap <= track.height)
                assertTrue(track.stroke in 2f..4f)
            }
        }
    }

    @Test
    fun rectangularMiniTrackClearsBothEndCapsEvenWithALargeCornerOrGestureInset() {
        for (edge in listOf(240, 320, 372, 378, 410, 454, 502)) {
            for (reported in listOf(0, edge / 10, edge / 3, edge / 2)) {
                for (bottom in listOf(0, 27)) {
                    val radius = WatchDisplayGeometry.rectangularRadius(edge, reported)
                    val track = PlayerChromeInsets.miniTrack(
                        edge, false, reported, edge / 248f, Insets.of(0, 0, 0, bottom),
                    )
                    val cap = track.stroke * .5f + 1f
                    val dx = (radius - track.side + cap).coerceAtLeast(0f)
                    val dy = (radius - track.gap + cap).coerceAtLeast(0f)
                    assertTrue(dx * dx + dy * dy <= radius * radius)
                    assertTrue(track.gap - cap >= bottom)
                    assertTrue(track.height >= track.gap + cap)
                    assertTrue(edge - 2 * track.side >= edge * .54f)
                }
            }
        }
    }

    @Test
    fun circularPlayerUsesSeparateChordsForTheHeaderSeekAndActionRows() {
        for (size in listOf(320, 372, 384, 410, 454, 480)) {
            for (dpWidth in listOf(248, 260, 308)) {
                val density = size.toFloat() / dpWidth
                val previous = size * 14 / 100
                val base = PlayerChromeInsets.compute(previous, 1f, Insets.NONE)
                val rows = PlayerChromeInsets.watchRows(size, density, 10f * density, true, base, true, true)
                assertTrue(rows.top < previous)
                assertTrue(rows.bottom < previous)
                assertTrue(rows.headerSide >= WatchDisplayGeometry.cornerSideInset(size / 2, rows.top + (12 * density).toInt()))
                val button = requireNotNull(rows.roundButtonSize)
                // 选集、下集居中，检查两侧实际可见的 24dp × 16dp 内容。
                val outerX = (size - 2 * rows.buttonSide + button) / 4f + 12 * density
                val outerY = size / 2f - rows.bottom - button / 2f + 8 * density
                assertTrue(outerX * outerX + outerY * outerY <= size * size / 4f)
                val sideTarget = (size - 2 * rows.buttonSide - button - 2 * (4 * density).roundToInt()) / 2
                assertTrue(sideTarget >= (38 * density).toInt())
                assertTrue(rows.seekSide < rows.buttonSide)
                // 包括两端时间后，轨道仍能划过至少 100dp。
                assertTrue(size - 2 * rows.seekSide >= (168 * density).toInt())
                // 16:9 居中播放时，连同 10dp 拖动圆点也应落在下黑边。
                val track = rows.bottom + button + (34 * density).roundToInt() / 2f - rows.seekShift
                assertTrue(track + 5 * density <= size * 7f / 32 + 1)
                assertTrue(track - 5 * density > rows.bottom + button)
            }
        }
    }

    @Test
    fun enlargedTextOnSmallRoundScreenLeavesRoomForTheWholeControlRow() {
        // 320px / 320dpi 手动 100%，文字 135%，上下左右均为 0。
        val rows = PlayerChromeInsets.watchRows(
            320, 2f, 27f, true, PlayerChromeInsets.compute(0, 1f, Insets.NONE), false, false,
        )
        val clockHeight = requireNotNull(rows.roundClockSize) * 1.4f
        val button = requireNotNull(rows.roundButtonSize)
        val header = rows.top + clockHeight + 2 * (2 + 36 + 3)
        val footer = 2 * (8 + 34) + button + rows.bottom
        assertTrue(header + footer <= 320)
        assertTrue(rows.bottom > 0)
        // 播放键两侧各有 4dp 间距；选集可在一行放下两个字。
        val sideTarget = (320 - rows.buttonSide * 2 - button - 16) / 2
        assertTrue(sideTarget >= 40)
        assertTrue(rows.bottom + button + 34 - rows.seekShift < 320 * 7 / 32)
    }

    @Test
    fun watchPlayerKeepsSystemObstructionsAndUserMargins() {
        val pad = PlayerChromeInsets.compute(19, .95f, Insets.of(7, 29, 31, 40))
        for (round in listOf(true, false)) {
            val fitted = PlayerChromeInsets.watchRows(372, 1.5f, 15f, round, pad, true, true)
            assertTrue(fitted.top >= 29 && fitted.bottom >= 40)
            assertTrue(fitted.seekSide >= 31 && fitted.headerSide >= 31 && fitted.buttonSide >= 31)
            val manual = PlayerChromeInsets.compute(33, 1f, Insets.NONE, 57)
            val custom = PlayerChromeInsets.watchRows(372, 1.5f, 15f, round, manual, false, false)
            assertEquals(57, custom.top)
            assertEquals(57, custom.bottom)
            assertTrue(custom.seekSide >= 33)
        }
    }

    @Test
    fun rectangularPlayerDoesNotReserveTheRoundWatchSideMargins() {
        val pad = PlayerChromeInsets.compute(19, .95f, Insets.NONE)
        val fit = PlayerChromeInsets.watchRows(372, 1.5f, 15f, false, pad, true, true)
        assertEquals(15, fit.top)
        assertEquals(15, fit.bottom)
        assertTrue(372 - 2 * fit.buttonSide >= (212 * 1.5f).toInt())
    }

    @Test
    fun rectangularPlayerKeepsAutomaticSpacingEvenIfTheReportedPaddingIsZero() {
        val density = 201f / 160
        val zero = PlayerChromeInsets.compute(0, 1f, Insets.NONE, 0)
        val rows = PlayerChromeInsets.watchRows(412, density, 10 * density, false, zero, false, false)
        val reportedZero = PlayerChromeInsets.watchRows(412, density, 10 * density, false, zero, true, true)
        assertEquals(21, rows.side)
        assertEquals(21, rows.seekSide)
        assertEquals(16, rows.top)
        assertEquals(16, rows.bottom)
        assertEquals(65, requireNotNull(rows.rectangularButtons).playSizePx)
        // 两端时间仍在同一行，留给进度条的宽度不被底栏按钮的较大边距挤占。
        assertTrue(rows.seekSide < rows.buttonSide)
        assertTrue(412 - 2 * (rows.seekSide + (28 * density).roundToInt()) >= 290)
        val auto = PlayerChromeInsets.compute(21, .95f, Insets.NONE, 21)
        val automatic = PlayerChromeInsets.watchRows(412, density, 10 * density, false, auto, true, true)
        assertEquals(automatic, reportedZero)
        assertEquals(automatic, rows)
    }

    @Test
    fun overlayBackingOnlyAppearsWhenThePictureReachesTheTimeline() {
        val letterbox = VideoAspectHelper.Viewport(412f, 502f, 412f, 232f)
        val original = VideoAspectHelper.Transform()
        // 下黑边 135px，参考布局的按钮行和进度条总共占 124px。
        assertTrue(!PlayerChromeInsets.timeOverPicture(letterbox, original, 124))
        assertTrue(!PlayerChromeInsets.timeOverPicture(letterbox, original, 135))
        assertTrue(PlayerChromeInsets.timeOverPicture(letterbox, original, 136))
        assertTrue(PlayerChromeInsets.timeOverPicture(letterbox.copy(videoHeight = 502f), original, 124))
        assertTrue(PlayerChromeInsets.timeOverPicture(letterbox, original.copy(zoom = 1.2f), 124))
        assertTrue(PlayerChromeInsets.timeOverPicture(letterbox, original.copy(y = 15f), 124))
        assertTrue(PlayerChromeInsets.timeOverPicture(null, original, 124))
    }

    @Test
    fun largerDisplayMarginsAreStillHonouredOnRectangles() {
        val manual = PlayerChromeInsets.compute(41, 1f, Insets.NONE, 30)
        val rows = PlayerChromeInsets.watchRows(412, 1.25625f, 12.56f, false, manual, false, false)
        assertEquals(41, rows.side)
        assertEquals(41, rows.seekSide)
        assertEquals(30, rows.top)
        assertEquals(30, rows.bottom)
    }

    @Test
    fun timestampsClearBothLowerCornersAfterButtonScalingAndRotation() {
        for (edge in listOf(192, 240, 320, 372, 412, 454, 502)) {
            for (width in listOf(edge, edge * 5 / 4)) {
                for (dpWidth in listOf(192, 248, 280, 328)) {
                    val density = edge.toFloat() / dpWidth
                    for (reported in listOf(0, edge / 8, edge / 3, edge * 2 / 5, edge / 2)) {
                        val rows = PlayerChromeInsets.watchRows(
                            edge, density, 10 * density, false, PlayerChromeInsets.compute(0, 1f, Insets.NONE),
                            false, false, bottomRadius = reported, rowWidth = width,
                        )
                        val actual = PlayerRoundControlsFit.fit(width - 2 * rows.buttonSide, density)
                        assertEquals(actual, rows.rectangularButtons)
                        val radius = WatchDisplayGeometry.rectangularRadius(edge, reported)
                        val lowest = rows.bottom + actual.playSizePx - rows.seekShift
                        val arc = WatchDisplayGeometry.cornerSideInset(radius, lowest)
                        assertTrue(rows.seekSide >= arc + (2 * density).roundToInt())
                        assertTrue(rows.seekSide >= (edge * .05f).roundToInt())
                        val label = minOf((28 * density).roundToInt(), edge * 11 / 100)
                        assertTrue(width - (rows.seekSide + label) * 2 >= (56 * density).roundToInt())
                    }
                }
            }
        }
    }

    @Test
    fun top_clearsStatusBarWhenLargerThanEdge() {
        val pad = PlayerChromeInsets.compute(
            edgeInsetPx = 16,
            topFactor = 0.5f,
            system = Insets.of(0, 48, 0, 0),
        )
        assertEquals(48, pad.top)
        assertEquals(16, pad.left)
        assertEquals(16, pad.right)
    }

    @Test
    fun top_usesRoundEdgeWhenSystemBarsHidden() {
        val edge = 40
        val pad = PlayerChromeInsets.compute(
            edgeInsetPx = edge,
            topFactor = 1f,
            system = Insets.NONE,
        )
        assertEquals(edge, pad.top)
        assertEquals(edge, pad.bottom)
    }

    @Test
    fun top_takesMaxOfCutoutAndStatusBar() {
        val pad = PlayerChromeInsets.compute(
            edgeInsetPx = 10,
            topFactor = 0.5f,
            system = Insets.of(0, 24, 0, 0),
        )
        // cutout+status 合并后 top=24 > edge*0.5=5
        assertEquals(24, pad.top)
    }

    @Test
    fun bottom_clearsNavigationBar() {
        val pad = PlayerChromeInsets.compute(
            edgeInsetPx = 12,
            topFactor = 0.5f,
            system = Insets.of(0, 0, 0, 36),
        )
        assertEquals(36, pad.bottom)
    }

    @Test
    fun topFactor_roundUsesFullEdge() {
        assertEquals(1f, PlayerChromeInsets.topFactor(roundLayout = true, cornerSafe = false))
        assertEquals(0.95f, PlayerChromeInsets.topFactor(roundLayout = false, cornerSafe = true))
        assertEquals(0.5f, PlayerChromeInsets.topFactor(roundLayout = false, cornerSafe = false))
    }

    @Test
    fun sides_preferLargerOfEdgeAndCutout() {
        val pad = PlayerChromeInsets.compute(
            edgeInsetPx = 20,
            topFactor = 1f,
            system = Insets.of(8, 0, 28, 0),
        )
        assertEquals(20, pad.left)
        assertEquals(28, pad.right)
        assertTrue(pad.right >= pad.left)
    }

    @Test
    fun contentInsets_keepPositiveSafePaddingForCornerDevices() {
        // 满幅背景仍要求控件有可点安全边（CD12 Max 大圆角）；
        // 这些值只应写到命中目标，不垫 topChrome/bottomBar/miniProgress。
        val pad = PlayerChromeInsets.compute(
            edgeInsetPx = 24,
            topFactor = 0.95f,
            system = Insets.NONE,
        )
        assertEquals(24, pad.left)
        assertEquals(24, pad.right)
        assertEquals(kotlin.math.round(24 * 0.95f).toInt(), pad.top)
        assertEquals(24, pad.bottom)
        assertTrue(pad.left > 0 && pad.bottom > 0)
    }

    @Test
    fun bottomSafe_isIndependentOfProgressTrueBottom() {
        // 进度条贴真底（margin=0）；底安全边只给按钮行，compute 仍返回正 bottom
        val pad = PlayerChromeInsets.compute(
            edgeInsetPx = 20,
            topFactor = 0.5f,
            system = Insets.of(0, 0, 0, 12),
        )
        assertEquals(20, pad.bottom)
        assertTrue(pad.bottom > 0)
    }

    @Test
    fun independentVerticalMarginStillRespectsSystemCutout() {
        val pad = PlayerChromeInsets.compute(
            edgeInsetPx = 10,
            topFactor = 1f,
            system = Insets.of(18, 36, 4, 12),
            verticalInsetPx = 24,
        )
        assertEquals(18, pad.left)
        assertEquals(36, pad.top)
        assertEquals(10, pad.right)
        assertEquals(24, pad.bottom)
    }
}
