package com.hongguo.watch.player

import kotlin.math.ceil
import kotlin.math.roundToInt

/**
 * 播放器音量手势：系统 STREAM_MUSIC 步进过粗（常见 max=15 → 一档 ≈6.7%），
 * 卧看时「最低一档」仍偏响。用手势目标比例 [MIN_FRACTION, 1] 拆成
 * 系统档位 + 播放器增益，使 UI 可到 1%。
 *
 * 下限固定 1%：不把静音绑到手势（系统静音/硬键仍可 0），对齐亮度可到 0% 的卧看诉求。
 */
object PlayerVolumeControl {
    /** 手势/滑条可调下限（1%）。 */
    const val MIN_FRACTION = 0.01f

    data class Applied(
        /** 写入 AudioManager 的 STREAM_MUSIC 档（≥1，避免手势静音）。 */
        val streamIndex: Int,
        /** 写入 ExoPlayer.volume / IJK setVolume 的增益 ∈ (0, 1]。 */
        val playerGain: Float,
        /** UI 百分比 1…100。 */
        val percent: Int,
        /** 钳制后的目标比例。 */
        val fraction: Float,
    )

    fun clampFraction(desired: Float): Float = desired.coerceIn(MIN_FRACTION, 1f)

    /** 仅系统档位时的近似比例；stream≤0 视为已静音（0），首次手势再抬到 1%。 */
    fun fractionFromStream(stream: Int, maxStream: Int): Float {
        val max = maxStream.coerceAtLeast(1)
        if (stream <= 0) return 0f
        return (stream.toFloat() / max).coerceIn(0f, 1f)
    }

    /**
     * 将目标比例映射为「系统档 + 播放器增益」。
     * 取 ceil 使 stream/max ≥ fraction，从而 gain ≤ 1。
     */
    fun resolve(desired: Float, maxStream: Int): Applied {
        val max = maxStream.coerceAtLeast(1)
        val fraction = clampFraction(desired)
        val raw = (fraction * max).toDouble()
        val stream = ceil(raw - 1e-9).toInt().coerceIn(1, max)
        val streamFraction = stream.toFloat() / max
        val playerGain = (fraction / streamFraction).coerceIn(0f, 1f)
        val percent = (fraction * 100f).roundToInt().coerceIn(1, 100)
        return Applied(
            streamIndex = stream,
            playerGain = playerGain,
            percent = percent,
            fraction = fraction,
        )
    }
}
