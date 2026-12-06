package com.hongguo.watch.player

import kotlin.math.ceil
import kotlin.math.roundToInt

/**
 * 播放器音量手势：系统 STREAM_MUSIC 步进过粗（常见 max=15 → 一档 ≈6.7%），
 * 卧看时「最低非零档」仍偏响。用手势目标比例 [0, 1] 拆成
 * 系统档位 + 播放器增益，使 UI 可到 **0% 静音**，也可细调 1%…。
 */
object PlayerVolumeControl {
    /** 手势/滑条可调下限：0% = 静音。 */
    const val MIN_FRACTION = 0f

    data class Applied(
        /** 写入 AudioManager 的 STREAM_MUSIC 档（0 = 系统静音）。 */
        val streamIndex: Int,
        /** 写入 ExoPlayer.volume / IJK setVolume 的增益 ∈ [0, 1]。 */
        val playerGain: Float,
        /** UI 百分比 0…100。 */
        val percent: Int,
        /** 钳制后的目标比例。 */
        val fraction: Float,
    )

    fun clampFraction(desired: Float): Float = desired.coerceIn(MIN_FRACTION, 1f)

    /** 系统档位近似比例；stream≤0 为静音 0%。 */
    fun fractionFromStream(stream: Int, maxStream: Int): Float {
        val max = maxStream.coerceAtLeast(1)
        if (stream <= 0) return 0f
        return (stream.toFloat() / max).coerceIn(0f, 1f)
    }

    /**
     * 将目标比例映射为「系统档 + 播放器增益」。
     * 0% → stream=0 + gain=0；非零取 ceil 使 stream/max ≥ fraction，从而 gain ≤ 1。
     */
    fun resolve(desired: Float, maxStream: Int): Applied {
        val max = maxStream.coerceAtLeast(1)
        val fraction = clampFraction(desired)
        if (fraction <= 0f) {
            return Applied(
                streamIndex = 0,
                playerGain = 0f,
                percent = 0,
                fraction = 0f,
            )
        }
        val raw = (fraction * max).toDouble()
        val stream = ceil(raw - 1e-9).toInt().coerceIn(1, max)
        val streamFraction = stream.toFloat() / max
        val playerGain = (fraction / streamFraction).coerceIn(0f, 1f)
        val percent = (fraction * 100f).roundToInt().coerceIn(0, 100)
        return Applied(
            streamIndex = stream,
            playerGain = playerGain,
            percent = percent,
            fraction = fraction,
        )
    }
}
